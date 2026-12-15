package com.vitalsoft.filestudio.services;

import com.google.gson.JsonObject;
import com.vitalsoft.filestudio.application.AppContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

class ServiceManagerTest {
    @TempDir Path dir;

    private static void await(String what, Callable<Boolean> c) throws Exception {
        long end = System.currentTimeMillis() + 20_000;
        while (!c.call()) {
            assertTrue(System.currentTimeMillis() < end, "timed out waiting for " + what);
            Thread.sleep(25);
        }
    }

    /** A module made of a small shell script, so the tests control exactly how the service misbehaves. */
    private Path scriptModule(Path root, String id, String body) throws Exception {
        Path m = Files.createDirectories(root.resolve(id));
        Files.writeString(m.resolve("module.json"), "{\"schema_version\":1,\"id\":\"" + id + "\",\"family\":\"t\",\"name\":\"" + id
                + "\",\"version\":\"1.0.0\",\"description\":\"d\",\"publisher\":\"t\",\"type\":\"service\",\"edition\":\"free\",\"executable\":\""
                + id + "\",\"protocol\":1,\"presentation\":{\"mode\":\"background\",\"template\":\"utility\",\"category\":\"t\"},"
                + "\"capabilities\":[],\"minimum_shell_version\":\"3.0.0\"}");
        Path exe = m.resolve(id);
        Files.writeString(exe, "#!/bin/sh\n" + body + "\n");
        Files.setPosixFilePermissions(exe, PosixFilePermissions.fromString("rwxr-xr-x"));
        return m;
    }

    private static ServiceManager.Spec spec(String id, AtomicInteger failures, List<String> why) {
        return new ServiceManager.Spec(id, id, ServiceManager.Start.MANUAL, JsonObject::new, d -> { }, w -> {
            failures.incrementAndGet();
            why.add(w);
        });
    }

    @Test
    void aCrashingServiceIsRestartedWithABoundAndThenGivenUp() throws Exception {
        assumeFalse(System.getProperty("os.name").startsWith("Windows"));
        Path root = Files.createDirectories(dir.resolve("mods"));
        scriptModule(root, "crashy", "read line\nexit 3");
        try (AppContext c = AppContext.open(dir.resolve("data"), List.of(root))) {
            ServiceManager m = new ServiceManager(c.jobs(), c.registry(), c.settings(), dir.resolve("svc"),
                    new ServiceManager.Timing(100, 60_000, 60_000, 30, 60_000, 3));
            AtomicInteger failures = new AtomicInteger();
            List<String> why = new CopyOnWriteArrayList<>();
            m.register(spec("crashy", failures, why));
            m.start("crashy");
            await("it to be given up", () -> m.status("crashy").state() == ServiceManager.State.FAILED);
            assertEquals(4, failures.get(), "the first run and three restarts");
            assertEquals(4, m.status("crashy").restartsInWindow());
            assertTrue(m.status("crashy").detail().contains("will not be restarted"), m.status("crashy").detail());
            assertTrue(why.get(0).contains("stopped unexpectedly"), why.get(0));

            m.restart("crashy"); // a person can try again; the count starts over
            await("another failure", () -> failures.get() > 4);
            m.close();
        }
    }

    @Test
    void aServiceThatStopsSendingHeartbeatsIsRestarted() throws Exception {
        assumeFalse(System.getProperty("os.name").startsWith("Windows"));
        Path root = Files.createDirectories(dir.resolve("mods"));
        scriptModule(root, "silent", "read line\nsleep 300");
        try (AppContext c = AppContext.open(dir.resolve("data"), List.of(root))) {
            c.settings().set("jobs.cancelTimeoutSeconds", "1");
            ServiceManager m = new ServiceManager(c.jobs(), c.registry(), c.settings(), dir.resolve("svc"),
                    new ServiceManager.Timing(100, 600, 60_000, 30, 60_000, 1));
            AtomicInteger failures = new AtomicInteger();
            List<String> why = new CopyOnWriteArrayList<>();
            m.register(spec("silent", failures, why));
            m.start("silent");
            await("the stall to be noticed", () -> failures.get() >= 1);
            assertTrue(why.get(0).contains("stopped responding"), why.get(0));
            m.close();
        }
    }

    @Test
    void oneInstanceAtATimeEvenAcrossManagers() throws Exception {
        String modules = System.getProperty("filestudio.test.modules");
        try (AppContext c = AppContext.open(dir.resolve("data"), List.of(Path.of(modules)))) {
            JsonObject p = new JsonObject();
            p.addProperty("adapter", "test");
            ServiceManager.Spec s = new ServiceManager.Spec("notification-host", "Host", ServiceManager.Start.MANUAL, () -> p, d -> { }, w -> { });
            ServiceManager first = new ServiceManager(c.jobs(), c.registry(), c.settings(), dir.resolve("svc"));
            first.register(s);
            first.start("notification-host");
            first.start("notification-host");
            first.start("notification-host");
            await("running", () -> first.isRunning("notification-host"));
            assertEquals(1, c.jobs().activeCount(), "starting a running service again does nothing");
            assertEquals("1.0.0", first.status("notification-host").version());

            ServiceManager second = new ServiceManager(c.jobs(), c.registry(), c.settings(), dir.resolve("svc"));
            second.register(s);
            second.start("notification-host");
            assertEquals(ServiceManager.State.EXTERNAL, second.status("notification-host").state(), "another manager must not start a second copy");
            assertEquals(1, c.jobs().activeCount());

            first.stop("notification-host");
            assertEquals(ServiceManager.State.STOPPED, first.status("notification-host").state());
            second.start("notification-host"); // the lock was released by the graceful stop
            await("the second manager to take over", () -> second.isRunning("notification-host"));
            second.close();
            first.close();
            assertTrue(Files.readString(dir.resolve("svc").resolve("versions.json")).contains("1.0.0"));
        }
    }

    @Test
    void policyIsStoredAndOnlyAutoServicesStartWithTheApplication() throws Exception {
        String modules = System.getProperty("filestudio.test.modules");
        try (AppContext c = AppContext.open(dir.resolve("data"), List.of(Path.of(modules)))) {
            JsonObject p = new JsonObject();
            p.addProperty("adapter", "test");
            ServiceManager m = new ServiceManager(c.jobs(), c.registry(), c.settings(), dir.resolve("svc"));
            m.register(new ServiceManager.Spec("notification-host", "Host", ServiceManager.Start.MANUAL, () -> p, d -> { }, w -> { }));
            m.register(new ServiceManager.Spec("missing-service", "Missing", ServiceManager.Start.AUTO, JsonObject::new, d -> { }, w -> { }));
            assertEquals(ServiceManager.Start.MANUAL, m.startPolicy("notification-host"));
            m.startAll();
            assertEquals(ServiceManager.State.STOPPED, m.status("notification-host").state());
            assertEquals(ServiceManager.State.UNAVAILABLE, m.status("missing-service").state());
            m.setStartPolicy("notification-host", ServiceManager.Start.AUTO);
            assertEquals(ServiceManager.Start.AUTO, m.startPolicy("notification-host"));
            m.startAll();
            await("auto start", () -> m.isRunning("notification-host"));
            assertTrue(m.command("notification-host", "close", new JsonObject()));
            m.close();
            assertFalse(m.command("notification-host", "close", new JsonObject()), "nothing runs after close");
        }
    }
}
