package com.vitalsoft.filestudio.services;

import com.vitalsoft.filestudio.notifications.Notice;
import com.vitalsoft.filestudio.notifications.NotificationCenter;

import java.io.File;
import java.sql.SQLException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Shows an occasional, useful nudge while FileStudio is open (see {@link ReminderPolicy} for the limits).
 * It cannot remind anyone while the program is closed, and it never contacts the internet.
 */
public final class ReminderService implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(ReminderService.class.getName());

    private final SettingsService settings;
    private final JobHistory history;
    private final WatchStore watch;
    private final ModuleRegistry registry;
    private final NotificationCenter notices;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "reminders");
        t.setDaemon(true);
        return t;
    });
    private volatile Consumer<String> opener = target -> { };
    private LongSupplier clock = System::currentTimeMillis;
    private BooleanSupplier online = Connectivity::looksOnline;
    private File volume = new File(System.getProperty("user.home", "."));
    private boolean started;

    public ReminderService(SettingsService settings, JobHistory history, WatchStore watch, ModuleRegistry registry,
                           NotificationCenter notices) {
        this.settings = settings;
        this.history = history;
        this.watch = watch;
        this.registry = registry;
        this.notices = notices;
    }

    /** Opens "cleanup", "duplicate-finder" or "watch-list". */
    public void setOpener(Consumer<String> opener) {
        this.opener = opener;
    }

    void setTestHooks(LongSupplier clock, BooleanSupplier online, File volume) {
        this.clock = clock;
        this.online = online;
        this.volume = volume;
    }

    /** First check after ten minutes (the person has only just opened the program), then every half hour. */
    public synchronized void start() {
        if (started) {
            return;
        }
        started = true;
        scheduler.scheduleWithFixedDelay(() -> {
            try {
                evaluate();
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, "Reminder check failed", e);
            }
        }, 10, 30, TimeUnit.MINUTES);
    }

    /** Looks at the facts once and shows at most one reminder. Returns it (for tests). */
    public Optional<ReminderPolicy.Reminder> evaluate() {
        long now = clock.getAsLong();
        Map<String, Long> shown = new LinkedHashMap<>(ReminderPolicy.parse(settings.get("reminders.shown")));
        shown.values().removeIf(t -> now - t > 60L * 24 * 3600 * 1000); // Old entries are no longer needed.
        ReminderPolicy.Config config = new ReminderPolicy.Config(settings.getBoolean("reminders.enabled"),
                settings.getInt("reminders.perWeek", 1, 7), settings.getBoolean("reminders.onlyOnline"),
                settings.getLong("reminders.snoozeUntil"), shown);
        long lastDuplicates = 0;
        try {
            for (String[] row : history.startedSince(Instant.ofEpochMilli(now).minus(java.time.Duration.ofDays(120)))) {
                if (row[2].equals("duplicate-finder") && "COMPLETED".equalsIgnoreCase(row[1])) {
                    lastDuplicates = Math.max(lastDuplicates, Instant.parse(row[0]).toEpochMilli());
                }
            }
        } catch (SQLException | RuntimeException e) {
            lastDuplicates = 0;
        }
        ReminderPolicy.Facts facts = new ReminderPolicy.Facts(now, settings.getLong("app.firstRun"),
                settings.getLong("cleanup.lastRun"), lastDuplicates, !watch.entries().isEmpty(),
                volume.getUsableSpace(), volume.getTotalSpace(), registry.descriptor("cleanup") != null,
                registry.descriptor("duplicate-finder") != null, registry.descriptor("directory-watcher") != null,
                online.getAsBoolean());
        Optional<ReminderPolicy.Reminder> next = ReminderPolicy.next(facts, config);
        next.ifPresent(r -> show(r, now, shown));
        return next;
    }

    private void show(ReminderPolicy.Reminder r, long now, Map<String, Long> shown) {
        shown.put(r.id(), now);
        settings.set("reminders.shown", ReminderPolicy.format(shown));
        notices.post(Notice.of(Notice.REMINDERS, Notice.Severity.INFO, r.title(), r.body()).with(
                new Notice.Action(r.actionLabel(), () -> opener.accept(r.target())),
                new Notice.Action("Stop reminders", () -> settings.set("reminders.enabled", false))));
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
    }
}
