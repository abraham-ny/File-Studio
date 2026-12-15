package com.vitalsoft.filestudio.services;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.vitalsoft.filestudio.runtime.Job;
import com.vitalsoft.filestudio.runtime.JobListener;
import com.vitalsoft.filestudio.runtime.JobManager;
import com.vitalsoft.filestudio.runtime.JobState;
import com.vitalsoft.filestudio.runtime.JobStore;
import com.vitalsoft.filestudio.runtime.ModuleDescriptor;

import java.io.IOException;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * How much space each kind of file takes in the home folder, for the dashboard chart. The first scan only
 * happens when the person asks for it; after that it is refreshed about once a week while the app runs.
 */
public final class StorageSummary implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(StorageSummary.class.getName());
    static final String MODULE = "storage-analyzer";
    static final String KEY = "storage.summary";
    static final long REFRESH_MS = 7L * 24 * 3600 * 1000;

    /** What the last scan found. bytes are per kind and add up to total. */
    public record Result(long time, String root, long total, long files, Map<FileKinds, Long> bytes) {
        public long of(FileKinds kind) {
            return bytes.getOrDefault(kind, 0L);
        }

        /** The kind that uses the most space, ignoring "Other". Null when nothing was found. */
        public FileKinds largest() {
            FileKinds best = null;
            for (FileKinds k : FileKinds.values()) {
                if (k != FileKinds.OTHER && of(k) > 0 && (best == null || of(k) > of(best))) {
                    best = k;
                }
            }
            return best;
        }

        JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("time", time);
            o.addProperty("root", root);
            o.addProperty("total", total);
            o.addProperty("files", files);
            JsonObject b = new JsonObject();
            bytes.forEach((k, v) -> b.addProperty(k.name(), v));
            o.add("bytes", b);
            return o;
        }
    }

    private final SettingsService settings;
    private final ModuleRegistry registry;
    private final JobManager jobs;
    private final CopyOnWriteArrayList<Runnable> listeners = new CopyOnWriteArrayList<>();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "storage-summary");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean scanning;
    private volatile boolean closed;
    private volatile String lastError = "";
    private java.util.function.LongSupplier clock = System::currentTimeMillis;

    public StorageSummary(SettingsService settings, ModuleRegistry registry, JobManager jobs) {
        this.settings = settings;
        this.registry = registry;
        this.jobs = jobs;
    }

    void setClock(java.util.function.LongSupplier clock) {
        this.clock = clock;
    }

    public void start() {
        timer.scheduleWithFixedDelay(this::refreshIfStale, 5, 60, TimeUnit.MINUTES);
    }

    public void addListener(Runnable r) {
        listeners.add(r);
    }

    public void removeListener(Runnable r) {
        listeners.remove(r);
    }

    public boolean scanning() {
        return scanning;
    }

    public String lastError() {
        return lastError;
    }

    /** True when the storage analyzer module is installed, so a scan can be run. */
    public boolean available() {
        return registry.descriptor(MODULE) != null;
    }

    public static Path defaultRoot() {
        return Path.of(System.getProperty("user.home"));
    }

    /** The stored result, or null when there is none or it cannot be read. */
    public Result last() {
        return parse(settings.get(KEY));
    }

    static Result parse(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            JsonObject o = com.google.gson.JsonParser.parseString(json).getAsJsonObject();
            Map<FileKinds, Long> bytes = new EnumMap<>(FileKinds.class);
            JsonObject b = o.getAsJsonObject("bytes");
            for (FileKinds k : FileKinds.values()) {
                if (b.has(k.name())) {
                    bytes.put(k, Math.max(0, b.get(k.name()).getAsLong()));
                }
            }
            return new Result(o.get("time").getAsLong(), o.get("root").getAsString(), o.get("total").getAsLong(),
                    o.get("files").getAsLong(), bytes);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Turns the worker's summary into per-kind bytes; whatever the type list does not cover counts as Other. */
    static Result fromSummary(JsonObject summary, String root, long now) {
        long total = summary.get("total_bytes").getAsLong();
        Map<FileKinds, Long> bytes = new EnumMap<>(FileKinds.class);
        long covered = 0;
        JsonObject types = summary.has("by_type") ? summary.getAsJsonObject("by_type") : new JsonObject();
        for (Map.Entry<String, JsonElement> e : types.entrySet()) {
            long size = e.getValue().getAsJsonObject().get("size").getAsLong();
            bytes.merge(FileKinds.of(e.getKey()), size, Long::sum);
            covered += size;
        }
        if (total > covered) {
            bytes.merge(FileKinds.OTHER, total - covered, Long::sum);
        }
        long files = summary.has("files") ? summary.get("files").getAsLong() : 0;
        return new Result(now, root, Math.max(total, covered), files, bytes);
    }

    private void refreshIfStale() {
        Result r = last();
        if (r != null && clock.getAsLong() - r.time() >= REFRESH_MS) {
            scan();
        }
    }

    /** Starts a scan of the home folder. Does nothing if one is already running. */
    public synchronized boolean scan() {
        ModuleDescriptor worker = registry.descriptor(MODULE);
        if (worker == null || scanning || closed) {
            return false;
        }
        String root = defaultRoot().toString();
        JsonObject params = new JsonObject();
        params.addProperty("root", root);
        JsonObject options = new JsonObject();
        options.addProperty("summary_only", true);
        options.addProperty("top", 500);
        params.add("options", options);
        scanning = true;
        lastError = "";
        try {
            jobs.start(worker, params, new JobListener() {
                @Override
                public void stateChanged(Job job) {
                    if (!job.state().isFinished()) {
                        return;
                    }
                    if (job.state() == JobState.COMPLETED && job.summary() != null && job.summary().has("total_bytes")) {
                        try {
                            settings.set(KEY, fromSummary(job.summary(), root, clock.getAsLong()).toJson().toString());
                        } catch (RuntimeException e) {
                            lastError = "The scan result could not be read.";
                        }
                    } else if (job.state() == JobState.FAILED) {
                        lastError = String.valueOf(job.error());
                    }
                    scanning = false;
                    listeners.forEach(Runnable::run);
                }
            }, JobStore.NONE);
        } catch (IOException | RuntimeException e) {
            LOG.log(Level.WARNING, "Could not start the storage scan", e);
            scanning = false;
            lastError = "The scan could not be started.";
            return false;
        }
        listeners.forEach(Runnable::run);
        return true;
    }

    @Override
    public void close() {
        closed = true;
        timer.shutdownNow();
    }
}
