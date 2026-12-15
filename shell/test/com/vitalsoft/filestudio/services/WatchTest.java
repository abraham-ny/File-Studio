package com.vitalsoft.filestudio.services;

import com.vitalsoft.filestudio.application.AppContext;
import com.vitalsoft.filestudio.notifications.Notice;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

class WatchTest {
    @TempDir Path dir;

    private static List<Path> roots() {
        return List.of(Path.of(System.getProperty("filestudio.test.modules")));
    }

    private static void await(String what, Callable<Boolean> condition) throws Exception {
        long end = System.currentTimeMillis() + 20_000;
        while (!condition.call()) {
            assertTrue(System.currentTimeMillis() < end, "timed out waiting for " + what);
            Thread.sleep(100);
        }
    }

    @Test
    void foldersAndRulesAreValidatedAndSurviveReopen() throws Exception {
        Path watched = Files.createDirectories(dir.resolve("w"));
        try (AppContext c = AppContext.open(dir.resolve("data"), List.of())) {
            WatchStore s = c.watch();
            WatchStore.Entry e = s.addEntry(watched.toString(), true);
            assertThrows(IllegalArgumentException.class, () -> s.addEntry(watched.toString(), false), "duplicate folder");
            assertThrows(IllegalArgumentException.class, () -> s.addEntry(dir.resolve("missing").toString(), false));
            assertThrows(IllegalArgumentException.class, () -> s.addEntry("relative", false));
            s.updateEntry(e.id(), false, false);
            assertTrue(s.enabledEntries().isEmpty());

            s.addRule("*.tmp", "temp");
            s.addRule("node_modules", "");
            assertThrows(IllegalArgumentException.class, () -> s.addRule("*.TMP", ""), "same pattern, other case");
            for (String bad : new String[] {"", "   ", "*", "*/*", "/", "[abc", "a\nb"}) {
                assertThrows(IllegalArgumentException.class, () -> s.addRule(bad, ""), "pattern " + bad);
            }
            long second = s.rules().get(1).id();
            s.setRuleEnabled(second, false);
            assertEquals(List.of("*.tmp"), s.activePatterns());
        }
        try (AppContext c = AppContext.open(dir.resolve("data"), List.of())) {
            assertEquals(1, c.watch().entries().size());
            assertFalse(c.watch().entries().get(0).recursive());
            assertEquals(2, c.watch().rules().size());
            assertEquals(List.of("*.tmp"), c.watch().activePatterns());
            c.watch().removeRule(c.watch().rules().get(0).id());
            c.watch().removeEntry(c.watch().entries().get(0).id());
        }
        try (AppContext c = AppContext.open(dir.resolve("data"), List.of())) {
            assertTrue(c.watch().entries().isEmpty());
            assertEquals(1, c.watch().rules().size());
        }
    }

    @Test
    void eventLogFiltersCountsAndPrunes() throws Exception {
        try (AppContext c = AppContext.open(dir.resolve("data"), List.of())) {
            long now = System.currentTimeMillis();
            c.watch().addEvents(List.of(
                    new WatchStore.Event(0, now, "e", "/a/.env", "created", 10, "sensitive"),
                    new WatchStore.Event(0, now, "e", "/a/big.iso", "created", 9_000_000_000L, "large"),
                    new WatchStore.Event(0, now, "e", "/a/x.txt", "modified", 1, ""),
                    new WatchStore.Event(0, now - 40L * 86_400_000L, "e", "/a/old", "created", 1, "")));
            Thread.sleep(300);
            assertEquals(4, c.watch().events(100, null).size());
            assertEquals("/a/.env", c.watch().events(100, "sensitive").get(0).path());
            assertEquals(1, c.watch().events(100, "large").size());
            assertEquals(3, c.watch().countSince(now - 1000, null));
            assertEquals(1, c.watch().countSince(now - 1000, "large"));
            c.watch().prune(30);
            Thread.sleep(300);
            assertEquals(3, c.watch().events(100, null).size());
            c.watch().clearEvents();
            Thread.sleep(300);
            assertTrue(c.watch().events(100, null).isEmpty());
        }
    }

    @Test
    void ignoreMatcherFollowsTheWorkerRules() {
        IgnoreMatcher m = new IgnoreMatcher(List.of("*.TMP", "node_modules", "/data/cache", "/data/*/logs", "t?st[0-9]"));
        assertTrue(m.ignored("/home/u/a.tmp"));
        assertTrue(m.ignored("/home/u/proj/node_modules"));
        assertTrue(m.ignored("/data/cache"));
        assertTrue(m.ignored("/data/cache/deep/file.bin"), "everything below an ignored folder");
        assertTrue(m.ignored("/data/x/logs"));
        assertFalse(m.ignored("/data/x/y/logs"), "* does not cross a slash");
        assertTrue(m.ignored("/q/test5"));
        assertFalse(m.ignored("/q/testx"));
        assertFalse(m.ignored("/home/u/a.txt"));
        assertFalse(m.ignored("/data/cachefile"), "a folder prefix is not a name prefix");
        assertFalse(new IgnoreMatcher(List.of()).ignored("/anything"));
    }

    @Test
    void importantEventsBecomeNotificationsAndTheRestOnlyLog() {
        var env = new WatchStore.Event(0, 0, "e", "/home/u/.env", "created", 5, "sensitive");
        Notice n = WatchManager.noticeFor(env, true, true, true, false);
        assertEquals(Notice.Severity.CRITICAL, n.severity());
        assertEquals("Sensitive file created", n.title());
        assertNull(WatchManager.noticeFor(env, true, false, true, false), "sensitive alerts can be turned off");
        var big = new WatchStore.Event(0, 0, "e", "/x/big.iso", "modified", 2_500_000_000L, "large");
        assertTrue(WatchManager.noticeFor(big, true, true, true, false).body().contains("2.5 GB"));
        var plain = new WatchStore.Event(0, 0, "e", "/x/a.txt", "created", 5, "");
        assertNull(WatchManager.noticeFor(plain, true, true, true, false));
        assertNotNull(WatchManager.noticeFor(plain, true, true, true, true));
        var bulk = new WatchStore.Event(0, 0, "e", "/x", "bulk", 120, "bulk");
        assertTrue(WatchManager.noticeFor(bulk, true, true, true, false).body().startsWith("120 changes"));
        assertEquals("Watched folder unavailable", WatchManager.noticeFor(
                new WatchStore.Event(0, 0, "e", "/x", "folder_missing", 0, "sensitive"), false, false, false, false).title());
        assertEquals("1.5 KB", Sizes.human(1500));
        assertEquals("999 B", Sizes.human(999));
        assertEquals("12.3 MB", Sizes.human(12_300_000));
        assertEquals(List.of("a", "b*"), WatchManager.patterns(" a , ,b* "));
    }

    @Test
    void popupRulesFollowSettingsAndDoNotDisturb() throws Exception {
        try (AppContext c = AppContext.open(dir.resolve("data"), List.of())) {
            var center = c.notifications();
            var info = Notice.of(Notice.JOBS, Notice.Severity.INFO, "x", "");
            var critical = Notice.of(Notice.WATCH, Notice.Severity.CRITICAL, "x", "");
            assertTrue(center.shouldPopup(info));
            c.settings().set("notifications.jobs", false);
            assertFalse(center.shouldPopup(info));
            assertTrue(center.shouldPopup(critical));
            c.settings().set("notifications.dnd", true);
            assertTrue(center.shouldPopup(critical), "critical alerts break through by default");
            c.settings().set("notifications.criticalBreaksDnd", false);
            assertFalse(center.shouldPopup(critical));
            c.settings().set("notifications.dnd", false);
            c.settings().set("notifications.enabled", false);
            assertFalse(center.shouldPopup(critical));

            // Whatever the popup rules, the history keeps everything.
            center.post(info);
            center.post(critical);
            Thread.sleep(300);
            assertEquals(2, center.history(10).size());
            assertFalse(center.history(10).get(0).shown());
            center.clearHistory();
            Thread.sleep(300);
            assertTrue(center.history(10).isEmpty());
        }
    }

    @Test
    void workerWatchesFoldersHonoursIgnoreListAndRaisesAlerts() throws Exception {
        Path watched = Files.createDirectories(dir.resolve("watched"));
        try (AppContext c = AppContext.open(dir.resolve("data"), roots())) {
            assertNotNull(c.registry().descriptor("directory-watcher"), c.registry().problems().toString());
            assertTrue(c.registry().modules().stream().noneMatch(m -> m.id().equals("directory-watcher")),
                    "the background worker is not listed as a tool");
            var shown = new CopyOnWriteArrayList<Notice>();
            c.notifications().setPresenter((notice, seconds) -> shown.add(notice));
            c.settings().set("watch.intervalSeconds", "1");
            c.watch().addRule("skip.*", "test");
            c.watch().addEntry(watched.toString(), true);
            c.watcher().start();
            await("watcher to run", () -> c.watcher().status() == WatchManager.Status.RUNNING);
            Thread.sleep(2500); // the first look at the folder is the baseline

            Files.writeString(watched.resolve(".env"), "SECRET=1");
            Files.writeString(watched.resolve("skip.env"), "ignored");
            Files.writeString(watched.resolve("note.txt"), "plain");
            await("sensitive event", () -> c.watch().events(50, "sensitive").stream().anyMatch(e -> e.path().endsWith(".env")));
            await("a popup", () -> shown.stream().anyMatch(n -> n.title().equals("Sensitive file created")));
            Thread.sleep(2500);
            var all = c.watch().events(50, null);
            assertTrue(all.stream().anyMatch(e -> e.path().endsWith("note.txt") && e.event().equals("created")), "plain changes are logged");
            assertTrue(all.stream().noneMatch(e -> e.path().endsWith("skip.env")), "the Ignore List is applied");
            assertTrue(shown.stream().noneMatch(n -> n.body().contains("note.txt")), "plain changes do not alert");

            // Pausing the folder stops the worker; nothing more is logged.
            c.watch().updateEntry(c.watch().entries().get(0).id(), true, false);
            await("idle", () -> c.watcher().status() == WatchManager.Status.IDLE);
            int before = c.watch().events(500, null).size();
            Files.writeString(watched.resolve("later.txt"), "x");
            Thread.sleep(2500);
            assertEquals(before, c.watch().events(500, null).size());
        }
    }
}
