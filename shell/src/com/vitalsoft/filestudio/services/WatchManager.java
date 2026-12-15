package com.vitalsoft.filestudio.services;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.vitalsoft.filestudio.notifications.Notice;
import com.vitalsoft.filestudio.notifications.NotificationCenter;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Runs the background directory watcher for the Watch List, logs what it reports and turns the important events
 * into notifications. It restarts the watcher when the list, the Ignore List or the settings change.
 */
public final class WatchManager implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(WatchManager.class.getName());
    private static final String MODULE = "directory-watcher";

    public enum Status { STOPPED, RUNNING, IDLE, OFF, UNAVAILABLE, FAILED }

    private final WatchStore store;
    private final SettingsService settings;
    private final ModuleRegistry registry;
    private final ServiceManager services;
    private final NotificationCenter notices;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "watch-manager");
        t.setDaemon(true);
        return t;
    });
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();
    private final List<WatchStore.Event> buffer = new ArrayList<>();
    private final Runnable configListener = this::restartSoon;
    private final java.util.function.Consumer<String> settingsListener = key -> {
        if (key.startsWith("watch.") && !key.equals("watch.keepDays")) {
            restartSoon();
        }
    };

    private volatile Status status = Status.STOPPED;
    private volatile String detail = "Not started yet.";
    private java.util.concurrent.ScheduledFuture<?> pendingRestart;
    private boolean closed;
    private boolean started;
    private volatile Runnable opener = () -> { };
    // Popup rate limit: a burst of events must not bury the screen.
    private long windowStart;
    private int windowCount;
    private int suppressed;

    public WatchManager(WatchStore store, SettingsService settings, ModuleRegistry registry, ServiceManager services,
                        NotificationCenter notices) {
        this.store = store;
        this.settings = settings;
        this.registry = registry;
        this.services = services;
        services.register(new ServiceManager.Spec(MODULE, "Directory watcher", ServiceManager.Start.MANUAL,
                () -> parameters(store.enabledEntries()), this::accept, this::failed));
        services.addListener(this::sync);
        this.notices = notices;
    }

    /** What the "Open Watch List" button on a notification does. */
    public void setOpener(Runnable opener) {
        this.opener = opener;
    }

    public void start() {
        synchronized (this) {
            if (started || closed) {
                return;
            }
            started = true;
        }
        store.addConfigListener(configListener);
        settings.addListener(settingsListener);
        store.prune(settings.getInt("watch.keepDays", 1, 3650));
        scheduler.scheduleWithFixedDelay(this::flush, 1, 1, TimeUnit.SECONDS);
        scheduler.scheduleWithFixedDelay(() -> store.prune(settings.getInt("watch.keepDays", 1, 3650)), 1, 1, TimeUnit.HOURS);
        restartSoon();
    }

    public Status status() { return status; }

    public String detail() { return detail; }

    public void addListener(Runnable l) { listeners.add(l); }

    public void removeListener(Runnable l) { listeners.remove(l); }

    private void setStatus(Status s, String text) {
        status = s;
        detail = text;
        listeners.forEach(Runnable::run);
    }

    private void restartSoon() {
        scheduleRestart(600);
    }

    /** One pending restart at a time: a newer request replaces the older one (debounce). */
    private synchronized void scheduleRestart(long delayMillis) {
        if (closed) {
            return;
        }
        if (pendingRestart != null) {
            pendingRestart.cancel(false);
        }
        try {
            pendingRestart = scheduler.schedule(this::restart, delayMillis, TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.RejectedExecutionException e) {
            pendingRestart = null; // Shutting down.
        }
    }

    private void restart() {
        synchronized (this) {
            if (closed) {
                return;
            }
        }
        flush();
        if (!settings.getBoolean("watch.enabled")) {
            services.stop(MODULE);
            setStatus(Status.OFF, "Watching is turned off in Settings.");
            return;
        }
        List<WatchStore.Entry> entries = store.enabledEntries();
        if (entries.isEmpty()) {
            services.stop(MODULE);
            setStatus(Status.IDLE, "Add a folder to start watching.");
            return;
        }
        if (registry.descriptor(MODULE) == null) {
            setStatus(Status.UNAVAILABLE, "The directory watcher module is not installed.");
            return;
        }
        synchronized (this) {
            if (closed) {
                return;
            }
        }
        services.restart(MODULE); // the service manager keeps one instance, restarts it after a crash and reports health
        ServiceManager.State state = services.status(MODULE).state();
        if (state == ServiceManager.State.RUNNING) {
            setStatus(Status.RUNNING, "Watching " + entries.size() + (entries.size() == 1 ? " folder." : " folders."));
        } else {
            setStatus(Status.FAILED, "The watcher could not be started: " + services.status(MODULE).detail());
        }
    }

    JsonObject parameters(List<WatchStore.Entry> entries) {
        JsonObject p = new JsonObject();
        JsonArray list = new JsonArray();
        for (WatchStore.Entry e : entries) {
            JsonObject o = new JsonObject();
            o.addProperty("id", e.id());
            o.addProperty("path", e.path());
            o.addProperty("recursive", e.recursive());
            list.add(o);
        }
        p.add("entries", list);
        JsonArray ignore = new JsonArray();
        store.activePatterns().forEach(ignore::add);
        p.add("ignore", ignore);
        JsonObject o = new JsonObject();
        o.addProperty("interval_seconds", settings.getInt("watch.intervalSeconds", 1, 3600));
        o.addProperty("large_mb", settings.getInt("watch.largeMb", 1, 10_000_000));
        o.addProperty("bulk_threshold", settings.getInt("watch.bulkThreshold", 2, 100_000));
        JsonArray sensitive = new JsonArray();
        patterns(settings.get("watch.sensitive")).forEach(sensitive::add);
        o.add("sensitive", sensitive);
        p.add("options", o);
        return p;
    }

    static List<String> patterns(String text) {
        return Arrays.stream(text.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    /** Mirrors the service manager's view (a crash, a restart, a recovery) while watching is supposed to be on. */
    private void sync() {
        if (status != Status.RUNNING && status != Status.FAILED) {
            return;
        }
        ServiceManager.Status s = services.status(MODULE);
        if (s == null) {
            return;
        }
        if (s.state() == ServiceManager.State.RUNNING && status == Status.FAILED) {
            setStatus(Status.RUNNING, "Watching again after a restart.");
        } else if (s.state() == ServiceManager.State.RESTARTING || s.state() == ServiceManager.State.FAILED) {
            setStatus(Status.FAILED, s.detail());
        }
    }

    /** The service manager restarts a crashed watcher on its own; this only tells the person. */
    private void failed(String error) {
        notices.post(Notice.of(Notice.WATCH, Notice.Severity.CRITICAL, "Watching stopped",
                "The Watch List stopped because of an error: " + error).with(new Notice.Action("Open Watch List", opener::run)));
    }

    private void accept(JsonObject d) {
        String path = text(d, "path");
        String event = text(d, "event");
        List<String> flags = new ArrayList<>();
        if (d.has("flags") && d.get("flags").isJsonArray()) {
            for (JsonElement f : d.getAsJsonArray("flags")) {
                flags.add(f.getAsString());
            }
        }
        long size = d.has("size") && d.get("size").isJsonPrimitive() ? d.get("size").getAsLong() : 0;
        if (event.equals("bulk") && d.has("count")) {
            size = d.get("count").getAsLong(); // For a bulk event the size column holds the number of changes.
        }
        WatchStore.Event e = new WatchStore.Event(0, System.currentTimeMillis(), text(d, "entry"), path, event, size,
                String.join(",", flags));
        synchronized (buffer) {
            buffer.add(e);
        }
        Notice n = noticeFor(e, settings.getBoolean("watch.notifyLarge"), settings.getBoolean("watch.notifySensitive"),
                settings.getBoolean("watch.notifyBulk"), settings.getBoolean("watch.notifyAll"));
        if (n != null) {
            popup(n.with(new Notice.Action("Open Watch List", opener::run)));
        }
    }

    /** The notification for an event, or null when it is only logged. */
    static Notice noticeFor(WatchStore.Event e, boolean large, boolean sensitive, boolean bulk, boolean all) {
        String name = new File(e.path()).getName();
        String where = e.path().length() > name.length() ? e.path().substring(0, e.path().length() - name.length()) : "";
        switch (e.event()) {
            case "folder_missing":
                return Notice.of(Notice.WATCH, Notice.Severity.WARNING, "Watched folder unavailable", e.path());
            case "folder_back":
                return Notice.of(Notice.WATCH, Notice.Severity.INFO, "Watched folder is back", e.path());
            case "bulk":
                return bulk ? Notice.of(Notice.WATCH, Notice.Severity.WARNING, "Many changes at once",
                        e.size() + " changes in " + e.path()) : null;
            default:
                break;
        }
        String verb = switch (e.event()) {
            case "created" -> "created";
            case "deleted" -> "deleted";
            default -> "changed";
        };
        if (e.has("sensitive") && sensitive) {
            return Notice.of(Notice.WATCH, Notice.Severity.CRITICAL, "Sensitive file " + verb, name + "\n" + where);
        }
        if (e.has("large") && large) {
            return Notice.of(Notice.WATCH, Notice.Severity.WARNING, "Large file " + verb,
                    name + " (" + Sizes.human(e.size()) + ")\n" + where);
        }
        if (all) {
            return Notice.of(Notice.WATCH, Notice.Severity.INFO, "File " + verb, name + "\n" + where);
        }
        return null;
    }

    private void popup(Notice n) {
        long now = System.currentTimeMillis();
        synchronized (buffer) {
            if (now - windowStart > 10_000) {
                windowStart = now;
                windowCount = 0;
            }
            if (windowCount >= 4) {
                suppressed++;
                return;
            }
            windowCount++;
        }
        notices.post(n);
    }

    /** Writes buffered events to the log and reports alerts that were held back. */
    void flush() {
        List<WatchStore.Event> batch;
        int held = 0;
        synchronized (buffer) {
            batch = new ArrayList<>(buffer);
            buffer.clear();
            if (suppressed > 0 && System.currentTimeMillis() - windowStart > 10_000) {
                held = suppressed;
                suppressed = 0;
            }
        }
        store.addEvents(batch);
        if (held > 0) {
            notices.post(Notice.of(Notice.WATCH, Notice.Severity.WARNING, held + " more alerts",
                    "More watched files changed. All of them are in the Watch List log.")
                    .with(new Notice.Action("Open Watch List", opener::run)));
        }
    }

    private static String text(JsonObject o, String name) {
        return o.has(name) && o.get(name).isJsonPrimitive() ? o.get(name).getAsString() : "";
    }

    @Override
    public void close() {
        synchronized (this) {
            closed = true;
        }
        store.removeConfigListener(configListener);
        settings.removeListener(settingsListener);
        scheduler.shutdownNow();
        flush();
    }
}
