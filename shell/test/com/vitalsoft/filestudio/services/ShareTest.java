package com.vitalsoft.filestudio.services;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.vitalsoft.filestudio.application.AppContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ShareTest {
    @TempDir Path dir;

    private static void await(String what, java.util.function.BooleanSupplier done) throws Exception {
        long end = System.currentTimeMillis() + 20_000;
        while (!done.getAsBoolean()) {
            if (System.currentTimeMillis() > end) {
                fail("Timed out waiting for " + what);
            }
            Thread.sleep(50);
        }
    }

    private static boolean failNow(AppContext c) {
        if (c.share().status() == ShareManager.Status.FAILED) {
            fail("The share failed: " + c.share().detail());
        }
        return false;
    }

    @Test
    void parametersCarryFoldersOptionsAndIgnoreRules() throws Exception {
        try (AppContext c = AppContext.open(dir.resolve("data"))) {
            c.share().setFolders(List.of("/a", "/b"));
            assertEquals(List.of("/a", "/b"), c.share().folders());
            c.settings().set("share.requireKey", false);
            c.watch().addRule("*.tmp", "");
            JsonObject p = c.share().parameters(c.share().folders());
            assertEquals(2, p.getAsJsonArray("shares").size());
            assertFalse(p.getAsJsonObject("options").get("require_key").getAsBoolean());
            assertEquals(8765, p.getAsJsonObject("options").get("port").getAsInt());
            assertEquals(60, p.getAsJsonObject("options").get("auto_stop_minutes").getAsInt());
            assertEquals("*.tmp", p.getAsJsonArray("ignore").get(0).getAsString());
        }
    }

    @Test
    void serverMessageIsParsed() {
        JsonObject d = JsonParser.parseString("{\"kind\":\"server\",\"port\":8766,\"key\":\"k\",\"urls\":[{\"label\":\"Address\",\"url\":\"http://10.0.0.2:8766/?k=k\"}],"
                + "\"qr\":[\"101\",\"010\"],\"shares\":[\"docs\"],\"local_url\":\"http://filestudio.local:8766/?k=k\"}").getAsJsonObject();
        var r = ShareManager.parseServer(d);
        assertEquals(8766, r.port());
        assertEquals(List.of("http://10.0.0.2:8766/?k=k"), r.urls());
        assertEquals(2, r.qr().size());
        assertEquals("http://filestudio.local:8766/?k=k", r.localUrl());
    }

    @Test
    void nothingStartsWithoutFolders() throws Exception {
        try (AppContext c = AppContext.open(dir.resolve("data"))) {
            assertFalse(c.share().start());
            assertEquals(ShareManager.Status.FAILED, c.share().status());
        }
    }

    @Test
    void realWorkerSharesAFolderAndStops() throws Exception {
        Path shared = Files.createDirectories(dir.resolve("photos"));
        Files.writeString(shared.resolve("hello.txt"), "hello from the share");
        Files.writeString(shared.resolve(".env"), "SECRET=1");
        try (AppContext c = AppContext.open(dir.resolve("data"))) {
            assertTrue(c.share().available(), c.registry().problems().toString());
            c.settings().set("share.port", "0");
            c.settings().set("share.localName", "");
            c.share().setFolders(List.of(shared.toString()));
            assertTrue(c.share().start());
            await("the share to run (" + "status/detail shown on failure)", () -> c.share().status() == ShareManager.Status.RUNNING || failNow(c));
            var r = c.share().running();
            assertFalse(r.key().isEmpty());
            assertTrue(r.port() > 0);
            HttpClient http = HttpClient.newBuilder().cookieHandler(new CookieManager()).followRedirects(HttpClient.Redirect.NORMAL).build();
            String base = "http://127.0.0.1:" + r.port();
            assertEquals(401, http.send(HttpRequest.newBuilder(URI.create(base + "/")).build(), HttpResponse.BodyHandlers.ofString()).statusCode());
            var listing = http.send(HttpRequest.newBuilder(URI.create(base + "/?k=" + r.key())).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, listing.statusCode());
            assertTrue(listing.body().contains("photos"));
            var dir = http.send(HttpRequest.newBuilder(URI.create(base + "/photos/")).build(), HttpResponse.BodyHandlers.ofString());
            assertTrue(dir.body().contains("hello.txt") && !dir.body().contains(".env"));
            var file = http.send(HttpRequest.newBuilder(URI.create(base + "/photos/hello.txt")).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals("hello from the share", file.body());
            await("the access log", () -> c.share().accessLog().stream().anyMatch(a -> a.path().equals("/photos/hello.txt")));
            c.share().stop();
            await("the share to stop", () -> c.share().status() == ShareManager.Status.OFF);
            assertNull(c.share().running());
            assertThrows(java.io.IOException.class, () -> http.send(HttpRequest.newBuilder(URI.create(base + "/")).build(), HttpResponse.BodyHandlers.ofString()));
        }
    }
}
