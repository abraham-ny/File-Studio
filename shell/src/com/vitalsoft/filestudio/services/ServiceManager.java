package com.vitalsoft.filestudio.services;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.reflect.TypeToken;
import com.vitalsoft.filestudio.runtime.Job;
import com.vitalsoft.filestudio.runtime.JobListener;
import com.vitalsoft.filestudio.runtime.JobManager;
import com.vitalsoft.filestudio.runtime.JobStore;
import com.vitalsoft.filestudio.runtime.ModuleDescriptor;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Supervises long-running workers ("services"): one running instance per service, a start policy, a health check
 * (the worker's own heartbeat), graceful stop, crash detection with bounded restarts and back-off, and the version
 * that is running. A service is a module whose descriptor has presentation mode "background".
 *
 * Single instance: the manager never starts a second copy while one is running, and a lock file per service keeps a
 * second FileStudio process (or one left behind by a crash) from starting another. IPC with a service is the same
 * JSON Lines protocol as for any worker, over its own stdin and stdout, so nothing listens on a port or a socket.
 */
public final class ServiceManager implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(ServiceManager.class.getName());
    private static final Gson GSON = new Gson();

    public enum State { STOPPED, RUNNING, RESTARTING, FAILED, UNAVAILABLE, EXTERNAL }

    public enum Start { AUTO, MANUAL }

    /** What a feature registers: how to start its service and what to do with what it says. */
    public record Spec(String id, String name, Start defaultStart, Supplier<JsonObject> params,
                       Consumer<JsonObject> onItem, Consumer<String> onFailure) { }

    public record Status(String id, String name, State state, String detail, String version, String previousVersion,
                         int restartsInWindow, Instant since, Instant lastHeartbeat, Start start) { }

    /** Timings; tests use short ones. */
    public record Timing(long healthMillis, long stallMillis, long stableMillis, long backoffBaseMillis,
                         long failureWindowMillis, int maxFailures) {
        public static Timing normal() {
            return new Timing(5_000, 30_000, 60_000, 2_000, 600_000, 5);
        }
    }

    private static final class Entry {
        final Spec spec;
        State state = State.STOPPED;
        String detail = "Not started.";
        Job job;
        FileChannel lockChannel;
        FileLock lock;
        String version = "";
        String previousVersion = "";
        final Deque<Long> failures = new ArrayDeque<>();
        ScheduledFuture<?> restart;
        boolean wanted;
        long startedAt;
        Instant since = Instant.now();
        String stallReason;

        Entry(Spec spec) {
            this.spec = spec;
        }
    }

    private final JobManager jobs;
    private final ModuleRegistry registry;
    private final SettingsService settings;
    private final Path dir;
    private final Timing timing;
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "service-manager");
        t.setDaemon(true);
        return t;
    });
    private boolean closed;

    public ServiceManager(JobManager jobs, ModuleRegistry registry, SettingsService settings, Path dir) {
        this(jobs, registry, settings, dir, Timing.normal());
    }

    ServiceManager(JobManager jobs, ModuleRegistry registry, SettingsService settings, Path dir, Timing timing) {
        this.jobs = jobs;
        this.registry = registry;
        this.settings = settings;
        this.dir = dir;
        this.timing = timing;
        scheduler.scheduleWithFixedDelay(this::healthCheck, timing.healthMillis(), timing.healthMillis(), TimeUnit.MILLISECONDS);
    }

    // ---- registration and policy

    public synchronized void register(Spec spec) {
        Entry e = new Entry(spec);
        Map<String, Map<String, String>> known = readVersions();
        Map<String, String> v = known.get(spec.id());
        if (v != null) {
            e.version = v.getOrDefault("version", "");
            e.previousVersion = v.getOrDefault("previous", "");
        }
        entries.put(spec.id(), e);
    }

    public Start startPolicy(String id) {
        Entry e = entry(id);
        String s = settings.get("services." + id + ".start");
        return s.equals("manual") ? Start.MANUAL : s.equals("auto") ? Start.AUTO : e == null ? Start.MANUAL : e.spec.defaultStart();
    }

    public void setStartPolicy(String id, Start start) {
        settings.set("services." + id + ".start", start == Start.AUTO ? "auto" : "manual");
        notifyListeners();
    }

    /** Starts every service whose policy says "with FileStudio". */
    public void startAll() {
        List<String> ids;
        synchronized (this) {
            ids = new ArrayList<>(entries.keySet());
        }
        ids.stream().filter(id -> startPolicy(id) == Start.AUTO).forEach(this::start);
    }

    // ---- status

    private synchronized Entry entry(String id) {
        return entries.get(id);
    }

    public synchronized List<Status> statuses() {
        return entries.values().stream().map(this::status).toList();
    }

    public synchronized Status status(String id) {
        Entry e = entries.get(id);
        return e == null ? null : status(e);
    }

    private Status status(Entry e) {
        long cutoff = System.currentTimeMillis() - timing.failureWindowMillis();
        int recent = (int) e.failures.stream().filter(t -> t > cutoff).count();
        return new Status(e.spec.id(), e.spec.name(), e.state, e.detail, e.version, e.previousVersion, recent, e.since,
                e.job == null ? null : e.job.lastHeartbeat(), startPolicy(e.spec.id()));
    }

    public void addListener(Runnable r) { listeners.add(r); }

    public void removeListener(Runnable r) { listeners.remove(r); }

    private void notifyListeners() {
        for (Runnable r : listeners) {
            try {
                r.run();
            } catch (RuntimeException ex) {
                LOG.log(Level.WARNING, "A service listener failed", ex);
            }
        }
    }

    private void set(Entry e, State state, String detail) {
        synchronized (this) {
            if (e.state != state) {
                e.since = Instant.now();
            }
            e.state = state;
            e.detail = detail;
        }
        notifyListeners();
    }

    // ---- start

    /** Starts the service unless it is already running (a healthy instance is reused). */
    public void start(String id) {
        Entry e = entry(id);
        if (e == null) {
            throw new IllegalArgumentException("Unknown service " + id);
        }
        synchronized (this) {
            if (closed) {
                return;
            }
            e.wanted = true;
            cancelRestart(e);
            if (e.job != null && !e.job.state().isFinished()) {
                return;
            }
        }
        doStart(e);
    }

    private void doStart(Entry e) {
        ModuleDescriptor worker = registry.descriptor(e.spec.id());
        if (worker == null) {
            set(e, State.UNAVAILABLE, "The " + e.spec.name() + " module is not installed.");
            return;
        }
        synchronized (this) {
            if (closed || (e.job != null && !e.job.state().isFinished())) {
                return;
            }
            if (!acquireLock(e)) {
                set(e, State.EXTERNAL, e.lock == null && e.lockChannel == null
                        ? "Another FileStudio is already running this service." : "Could not lock the service.");
                return;
            }
            try {
                e.stallReason = null;
                e.job = jobs.start(worker, e.spec.params().get(), new Listener(e), JobStore.NONE);
                e.startedAt = System.currentTimeMillis();
            } catch (IOException | RuntimeException ex) {
                releaseLock(e);
                LOG.log(Level.WARNING, "Could not start " + e.spec.id(), ex);
                recordFailure(e, "could not be started: " + ex.getMessage());
                return;
            }
            trackVersion(e, worker.version());
        }
        set(e, State.RUNNING, "Running.");
    }

    private boolean acquireLock(Entry e) {
        try {
            Files.createDirectories(dir);
            e.lockChannel = FileChannel.open(dir.resolve(e.spec.id() + ".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            e.lock = e.lockChannel.tryLock();
            if (e.lock == null) {
                e.lockChannel.close();
                e.lockChannel = null;
                return false;
            }
            return true;
        } catch (OverlappingFileLockException ex) {
            return false; // held in this process by another entry of the same id: treated as "already running"
        } catch (IOException ex) {
            LOG.log(Level.WARNING, "Could not lock " + e.spec.id(), ex);
            return true; // the lock is a safeguard; not being able to take it must not stop the service
        }
    }

    private void releaseLock(Entry e) {
        try {
            if (e.lock != null) {
                e.lock.release();
            }
            if (e.lockChannel != null) {
                e.lockChannel.close();
            }
        } catch (IOException ex) {
            LOG.log(Level.FINE, "Could not release lock", ex);
        } finally {
            e.lock = null;
            e.lockChannel = null;
        }
    }

    private void trackVersion(Entry e, String running) {
        if (!running.equals(e.version)) {
            e.previousVersion = e.version;
            e.version = running;
            Map<String, Map<String, String>> all = readVersions();
            all.put(e.spec.id(), Map.of("version", e.version, "previous", e.previousVersion));
            try {
                Files.createDirectories(dir);
                Files.writeString(dir.resolve("versions.json"), GSON.toJson(all));
            } catch (IOException ex) {
                LOG.log(Level.FINE, "Could not save service versions", ex);
            }
        }
    }

    private Map<String, Map<String, String>> readVersions() {
        try {
            Path f = dir.resolve("versions.json");
            if (Files.isRegularFile(f)) {
                Map<String, Map<String, String>> m = GSON.fromJson(Files.readString(f),
                        new TypeToken<Map<String, Map<String, String>>>() { }.getType());
                if (m != null) {
                    return new LinkedHashMap<>(m);
                }
            }
        } catch (IOException | RuntimeException ex) {
            LOG.log(Level.FINE, "Could not read service versions", ex);
        }
        return new LinkedHashMap<>();
    }

    // ---- running

    private final class Listener implements JobListener {
        private final Entry e;

        Listener(Entry e) {
            this.e = e;
        }

        @Override
        public void message(Job source, String type, JsonObject message) {
            if (type.equals("item") && message.has("data") && message.get("data").isJsonObject()) {
                try {
                    e.spec.onItem().accept(message.getAsJsonObject("data"));
                } catch (RuntimeException ex) {
                    LOG.log(Level.WARNING, "A service handler failed for " + e.spec.id(), ex);
                }
            }
        }

        @Override
        public void stateChanged(Job source) {
            if (!source.state().isFinished()) {
                return;
            }
            String why;
            synchronized (ServiceManager.this) {
                if (e.job != source || closed) {
                    return; // stopped on purpose
                }
                e.job = null;
                releaseLock(e);
                why = e.stallReason != null ? e.stallReason
                        : source.state() == com.vitalsoft.filestudio.runtime.JobState.FAILED ? source.error() : "it ended unexpectedly";
            }
            try {
                scheduler.execute(() -> recordFailure(e, why));
            } catch (RejectedExecutionException ex) {
                // closing
            }
        }
    }

    private void recordFailure(Entry e, String why) {
        long now = System.currentTimeMillis();
        int count;
        boolean again;
        synchronized (this) {
            e.failures.addLast(now);
            while (!e.failures.isEmpty() && e.failures.peekFirst() < now - timing.failureWindowMillis()) {
                e.failures.pollFirst();
            }
            count = e.failures.size();
            again = e.wanted && !closed && count <= timing.maxFailures();
        }
        String text = e.spec.name() + " stopped: " + why;
        if (again) {
            long delay = Math.min(60_000L, timing.backoffBaseMillis() << Math.min(count - 1, 5));
            set(e, State.RESTARTING, text + ". Restarting in " + Math.max(1, delay / 1000) + " s.");
            synchronized (this) {
                if (!closed) {
                    try {
                        e.restart = scheduler.schedule(() -> doStart(e), delay, TimeUnit.MILLISECONDS);
                    } catch (RejectedExecutionException ex) {
                        // closing
                    }
                }
            }
        } else {
            set(e, State.FAILED, text + (e.wanted ? ". It stopped too often and will not be restarted automatically." : "."));
        }
        try {
            e.spec.onFailure().accept(text);
        } catch (RuntimeException ex) {
            LOG.log(Level.WARNING, "A service failure handler failed", ex);
        }
    }

    private void healthCheck() {
        List<Entry> running;
        synchronized (this) {
            running = entries.values().stream().filter(x -> x.job != null && x.state == State.RUNNING).toList();
        }
        long now = System.currentTimeMillis();
        for (Entry e : running) {
            Job job;
            synchronized (this) {
                job = e.job;
                if (job == null) {
                    continue;
                }
                if (now - e.startedAt > timing.stableMillis()) {
                    e.failures.clear(); // it has been fine for a while: past crashes no longer count
                }
            }
            if (!job.state().isFinished() && now - job.lastHeartbeat().toEpochMilli() > timing.stallMillis()) {
                LOG.warning(() -> e.spec.id() + " has not sent a heartbeat for " + timing.stallMillis() + " ms; restarting it");
                synchronized (this) {
                    e.stallReason = "it stopped responding";
                }
                job.cancel(); // graceful first; the job manager kills it if it does not exit
            }
        }
    }

    // ---- stop

    /** Stops the service gracefully (it gets the cancel timeout to exit, then it is killed) and keeps it stopped. */
    public void stop(String id) {
        Entry e = entry(id);
        if (e == null) {
            return;
        }
        stopEntry(e, true);
    }

    public void restart(String id) {
        Entry e = entry(id);
        if (e == null) {
            throw new IllegalArgumentException("Unknown service " + id);
        }
        stopEntry(e, false);
        synchronized (this) {
            e.failures.clear();
        }
        start(id);
    }

    private void stopEntry(Entry e, boolean stay) {
        Job old;
        synchronized (this) {
            if (stay) {
                e.wanted = false;
            }
            cancelRestart(e);
            old = e.job;
            e.job = null;
        }
        if (old != null && !old.state().isFinished()) {
            old.cancel();
            try {
                old.done().get(30, TimeUnit.SECONDS);
            } catch (Exception ex) {
                LOG.log(Level.WARNING, e.spec.id() + " did not stop in time", ex);
            }
        }
        synchronized (this) {
            releaseLock(e);
        }
        if (stay || e.state != State.UNAVAILABLE) {
            set(e, State.STOPPED, stay ? "Stopped." : "Restarting...");
        }
    }

    private void cancelRestart(Entry e) {
        if (e.restart != null) {
            e.restart.cancel(false);
            e.restart = null;
        }
    }

    // ---- talking to a service

    /** Sends a command to a running service; false if it is not running. */
    public boolean command(String id, String name, JsonObject data) {
        Job job;
        synchronized (this) {
            Entry e = entries.get(id);
            job = e == null ? null : e.job;
        }
        return job != null && job.command(name, data);
    }

    public boolean isRunning(String id) {
        Status s = status(id);
        return s != null && s.state() == State.RUNNING;
    }

    @Override
    public void close() {
        List<Entry> all;
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            all = new ArrayList<>(entries.values());
        }
        scheduler.shutdownNow();
        for (Entry e : all) {
            stopEntry(e, true);
        }
        listeners.clear();
    }

    /** For tests and the Services page: how long a service has been up. */
    public Duration uptime(String id) {
        synchronized (this) {
            Entry e = entries.get(id);
            return e == null || e.job == null ? Duration.ZERO : Duration.ofMillis(System.currentTimeMillis() - e.startedAt);
        }
    }
}
