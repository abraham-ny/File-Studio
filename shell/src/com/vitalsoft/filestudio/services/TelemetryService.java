package com.vitalsoft.filestudio.services;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.vitalsoft.filestudio.runtime.Job;
import com.vitalsoft.filestudio.runtime.JobState;
import com.vitalsoft.filestudio.runtime.JobStore;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Optional, anonymous usage statistics.
 *
 * <p>Off unless the person ticks Settings, Privacy. Nothing is recorded or sent while it is off or while no statistics
 * address is configured (this build ships none). Only the fixed kinds of event below exist; every field is checked
 * against a strict pattern before it is queued, so a file name, path or argument cannot end up in an event by accident.
 * Sending is batched, best effort and never needed by any feature: a failure keeps a bounded queue and tries later.
 *
 * <ul>
 *   <li>{@code start}: FileStudio started (this is what makes a "daily active installation").</li>
 *   <li>{@code module_run}: module id and {@code completed|failed|cancelled}. Never the inputs or results.</li>
 *   <li>{@code update}: module id or {@code app}, and {@code ok|failed}.</li>
 *   <li>{@code market}: module id and {@code install|remove}.</li>
 *   <li>{@code crash}: the exception class name only (no message, no stack, which can contain paths).</li>
 * </ul>
 */
public final class TelemetryService implements AutoCloseable {
    public static final String ENABLED = "privacy.telemetry";
    public static final String ID_KEY = "privacy.installId";
    public static final String ENDPOINT = "telemetry.endpoint";
    static final int MAX_QUEUE = 500;
    static final int BATCH = 25;

    private static final Pattern ID = Pattern.compile("[a-z0-9]+(-[a-z0-9]+)*");
    private static final Pattern CLASS = Pattern.compile("[A-Za-z0-9_.$]{1,100}");
    private static final Gson PRETTY = new GsonBuilder().setPrettyPrinting().create();

    public record Event(String time, String type, String id, String value) {
        JsonObject json() {
            JsonObject o = new JsonObject();
            o.addProperty("t", time);
            o.addProperty("type", type);
            if (!id.isEmpty()) {
                o.addProperty("id", id);
            }
            if (!value.isEmpty()) {
                o.addProperty("value", value);
            }
            return o;
        }
    }

    private final SettingsService settings;
    private final String appVersion;
    private final Path queueFile;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final List<Event> queue = new ArrayList<>();
    private ScheduledExecutorService timer;
    private boolean loaded;
    private boolean closed;
    private volatile String lastResult = "";

    public TelemetryService(SettingsService settings, String appVersion, Path dir) {
        this.settings = settings;
        this.appVersion = appVersion;
        this.queueFile = dir.resolve("pending.json");
        // Unticking the box (or resetting it to the default) throws away anything still waiting, on disk too.
        settings.addListener(key -> {
            if (ENABLED.equals(key) && !settings.getBoolean(ENABLED)) {
                discard();
            }
        });
    }

    /** True when events would actually be recorded: ticked, and an acceptable address is set. */
    public boolean active() {
        return settings.getBoolean(ENABLED) && endpoint() != null;
    }

    /** The statistics address, or null if none is set or it is not https (http only for this computer, for tests). */
    URI endpoint() {
        String s = settings.get(ENDPOINT).trim();
        if (s.isEmpty()) {
            return null;
        }
        try {
            URI u = URI.create(s);
            boolean local = "localhost".equals(u.getHost()) || "127.0.0.1".equals(u.getHost());
            if ("https".equalsIgnoreCase(u.getScheme()) || ("http".equalsIgnoreCase(u.getScheme()) && local)) {
                return u;
            }
        } catch (IllegalArgumentException ignored) {
            // falls through
        }
        return null;
    }

    /** Short sentence for Settings: what is happening right now. */
    public String statusText() {
        if (!settings.getBoolean(ENABLED)) {
            return "Off. Nothing is recorded or sent.";
        }
        if (endpoint() == null) {
            return "Ticked, but statistics are not available in this installation, so nothing is recorded or sent.";
        }
        return queue().size() + " event(s) waiting. " + (lastResult.isEmpty() ? "" : "Last send: " + lastResult);
    }

    // ---- recording ----------------------------------------------------------------------------------------------

    public void start() {
        add("start", "", "");
    }

    public void moduleRun(String moduleId, String state) {
        if (List.of("completed", "failed", "cancelled").contains(state)) {
            add("module_run", moduleId, state);
        }
    }

    public void update(String idOrApp, boolean ok) {
        add("update", idOrApp, ok ? "ok" : "failed");
    }

    public void market(String moduleId, String action) {
        if (action.equals("install") || action.equals("remove")) {
            add("market", moduleId, action);
        }
    }

    public void crash(Throwable t) {
        if (t != null) {
            add("crash", "", t.getClass().getName());
        }
    }

    /** Wraps the job history so that finished user-run jobs are counted. The history itself is unchanged. */
    public JobStore jobStore(JobStore inner) {
        return new JobStore() {
            @Override public void started(Job job) { inner.started(job); }
            @Override public void event(Job job, int sequence, String type, String message) { inner.event(job, sequence, type, message); }
            @Override public void finished(Job job) {
                inner.finished(job);
                JobState s = job.state();
                if (s.isFinished()) {
                    moduleRun(job.moduleId(), s.name().toLowerCase(Locale.ROOT));
                }
            }
        };
    }

    private void add(String type, String id, String value) {
        try {
            if (!active() || !valid(type, id, value)) {
                return;
            }
            boolean flushNow;
            synchronized (this) {
                load();
                queue.add(new Event(Instant.now().toString(), type, id, value));
                while (queue.size() > MAX_QUEUE) {
                    queue.remove(0);
                }
                flushNow = queue.size() >= BATCH;
                ensureTimer();
            }
            if (flushNow && timer != null) {
                timer.execute(this::flush);
            }
        } catch (RuntimeException ignored) {
            // Statistics must never break a feature.
        }
    }

    static boolean valid(String type, String id, String value) {
        return switch (type) {
            case "start" -> id.isEmpty() && value.isEmpty();
            case "module_run", "market" -> ID.matcher(id).matches() && id.length() <= 64 && !value.isEmpty();
            case "update" -> (id.equals("app") || ID.matcher(id).matches() && id.length() <= 64) && !value.isEmpty();
            case "crash" -> id.isEmpty() && CLASS.matcher(value).matches();
            default -> false;
        };
    }

    // ---- what would be sent ------------------------------------------------------------------------------------------

    public synchronized List<Event> queue() {
        load();
        return List.copyOf(queue);
    }

    /** Exactly the text of the next upload, for "View what is collected". */
    public String preview() {
        return PRETTY.toJson(envelope(queue()));
    }

    private JsonObject envelope(List<Event> events) {
        JsonObject o = new JsonObject();
        o.addProperty("v", 1);
        o.addProperty("client", installId());
        o.addProperty("app", appVersion);
        o.addProperty("os", os());
        o.addProperty("tz", ZoneId.systemDefault().getId());
        JsonArray a = new JsonArray();
        events.forEach(e -> a.add(e.json()));
        o.add("events", a);
        return o;
    }

    static String os() {
        String n = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        return n.contains("win") ? "windows" : n.contains("mac") ? "macos" : n.contains("linux") ? "linux" : "other";
    }

    /** The random installation id (created on first use). It is derived from nothing about the computer or person. */
    public String installId() {
        String id = settings.get(ID_KEY);
        if (id.length() < 16) {
            id = UUID.randomUUID().toString();
            settings.set(ID_KEY, id);
        }
        return id;
    }

    /** New random id; events waiting under the old one are discarded. */
    public synchronized void resetId() {
        queue.clear();
        loaded = true;
        persist();
        settings.set(ID_KEY, UUID.randomUUID().toString());
    }

    /** Called when the box is unticked: drops anything queued, on disk too. */
    public synchronized void discard() {
        queue.clear();
        loaded = true;
        try {
            Files.deleteIfExists(queueFile);
        } catch (IOException ignored) {
            // nothing else to do
        }
    }

    // ---- sending -------------------------------------------------------------------------------------------------

    /** Sends what is queued; true if the server accepted it. Never throws. */
    public boolean flush() {
        URI to = endpoint();
        if (to == null || !settings.getBoolean(ENABLED)) {
            return false;
        }
        List<Event> batch;
        synchronized (this) {
            load();
            if (queue.isEmpty()) {
                return true;
            }
            batch = List.copyOf(queue.subList(0, Math.min(queue.size(), 100)));
        }
        try {
            HttpRequest rq = HttpRequest.newBuilder(to).timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "text/plain;charset=UTF-8")
                    .POST(HttpRequest.BodyPublishers.ofString(envelope(batch).toString(), StandardCharsets.UTF_8)).build();
            HttpClient c = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NORMAL).build();
            HttpResponse<String> r = c.send(rq, HttpResponse.BodyHandlers.ofString());
            boolean ok = r.statusCode() / 100 == 2 && accepted(r.body());
            if (ok) {
                synchronized (this) {
                    queue.removeAll(batch);
                    persist();
                }
                lastResult = "sent " + batch.size() + " event(s) at " + Instant.now();
            } else {
                lastResult = "the server did not accept it (HTTP " + r.statusCode() + "); will retry";
            }
            return ok;
        } catch (IOException | RuntimeException e) {
            lastResult = "could not reach the server; will retry";
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static boolean accepted(String body) {
        try {
            JsonElement e = JsonParser.parseString(body);
            return e.isJsonObject() && e.getAsJsonObject().has("ok") && e.getAsJsonObject().get("ok").getAsBoolean();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void ensureTimer() {
        if (timer == null && !closed) {
            timer = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "telemetry");
                t.setDaemon(true);
                return t;
            });
            timer.scheduleWithFixedDelay(this::flush, 1, 15, TimeUnit.MINUTES);
        }
    }

    // ---- persistence of the queue (only while on) ---------------------------------------------------------------------

    private void load() {
        if (loaded) {
            return;
        }
        loaded = true;
        try {
            if (Files.isRegularFile(queueFile)) {
                for (JsonElement e : JsonParser.parseString(Files.readString(queueFile)).getAsJsonArray()) {
                    JsonObject o = e.getAsJsonObject();
                    Event ev = new Event(str(o, "t"), str(o, "type"), str(o, "id"), str(o, "value"));
                    if (valid(ev.type(), ev.id(), ev.value())) { // a tampered file cannot add anything odd
                        queue.add(ev);
                    }
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // a bad queue file is simply dropped
        }
    }

    private static String str(JsonObject o, String k) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : "";
    }

    private void persist() {
        try {
            if (queue.isEmpty()) {
                Files.deleteIfExists(queueFile);
                return;
            }
            Files.createDirectories(queueFile.getParent());
            JsonArray a = new JsonArray();
            queue.forEach(e -> a.add(e.json()));
            Files.writeString(queueFile, a.toString());
        } catch (IOException ignored) {
            // best effort
        }
    }

    @Override
    public void close() {
        boolean on = active();
        synchronized (this) {
            closed = true;
            if (timer != null) {
                timer.shutdownNow();
            }
        }
        if (on) {
            flush(); // one last best-effort attempt (5 s connect, 15 s total at most)
            synchronized (this) {
                persist();
            }
        }
    }
}
