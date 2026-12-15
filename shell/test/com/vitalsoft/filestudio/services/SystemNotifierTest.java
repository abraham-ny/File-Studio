package com.vitalsoft.filestudio.services;

import com.vitalsoft.filestudio.application.AppContext;
import com.vitalsoft.filestudio.notifications.Notice;
import com.vitalsoft.filestudio.notifications.SystemNotifier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class SystemNotifierTest {
    @TempDir Path dir;

    private static List<Path> roots() {
        return List.of(Path.of(System.getProperty("filestudio.test.modules")));
    }

    private static void await(String what, Callable<Boolean> c) throws Exception {
        long end = System.currentTimeMillis() + 20_000;
        while (!c.call()) {
            assertTrue(System.currentTimeMillis() < end, "timed out waiting for " + what);
            Thread.sleep(50);
        }
    }

    private record Fixture(AppContext c, SystemNotifier n, List<String> popups, AtomicBoolean windowActive) { }

    private Fixture open(String mode, String adapter) throws Exception {
        AppContext c = AppContext.open(dir.resolve("data"), roots());
        c.settings().set("notifications.system", mode);
        c.settings().set("notifications.hostAdapter", adapter);
        List<String> popups = new CopyOnWriteArrayList<>();
        AtomicBoolean active = new AtomicBoolean(true);
        SystemNotifier n = new SystemNotifier(c.services(), c.settings(), (notice, s) -> popups.add(notice.title()), active::get, Runnable::run);
        return new Fixture(c, n, popups, active);
    }

    @Test
    void offAndAnOpenWindowUseThePopup() throws Exception {
        Fixture f = open("hidden", "test");
        try (AppContext c = f.c()) {
            f.n().present(Notice.of(Notice.JOBS, Notice.Severity.INFO, "open window", ""), 5);
            assertEquals(List.of("open window"), f.popups());
            assertEquals(ServiceManager.State.STOPPED, c.services().status(SystemNotifier.HOST).state(), "the host is not started for nothing");
            c.settings().set("notifications.system", "off");
            f.windowActive().set(false);
            f.n().present(Notice.of(Notice.JOBS, Notice.Severity.INFO, "off", ""), 5);
            assertEquals(2, f.popups().size());
            assertEquals(ServiceManager.State.STOPPED, c.services().status(SystemNotifier.HOST).state());
        }
    }

    @Test
    void aHiddenWindowUsesTheHostAndButtonsComeBack() throws Exception {
        Fixture f = open("hidden", "test");
        try (AppContext c = f.c()) {
            f.windowActive().set(false);
            AtomicBoolean pressed = new AtomicBoolean();
            f.n().present(Notice.of(Notice.JOBS, Notice.Severity.SUCCESS, "Done", "3 files").about("bulk-renamer", "j1")
                    .with(new Notice.Action("Open", () -> pressed.set(true))), 5);
            await("the button to be reported", pressed::get);
            assertTrue(f.popups().isEmpty(), "a system notification replaces the popup, it does not add to it");
            assertEquals("test", f.n().adapter());
            assertTrue(c.services().isRunning(SystemNotifier.HOST));
            assertFalse(c.services().status(SystemNotifier.HOST).version().isEmpty());
        } finally {
            f.n().close();
        }
    }

    @Test
    void aHostThatCannotStartFallsBackToThePopupAndStopsRetryingForEachNotice() throws Exception {
        Fixture f = open("always", "no-such-adapter");
        try (AppContext c = f.c()) {
            f.n().present(Notice.of(Notice.JOBS, Notice.Severity.INFO, "first", ""), 5);
            await("the fallback", () -> f.popups().contains("first"));
            await("the service to give up or restart", () -> c.services().status(SystemNotifier.HOST).state() != ServiceManager.State.RUNNING);
            f.n().present(Notice.of(Notice.JOBS, Notice.Severity.INFO, "second", ""), 5);
            await("the second fallback", () -> f.popups().contains("second"));
        } finally {
            f.n().close();
        }
    }

    @Test
    void aSystemErrorForOneNoticeStillShowsItAsAPopup() throws Exception {
        Fixture f = open("always", "test");
        try (AppContext c = f.c()) {
            f.n().present(Notice.of(Notice.JOBS, Notice.Severity.INFO, "ok", ""), 5);
            await("ready", () -> !f.n().adapter().isEmpty());
            f.n().present(Notice.of(Notice.JOBS, Notice.Severity.INFO, "   ", ""), 5); // the host refuses an empty title
            await("fallback after the host's error", () -> f.popups().contains("   "));
            assertFalse(f.popups().contains("ok"));
        } finally {
            f.n().close();
        }
    }
}
