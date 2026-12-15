package com.vitalsoft.filestudio.runtime;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/** One run of one worker process. */
public final class Job {
    private static final Logger LOG = Logger.getLogger(Job.class.getName());
    private static final int MAX_STORED_EVENTS = 200;

    private final String id;
    private final String moduleId;
    private final JsonObject params;
    private final Process process;
    private final Duration cancelTimeout;
    private final JobListener listener;
    private final JobStore store;
    private final Instant startedAt = Instant.now();
    private final CompletableFuture<Job> done = new CompletableFuture<>();
    private final Deque<String> stderrTail = new ArrayDeque<>();
    /** Writes to the worker can block, so they have their own thread. */
    private final ExecutorService stdin;

    private volatile JobState state = JobState.RUNNING;
    private volatile boolean forced;
    /** The worker reported an outcome, then had to be ended because it did not exit. */
    private volatile boolean lingered;
    private volatile Instant finishedAt;
    private volatile Instant lastHeartbeat = Instant.now();
    private volatile JsonObject summary;
    private volatile String error;
    // Set by the stdout thread only.
    private volatile JobState reported;
    private int events;

    Job(String id, String moduleId, JsonObject params, Process process, Duration cancelTimeout,
        JobListener listener, JobStore store) {
        this.id = id;
        this.moduleId = moduleId;
        this.params = params;
        this.process = process;
        this.cancelTimeout = cancelTimeout;
        this.listener = listener;
        this.store = store;
        this.stdin = Executors.newSingleThreadExecutor(r -> daemon(r, "job-stdin-" + id));
    }

    void begin() {
        store.started(this);
        send(Protocol.start(id, params));
        Thread out = daemon(this::readStdout, "job-stdout-" + id);
        Thread err = daemon(this::readStderr, "job-stderr-" + id);
        out.start();
        err.start();
        daemon(() -> supervise(out, err), "job-" + id).start();
    }

    /** Asks the worker to stop; it is killed if it has not exited within the timeout. */
    public synchronized void cancel() {
        if (state != JobState.RUNNING) {
            return;
        }
        state = JobState.CANCEL_REQUESTED;
        send(Protocol.cancel(id));
        notifyState();
        CompletableFuture.delayedExecutor(cancelTimeout.toMillis(), TimeUnit.MILLISECONDS).execute(() -> {
            if (process.isAlive()) {
                forced = true;
                kill();
            }
        });
    }

    /**
     * Sends a command to a running worker (protocol extension for services, see WORKER_PROTOCOL.md). Returns false if the
     * job is no longer running. The worker's answers arrive as ordinary "item" messages.
     */
    public boolean command(String name, JsonObject data) {
        if (state != JobState.RUNNING) {
            return false;
        }
        send(Protocol.command(id, name, data));
        return true;
    }

    /** When the worker last proved it was alive ("heartbeat" every few seconds); the start time before the first one. */
    public Instant lastHeartbeat() {
        return lastHeartbeat;
    }

    void kill() {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
    }

    private void send(String line) {
        try {
            stdin.execute(() -> {
                try {
                    OutputStream out = process.getOutputStream();
                    out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                    out.flush();
                } catch (IOException e) {
                    LOG.log(Level.FINE, "Worker stdin closed", e);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            LOG.log(Level.FINE, "Job already finished", e);
        }
    }

    private void readStdout() {
        try (InputStream in = new BufferedInputStream(process.getInputStream())) {
            String line;
            while ((line = Protocol.readLine(in)) != null) {
                JsonObject message = Protocol.parse(line, id);
                if (message == null) {
                    LOG.warning(() -> "Ignored a malformed line from " + moduleId);
                    continue;
                }
                try {
                    handle(message);
                } catch (RuntimeException e) {
                    LOG.log(Level.WARNING, "Bad message from " + moduleId, e);
                }
            }
        } catch (IOException e) {
            LOG.log(Level.FINE, "Worker stdout closed", e);
        }
    }

    private void handle(JsonObject message) {
        String type = message.get("type").getAsString();
        if (reported != null) {
            return; // Exactly one terminal message counts.
        }
        switch (type) {
            case "completed" -> {
                summary = message.has("summary") && message.get("summary").isJsonObject()
                        ? message.getAsJsonObject("summary") : new JsonObject();
                reported = JobState.COMPLETED;
            }
            case "cancelled" -> reported = JobState.CANCELLED;
            case "error" -> {
                String text = text(message, "message");
                String path = text(message, "path");
                record("error", path.isEmpty() ? text : path + ": " + text);
                if (message.has("fatal") && message.get("fatal").getAsBoolean()) {
                    error = text;
                    reported = JobState.FAILED;
                }
                deliver(type, message);
            }
            case "warning" -> {
                record(type, text(message, "message"));
                deliver(type, message);
            }
            case "progress", "message", "item" -> deliver(type, message);
            case "heartbeat" -> lastHeartbeat = Instant.now();
            default -> { } // ready, started and unknown types
        }
    }

    private void record(String type, String text) {
        if (events < MAX_STORED_EVENTS) {
            store.event(this, ++events, type, text);
        }
    }

    private void deliver(String type, JsonObject message) {
        try {
            listener.message(this, type, message);
        } catch (RuntimeException e) {
            LOG.log(Level.SEVERE, "Job listener failed", e);
        }
    }

    private void readStderr() {
        try (InputStream in = new BufferedInputStream(process.getErrorStream())) {
            String line;
            while ((line = Protocol.readLine(in)) != null) {
                String text = line.length() > 500 ? line.substring(0, 500) : line.stripTrailing();
                LOG.info(() -> "[" + moduleId + "] " + text);
                synchronized (stderrTail) {
                    stderrTail.add(text);
                    while (stderrTail.size() > 10) {
                        stderrTail.remove();
                    }
                }
            }
        } catch (IOException e) {
            LOG.log(Level.FINE, "Worker stderr closed", e);
        }
    }

    /** Waits for the process and decides the final state. */
    private void supervise(Thread out, Thread err) {
        try {
            // A worker that has reported an outcome but lingers is stopped.
            while (!process.waitFor(200, TimeUnit.MILLISECONDS)) {
                if (reported != null && !process.waitFor(cancelTimeout.toMillis(), TimeUnit.MILLISECONDS)) {
                    lingered = true;
                    kill();
                }
            }
            out.join(5000);
            err.join(1000);
        } catch (InterruptedException e) {
            kill();
            Thread.currentThread().interrupt();
        }
        finish();
    }

    private void finish() {
        int exit = process.isAlive() ? -1 : process.exitValue();
        synchronized (this) {
            JobState result = reported;
            if (result == JobState.COMPLETED && exit != 0 && !forced && !lingered) {
                result = JobState.FAILED;
                error = "The worker reported success but exited with code " + exit + ".";
            }
            if (result == null) {
                if (state == JobState.CANCEL_REQUESTED) {
                    result = JobState.CANCELLED;
                } else {
                    result = JobState.FAILED;
                    synchronized (stderrTail) {
                        error = "The worker stopped unexpectedly (exit code " + exit + ")."
                                + (stderrTail.isEmpty() ? "" : " " + stderrTail.peekLast());
                    }
                }
            }
            if (result != JobState.CANCELLED) {
                forced = false;
            }
            finishedAt = Instant.now();
            state = result;
        }
        stdin.shutdown();
        store.finished(this);
        notifyState();
        done.complete(this);
    }

    private void notifyState() {
        try {
            listener.stateChanged(this);
        } catch (RuntimeException e) {
            LOG.log(Level.SEVERE, "Job listener failed", e);
        }
    }

    private static String text(JsonObject o, String name) {
        JsonElement v = o.get(name);
        return v != null && v.isJsonPrimitive() ? v.getAsString() : "";
    }

    private static Thread daemon(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        return t;
    }

    public String id() { return id; }
    public String moduleId() { return moduleId; }
    public JsonObject params() { return params; }
    public JobState state() { return state; }
    /** True when a cancelled worker had to be killed. */
    public boolean forced() { return forced; }
    public Instant startedAt() { return startedAt; }
    public Instant finishedAt() { return finishedAt; }
    /** Set when completed. */
    public JsonObject summary() { return summary; }
    /** Set when failed. */
    public String error() { return error; }
    public CompletableFuture<Job> done() { return done; }
}
