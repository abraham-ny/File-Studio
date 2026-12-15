package com.vitalsoft.filestudio.services;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.vitalsoft.filestudio.notifications.Notice;
import com.vitalsoft.filestudio.notifications.NotificationCenter;
import com.vitalsoft.filestudio.runtime.Job;
import com.vitalsoft.filestudio.runtime.JobListener;
import com.vitalsoft.filestudio.runtime.JobManager;
import com.vitalsoft.filestudio.runtime.JobState;
import com.vitalsoft.filestudio.runtime.ModuleDescriptor;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Keeps the cleanup schedule while FileStudio is open. When a cleanup is due it either asks (default: a notification
 * with the size that can be freed, and nothing is deleted) or, if the person chose "automatic", cleans only the
 * safe categories and then reports what happened. It cannot run while FileStudio is closed.
 */
public final class CleanupManager implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(CleanupManager.class.getName());
    static final String MODULE = "cleanup";
    /** A scan that finds less than this is not worth a notification. */
    static final long WORTH_ASKING_BYTES = 20L * 1024 * 1024;

    private final SettingsService settings;
    private final ModuleRegistry registry;
    private final JobManager jobs;
    private final NotificationCenter notices;
    private final WatchStore watch;
    private final Path journalDir;
    private final Path quarantineDir;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "cleanup-schedule");
        t.setDaemon(true);
        return t;
    });
    private volatile Runnable opener = () -> { };
    private volatile boolean closed;
    private boolean busy;
    private boolean started;
    private java.util.function.LongSupplier clock = System::currentTimeMillis;

    public CleanupManager(SettingsService settings, ModuleRegistry registry, JobManager jobs, NotificationCenter notices,
                          WatchStore watch, Path journalDir, Path quarantineDir) {
        this.settings = settings;
        this.registry = registry;
        this.jobs = jobs;
        this.notices = notices;
        this.watch = watch;
        this.journalDir = journalDir;
        this.quarantineDir = quarantineDir;
    }

    /** What the "Open Cleanup" button on a notification does. */
    public void setOpener(Runnable opener) {
        this.opener = opener;
    }

    void setClock(java.util.function.LongSupplier clock) {
        this.clock = clock;
    }

    /** Records first use, then checks shortly after start and every hour. */
    public synchronized void start() {
        if (started || closed) {
            return;
        }
        started = true;
        if (settings.getLong("app.firstRun") == 0) {
            settings.set("app.firstRun", Long.toString(clock.getAsLong()));
        }
        scheduler.scheduleWithFixedDelay(this::checkSafely, 2, 60, TimeUnit.MINUTES);
    }

    private void checkSafely() {
        try {
            check();
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "The cleanup schedule check failed", e);
        }
    }

    /** True when a cleanup is due and it is time to bother the person. */
    boolean dueNow() {
        CleanupSchedule schedule = CleanupSchedule.from(settings);
        long now = clock.getAsLong();
        return schedule.isDue(now, settings.getLong("cleanup.lastRun"), settings.getLong("app.firstRun"))
                && schedule.mayAskAgain(now, settings.getLong("cleanup.lastPrompt"));
    }

    /** Runs one schedule check. Public for tests; normally called by the timer. */
    public void check() {
        if (closed || !dueNow()) {
            return;
        }
        ModuleDescriptor worker = registry.descriptor(MODULE);
        if (worker == null) {
            return;
        }
        synchronized (this) {
            if (busy) {
                return;
            }
            busy = true;
        }
        boolean automatic = settings.get("cleanup.mode").equals("auto");
        try {
            jobs.start(worker, parameters(automatic ? "clean" : "scan", automatic), new Listener(automatic));
        } catch (IOException | RuntimeException e) {
            LOG.log(Level.WARNING, "Could not start the scheduled cleanup", e);
            synchronized (this) {
                busy = false;
            }
        }
    }

    JsonObject parameters(String action, boolean unattended) {
        JsonObject p = new JsonObject();
        JsonObject o = new JsonObject();
        o.addProperty("action", action);
        JsonArray categories = new JsonArray();
        Arrays.stream(settings.get("cleanup.categories").split(",")).map(String::trim).filter(s -> !s.isEmpty())
                .forEach(categories::add);
        o.add("categories", categories);
        o.addProperty("min_age_days", settings.getInt("cleanup.minAgeDays", 0, 3650));
        // Only an automatic run, which the person switched on, carries the confirmation.
        o.addProperty("confirm", action.equals("clean"));
        o.addProperty("unattended", unattended);
        p.add("options", o);
        JsonArray ignore = new JsonArray();
        watch.activePatterns().forEach(ignore::add);
        p.add("ignore", ignore);
        p.addProperty("journal_dir", journalDir.toString());
        p.addProperty("quarantine_dir", quarantineDir.toString());
        return p;
    }

    /** Called when a cleanup finished by hand, so the schedule starts counting from it. */
    public void noteManualRun(String moduleId, JsonObject summary) {
        if (MODULE.equals(moduleId) && summary != null && summary.has("files_removed")) {
            record(summary);
        }
    }

    private void record(JsonObject summary) {
        settings.set("cleanup.lastRun", Long.toString(clock.getAsLong()));
        if (summary.has("notice")) {
            settings.set("cleanup.lastNotice", summary.get("notice").getAsString());
        }
    }

    private final class Listener implements JobListener {
        private final boolean automatic;

        Listener(boolean automatic) {
            this.automatic = automatic;
        }

        @Override
        public void stateChanged(Job job) {
            if (!job.state().isFinished()) {
                return;
            }
            synchronized (CleanupManager.this) {
                busy = false;
            }
            if (closed) {
                return;
            }
            if (job.state() != JobState.COMPLETED || job.summary() == null) {
                if (job.state() == JobState.FAILED) {
                    // Try again in three days rather than every hour.
                    settings.set("cleanup.lastPrompt", Long.toString(clock.getAsLong()));
                    notices.post(Notice.of(Notice.JOBS, Notice.Severity.WARNING, "Scheduled cleanup did not run",
                            String.valueOf(job.error())).with(open()));
                }
                return;
            }
            if (automatic) {
                finished(job.summary());
            } else {
                found(job.summary());
            }
        }
    }

    private Notice.Action open() {
        return new Notice.Action("Open Cleanup", () -> opener.run());
    }

    void finished(JsonObject summary) {
        record(summary);
        settings.set("cleanup.lastPrompt", "0");
        notices.post(Notice.of(Notice.JOBS, summary.has("could_not_remove") && summary.get("could_not_remove").getAsInt() > 0
                        ? Notice.Severity.WARNING : Notice.Severity.SUCCESS, "Scheduled cleanup finished",
                text(summary, "notice", "Cleanup finished.")).with(open()));
    }

    void found(JsonObject summary) {
        long now = clock.getAsLong();
        long bytes = summary.has("bytes_found") ? summary.get("bytes_found").getAsLong() : 0;
        if (bytes < WORTH_ASKING_BYTES) {
            // Nothing worth a notification: count it as done and look again next period.
            settings.set("cleanup.lastRun", Long.toString(now));
            return;
        }
        settings.set("cleanup.lastPrompt", Long.toString(now));
        notices.post(Notice.of(Notice.JOBS, Notice.Severity.INFO, "Time to free up space",
                text(summary, "notice", "Leftover files can be cleaned up.") + " Nothing has been deleted; review and confirm in Cleanup.")
                .with(open()));
    }

    private static String text(JsonObject o, String key, String fallback) {
        return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : fallback;
    }

    public List<String> categoryIds() {
        return Arrays.stream(settings.get("cleanup.categories").split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    @Override
    public void close() {
        closed = true;
        scheduler.shutdownNow();
    }
}
