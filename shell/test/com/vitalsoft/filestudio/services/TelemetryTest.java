package com.vitalsoft.filestudio.services;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import com.vitalsoft.filestudio.application.AppContext;
import com.vitalsoft.filestudio.runtime.JobListener;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class TelemetryTest {
    @TempDir Path dir;

    /** A local stand-in for the statistics server. */
    private static final class Server implements AutoCloseable {
        final HttpServer http;
        final List<String> bodies = new CopyOnWriteArrayList<>();
        final AtomicInteger status = new AtomicInteger(200);
        volatile String answer = "{\"ok\":true}";

        Server() throws Exception {
            http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            http.createContext("/", ex -> {
                bodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                byte[] out = answer.getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(status.get(), out.length);
                ex.getResponseBody().write(out);
                ex.close();
            });
            http.start();
        }

        String url() { return "http://127.0.0.1:" + http.getAddress().getPort() + "/collect"; }

        @Override public void close() { http.stop(0); }
    }

    private SettingsService settings() throws Exception {
        Presets p = Presets.load();
        return new SettingsService(Database.open(dir.resolve("t.db")), p.defaultSettings());
    }

    @Test
    void nothingIsRecordedUnlessTickedAndAddressed() throws Exception {
        SettingsService s = settings();
        assertTrue(s.get(TelemetryService.ENDPOINT).startsWith("https://script.google.com/macros/s/"), "built in");
        assertFalse(s.getBoolean(TelemetryService.ENABLED), "off by default");
        TelemetryService t = new TelemetryService(s, "9.9.9", dir.resolve("q"));
        t.start();
        t.moduleRun("demo-worker", "completed");
        assertTrue(t.queue().isEmpty(), "off by default, although an address is built in");
        s.set(TelemetryService.ENDPOINT, ""); // the cases below are about a missing or unsuitable address
        s.set(TelemetryService.ENABLED, true);
        t.start();
        assertTrue(t.queue().isEmpty(), "ticked but no address");
        assertTrue(t.statusText().contains("not available in this installation"));
        s.set(TelemetryService.ENDPOINT, "http://example.com/x");
        t.start();
        assertTrue(t.queue().isEmpty(), "plain http to another host is refused");
        s.set(TelemetryService.ENDPOINT, "https://127.0.0.1:9/x");
        t.start();
        assertEquals(1, t.queue().size());
    }

    @Test
    void onlyStrictlyShapedFieldsAreAccepted() {
        assertTrue(TelemetryService.valid("module_run", "duplicate-finder", "completed"));
        assertTrue(TelemetryService.valid("update", "app", "ok"));
        assertTrue(TelemetryService.valid("crash", "", "java.lang.IllegalStateException"));
        for (String bad : new String[] {"/home/me/secret.txt", "C:\\Users\\me\\a.docx", "my file.txt", "a.b", "../x", "UPPER", "", "a--b", "-a"}) {
            assertFalse(TelemetryService.valid("module_run", bad, "completed"), bad);
            assertFalse(TelemetryService.valid("market", bad, "install"), bad);
        }
        assertFalse(TelemetryService.valid("crash", "", "Failed to open /home/me/a.txt"), "messages are not class names");
        assertFalse(TelemetryService.valid("start", "x", ""));
        assertFalse(TelemetryService.valid("filename", "a", "b"));
    }

    @Test
    void batchesAreSentOnceKeptOnFailureAndBounded() throws Exception {
        try (Server srv = new Server()) {
            SettingsService s = settings();
            s.set(TelemetryService.ENABLED, true);
            s.set(TelemetryService.ENDPOINT, srv.url());
            TelemetryService t = new TelemetryService(s, "9.9.9", dir.resolve("q"));
            t.start();
            t.moduleRun("demo-worker", "failed");
            t.update("app", true);
            t.crash(new IllegalStateException("secret /home/me/a.txt"));
            srv.status.set(500);
            assertFalse(t.flush());
            assertEquals(4, t.queue().size(), "kept for the next try");
            srv.status.set(200);
            srv.answer = "{\"ok\":false}";
            assertFalse(t.flush(), "a reply that does not say ok is not an acceptance");
            srv.answer = "{\"ok\":true}";
            assertTrue(t.flush());
            assertTrue(t.queue().isEmpty());
            assertTrue(t.flush(), "nothing left is fine");

            JsonObject sent = JsonParser.parseString(srv.bodies.get(srv.bodies.size() - 1)).getAsJsonObject();
            assertEquals(1, sent.get("v").getAsInt());
            assertEquals("9.9.9", sent.get("app").getAsString());
            assertEquals(t.installId(), sent.get("client").getAsString());
            assertEquals(Set.of("v", "client", "app", "os", "tz", "events"), sent.keySet());
            JsonArray ev = sent.getAsJsonArray("events");
            assertEquals(4, ev.size());
            String all = srv.bodies.get(srv.bodies.size() - 1);
            assertTrue(all.contains("java.lang.IllegalStateException"));
            assertFalse(all.contains("secret") || all.contains("/home"), "no message text, no paths");

            for (int i = 0; i < TelemetryService.MAX_QUEUE + 50; i++) {
                t.moduleRun("demo-worker", "completed");
            }
            assertTrue(t.queue().size() <= TelemetryService.MAX_QUEUE);
        }
    }

    @Test
    void untickingDiscardsQueueAndResetChangesTheId() throws Exception {
        SettingsService s = settings();
        s.set(TelemetryService.ENABLED, true);
        s.set(TelemetryService.ENDPOINT, "http://127.0.0.1:9/x"); // nothing listens here
        Path q = dir.resolve("q");
        TelemetryService t = new TelemetryService(s, "9.9.9", q);
        t.start();
        t.close(); // no server: persists what is waiting
        assertTrue(Files.exists(q.resolve("pending.json")));
        TelemetryService again = new TelemetryService(s, "9.9.9", q);
        assertEquals(1, again.queue().size(), "the queue survives a restart");
        String id = again.installId();
        assertEquals(id, again.installId(), "stable");
        again.resetId();
        assertNotEquals(id, again.installId());
        assertTrue(again.queue().isEmpty());
        again.start();
        s.set(TelemetryService.ENABLED, false);
        assertTrue(again.queue().isEmpty());
        assertFalse(Files.exists(q.resolve("pending.json")));
        assertTrue(again.preview().contains("\"events\": []"));
    }

    @Test
    void aTamperedQueueFileCannotAddOddEvents() throws Exception {
        SettingsService s = settings();
        s.set(TelemetryService.ENABLED, true);
        s.set(TelemetryService.ENDPOINT, "https://127.0.0.1:9/x");
        Path q = Files.createDirectories(dir.resolve("q"));
        Files.writeString(q.resolve("pending.json"),
                "[{\"t\":\"x\",\"type\":\"module_run\",\"id\":\"/etc/passwd\",\"value\":\"completed\"},"
                        + "{\"t\":\"x\",\"type\":\"start\"},{\"junk\":1}]");
        assertEquals(1, new TelemetryService(s, "1", q).queue().size());
        Files.writeString(q.resolve("pending.json"), "not json");
        assertTrue(new TelemetryService(s, "1", q).queue().isEmpty());
    }

    @Test
    void realJobsAreCountedByModuleIdAndNeverLeakTheirInputs() throws Exception {
        try (Server srv = new Server();
             AppContext c = AppContext.open(dir.resolve("data"), List.of(Path.of(System.getProperty("filestudio.test.modules"))))) {
            c.settings().set(TelemetryService.ENABLED, true);
            c.settings().set(TelemetryService.ENDPOINT, srv.url());
            var module = c.registry().descriptor("duplicate-finder");
            assertNotNull(module);
            Path secret = Files.createDirectories(dir.resolve("passwords-abraham"));
            Files.writeString(secret.resolve("Documents-private.txt"), "x");
            // One run that works, one on a folder that does not exist (so it fails). Neither folder name may be sent.
            for (Path root : new Path[] {secret, dir.resolve("missing-passwords-abraham")}) {
                JsonObject params = new JsonObject();
                params.addProperty("root", root.toString());
                JsonObject options = new JsonObject();
                options.addProperty("action", "report");
                options.addProperty("keep", "oldest");
                options.addProperty("recursive", true);
                params.add("options", options);
                var done = new java.util.concurrent.CountDownLatch(1);
                c.jobs().start(module, params, new JobListener() {
                    @Override public void stateChanged(com.vitalsoft.filestudio.runtime.Job job) {
                        if (job.state().isFinished()) {
                            done.countDown();
                        }
                    }
                });
                assertTrue(done.await(30, java.util.concurrent.TimeUnit.SECONDS));
            }
            Thread.sleep(300);
            assertTrue(c.telemetry().flush());
            String body = srv.bodies.get(0);
            assertTrue(body.contains("\"id\":\"duplicate-finder\"") && body.contains("\"value\":\"completed\"") && body.contains("\"value\":\"failed\""), body);
            for (String forbidden : new String[] {"passwords", "abraham", "Documents", dir.toString(), "not available"}) {
                assertFalse(body.contains(forbidden), forbidden + " must not be sent: " + body);
            }
        }
    }

    @Test
    void offMeansNoJobEventsAndNoNetworkAtAll() throws Exception {
        try (Server srv = new Server();
             AppContext c = AppContext.open(dir.resolve("data"), List.of(Path.of(System.getProperty("filestudio.test.modules"))))) {
            c.settings().set(TelemetryService.ENDPOINT, srv.url()); // address set, box not ticked
            c.telemetry().start();
            c.telemetry().crash(new RuntimeException());
            assertFalse(c.telemetry().flush());
            assertTrue(srv.bodies.isEmpty());
            assertTrue(c.telemetry().queue().isEmpty());
        }
    }
}
