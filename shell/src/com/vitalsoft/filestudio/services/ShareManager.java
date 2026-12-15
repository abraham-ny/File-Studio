package com.vitalsoft.filestudio.services;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.vitalsoft.filestudio.notifications.Notice;
import com.vitalsoft.filestudio.notifications.NotificationCenter;
import com.vitalsoft.filestudio.runtime.Job;
import com.vitalsoft.filestudio.runtime.JobListener;
import com.vitalsoft.filestudio.runtime.JobManager;
import com.vitalsoft.filestudio.runtime.JobState;
import com.vitalsoft.filestudio.runtime.JobStore;
import com.vitalsoft.filestudio.runtime.ModuleDescriptor;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * FileShare: runs the file-share worker, which serves chosen folders read-only to other devices on the local
 * network. Sharing never starts by itself; it stops when the person stops it, when the time limit ends, or when
 * FileStudio quits.
 */
public final class ShareManager implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(ShareManager.class.getName());
    static final String MODULE = "file-share";
    static final int LOG_LIMIT = 200;

    public enum Status { OFF, STARTING, RUNNING, FAILED, UNAVAILABLE }

    /** What the worker reported when the server was up. */
    public record Running(int port, String key, List<String> urls, String localUrl, List<String> qr, List<String> shares) { }

    public record Access(long time, String client, String method, String path, int status, long bytes) { }

    private final SettingsService settings;
    private final ModuleRegistry registry;
    private final JobManager jobs;
    private final NotificationCenter notices;
    private final WatchStore watch;
    private final CopyOnWriteArrayList<Runnable> listeners = new CopyOnWriteArrayList<>();
    private final Deque<Access> log = new ArrayDeque<>();
    private Job job;
    private volatile Status status = Status.OFF;
    private volatile String detail = "Sharing is off.";
    private volatile Running running;
    private volatile boolean closed;

    public ShareManager(SettingsService settings, ModuleRegistry registry, JobManager jobs, NotificationCenter notices,
                        WatchStore watch) {
        this.settings = settings;
        this.registry = registry;
        this.jobs = jobs;
        this.notices = notices;
        this.watch = watch;
    }

    public Status status() { return status; }

    public String detail() { return detail; }

    public Running running() { return running; }

    public synchronized List<Access> accessLog() { return List.copyOf(log); }

    public boolean available() { return registry.descriptor(MODULE) != null; }

    public void addListener(Runnable r) { listeners.add(r); }

    public void removeListener(Runnable r) { listeners.remove(r); }

    private void set(Status s, String text) {
        status = s;
        detail = text;
        listeners.forEach(Runnable::run);
    }

    /** The folders chosen for sharing, in order. */
    public List<String> folders() {
        return Arrays.stream(settings.get("share.folders").split("\n")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    public void setFolders(List<String> folders) {
        settings.set("share.folders", String.join("\n", folders));
        listeners.forEach(Runnable::run);
    }

    JsonObject parameters(List<String> folders) {
        JsonObject p = new JsonObject();
        JsonArray shares = new JsonArray();
        for (String f : folders) {
            JsonObject s = new JsonObject();
            s.addProperty("path", f);
            shares.add(s);
        }
        p.add("shares", shares);
        JsonObject o = new JsonObject();
        o.addProperty("port", settings.getInt("share.port", 0, 65535));
        o.addProperty("require_key", settings.getBoolean("share.requireKey"));
        o.addProperty("auto_stop_minutes", settings.getInt("share.autoStopMinutes", 0, 1440));
        o.addProperty("include_hidden", settings.getBoolean("share.includeHidden"));
        o.addProperty("local_name", settings.get("share.localName").trim());
        p.add("options", o);
        JsonArray ignore = new JsonArray();
        watch.activePatterns().forEach(ignore::add);
        p.add("ignore", ignore);
        return p;
    }

    /** Starts sharing the chosen folders. Returns false (with the reason in detail()) if it cannot. */
    public synchronized boolean start() {
        if (closed || job != null) {
            return false;
        }
        ModuleDescriptor worker = registry.descriptor(MODULE);
        if (worker == null) {
            set(Status.UNAVAILABLE, "The FileShare module is not installed.");
            return false;
        }
        List<String> folders = folders();
        if (folders.isEmpty()) {
            set(Status.FAILED, "Add at least one folder to share.");
            return false;
        }
        running = null;
        log.clear();
        try {
            job = jobs.start(worker, parameters(folders), new Listener(), JobStore.NONE);
            set(Status.STARTING, "Starting...");
            return true;
        } catch (IOException | RuntimeException e) {
            LOG.log(Level.WARNING, "Could not start sharing", e);
            job = null;
            set(Status.FAILED, "Sharing could not start: " + e.getMessage());
            return false;
        }
    }

    /** Stops sharing and waits briefly for the server to close. */
    public void stop() {
        Job old;
        synchronized (this) {
            old = job;
        }
        if (old == null || old.state().isFinished()) {
            return;
        }
        old.cancel();
        try {
            old.done().get(15, TimeUnit.SECONDS);
        } catch (Exception e) {
            LOG.log(Level.WARNING, "The share did not stop in time", e);
        }
    }

    private final class Listener implements JobListener {
        @Override
        public void message(Job source, String type, JsonObject message) {
            if (type.equals("warning") && message.has("message")) {
                detail = message.get("message").getAsString();
                listeners.forEach(Runnable::run);
            }
            if (!type.equals("item") || !message.has("data") || !message.get("data").isJsonObject()) {
                return;
            }
            JsonObject d = message.getAsJsonObject("data");
            String kind = text(d, "kind");
            if (kind.equals("server")) {
                running = parseServer(d);
                set(Status.RUNNING, running.urls().isEmpty()
                        ? "Sharing, but no local network address was found. Only this computer can open it."
                        : "Sharing on your local network.");
            } else if (kind.equals("access")) {
                synchronized (ShareManager.this) {
                    log.addFirst(new Access(d.has("time") ? d.get("time").getAsLong() : 0, text(d, "client"), text(d, "method"),
                            text(d, "path"), d.has("status") ? d.get("status").getAsInt() : 0,
                            d.has("bytes") ? d.get("bytes").getAsLong() : 0));
                    while (log.size() > LOG_LIMIT) {
                        log.removeLast();
                    }
                }
                listeners.forEach(Runnable::run);
            }
        }

        @Override
        public void stateChanged(Job source) {
            if (!source.state().isFinished()) {
                return;
            }
            synchronized (ShareManager.this) {
                if (job == source) {
                    job = null;
                }
            }
            running = null;
            if (source.state() == JobState.FAILED) {
                set(Status.FAILED, "Sharing stopped: " + source.error());
            } else {
                set(Status.OFF, "Sharing is off.");
                JsonObject s = source.summary();
                if (!closed && s != null && s.has("reason") && s.get("reason").getAsString().startsWith("the time limit")) {
                    notices.post(Notice.of(Notice.JOBS, Notice.Severity.INFO, "Sharing stopped",
                            "The time limit ended, so FileShare closed the share. Start it again from FileShare."));
                }
            }
        }
    }

    static Running parseServer(JsonObject d) {
        return new Running(d.has("port") ? d.get("port").getAsInt() : 0, text(d, "key"), strings(d, "urls", true),
                text(d, "local_url"), strings(d, "qr", false), strings(d, "shares", false));
    }

    private static List<String> strings(JsonObject d, String key, boolean urlObjects) {
        List<String> out = new ArrayList<>();
        if (d.has(key) && d.get(key).isJsonArray()) {
            for (JsonElement e : d.getAsJsonArray(key)) {
                if (urlObjects && e.isJsonObject() && e.getAsJsonObject().has("url")) {
                    out.add(e.getAsJsonObject().get("url").getAsString());
                } else if (!urlObjects && e.isJsonPrimitive()) {
                    out.add(e.getAsString());
                }
            }
        }
        return out;
    }

    private static String text(JsonObject o, String key) {
        return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : "";
    }

    @Override
    public void close() {
        closed = true;
        stop();
    }
}
