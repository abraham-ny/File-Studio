package com.vitalsoft.filestudio.runtime;

import com.google.gson.JsonObject;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.IntConsumer;

/** Launches workers and keeps track of the running ones. */
public final class JobManager implements AutoCloseable {
    private final JobStore store;
    private final Duration cancelTimeout;
    private final ConcurrentHashMap<String, Job> active = new ConcurrentHashMap<>();
    private final List<IntConsumer> listeners = new CopyOnWriteArrayList<>();
    private boolean closed;

    public JobManager(JobStore store, Duration cancelTimeout) {
        this.store = store;
        this.cancelTimeout = cancelTimeout;
    }

    /** The executable comes from a validated descriptor; no shell is involved. */
    public Job start(ModuleDescriptor module, JsonObject params, JobListener listener) throws IOException {
        return start(module, params, listener, store);
    }

    /** As above, with its own history target (background jobs use {@link JobStore#NONE}). */
    public synchronized Job start(ModuleDescriptor module, JsonObject params, JobListener listener, JobStore jobStore)
            throws IOException {
        if (closed) {
            throw new IOException("FileStudio is closing.");
        }
        if (Protocol.start("00000000-0000-0000-0000-000000000000", params).length() >= Protocol.MAX_LINE_BYTES / 3) {
            throw new IOException("The job settings are too large. Select fewer items.");
        }
        ProcessBuilder builder = new ProcessBuilder(module.command()).directory(module.directory().toFile());
        if (module.command().size() > 1 && !System.getProperty("os.name").startsWith("Windows")) {
            // Java workers need a UTF-8 file system encoding to handle accented file names.
            String locale = System.getenv("LC_ALL") != null ? System.getenv("LC_ALL") : System.getenv("LANG");
            if (locale == null || !locale.toUpperCase(java.util.Locale.ROOT).contains("UTF")) {
                builder.environment().put("LC_ALL", "C.UTF-8");
            }
        }
        Process process = builder.start();
        Job job = new Job(UUID.randomUUID().toString(), module.id(), params.deepCopy(), process,
                cancelTimeout, listener, jobStore);
        active.put(job.id(), job);
        job.done().thenRun(() -> {
            active.remove(job.id());
            changed();
        });
        changed();
        job.begin();
        return job;
    }

    public int activeCount() {
        return active.size();
    }

    /** Called with the number of running jobs, on a runtime thread. */
    public void addCountListener(IntConsumer listener) {
        listeners.add(listener);
    }

    private void changed() {
        int count = active.size();
        listeners.forEach(l -> l.accept(count));
    }

    /** Cancels everything and waits; anything still running is killed. */
    @Override
    public void close() {
        List<Job> running;
        synchronized (this) {
            closed = true;
            listeners.clear();
            running = List.copyOf(active.values());
        }
        running.forEach(Job::cancel);
        long deadline = System.nanoTime() + cancelTimeout.plusSeconds(3).toNanos();
        for (Job job : running) {
            try {
                job.done().get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (TimeoutException | ExecutionException e) {
                job.kill();
            } catch (InterruptedException e) {
                job.kill();
                Thread.currentThread().interrupt();
            }
        }
    }
}
