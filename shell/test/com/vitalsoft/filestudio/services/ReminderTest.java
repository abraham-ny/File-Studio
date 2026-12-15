package com.vitalsoft.filestudio.services;

import com.vitalsoft.filestudio.application.AppContext;
import com.vitalsoft.filestudio.services.ReminderPolicy.Config;
import com.vitalsoft.filestudio.services.ReminderPolicy.Facts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class ReminderTest {
    @TempDir Path dir;

    private static final long DAY = TimeUnit.DAYS.toMillis(1);
    private static final long GB = 1024L * 1024 * 1024;
    private static final long FIRST = 1_000 * DAY;

    private static Facts facts(long now, long lastCleanup, long lastDup, boolean watch, long free, boolean online) {
        return new Facts(now, FIRST, lastCleanup, lastDup, watch, free, 500 * GB, true, true, true, online);
    }

    private static Config config(Map<String, Long> shown) {
        return new Config(true, 2, true, 0, shown);
    }

    @Test
    void nothingIsShownToANewUser() {
        assertTrue(ReminderPolicy.next(facts(FIRST + 2 * DAY, 0, 0, false, 200 * GB, true), config(Map.of())).isEmpty());
    }

    @Test
    void cleanupReminderComesFirstAndNeedsAConnectionByDefault() {
        var f = facts(FIRST + 6 * DAY, 0, 0, false, 200 * GB, true);
        assertEquals("cleanup", ReminderPolicy.next(f, config(Map.of())).orElseThrow().id());
        assertTrue(ReminderPolicy.next(facts(FIRST + 6 * DAY, 0, 0, false, 200 * GB, false), config(Map.of())).isEmpty(),
                "offline: no nudge");
        assertTrue(ReminderPolicy.next(facts(FIRST + 6 * DAY, 0, 0, false, 200 * GB, false),
                new Config(true, 2, false, 0, Map.of())).isPresent(), "unless the person allows it");
    }

    @Test
    void remindersAreSpacedAndLimitedPerWeek() {
        long now = FIRST + 40 * DAY;
        var f = facts(now, 0, 0, false, 200 * GB, true);
        // Two per week means at least 3.5 days apart.
        assertTrue(ReminderPolicy.next(f, config(Map.of("cleanup", now - 2 * DAY))).isEmpty());
        assertEquals("duplicates", ReminderPolicy.next(f, config(Map.of("cleanup", now - 4 * DAY))).orElseThrow().id(),
                "the next different reminder after the gap");
        assertTrue(ReminderPolicy.next(f, new Config(true, 1, true, 0, Map.of("cleanup", now - 5 * DAY))).isEmpty(),
                "once a week means a week");
        assertTrue(ReminderPolicy.next(f, config(Map.of("a", now - 6 * DAY, "b", now - 4 * DAY))).isEmpty(), "two this week already");
    }

    @Test
    void theSameReminderIsNotRepeatedForTwoWeeks() {
        long now = FIRST + 60 * DAY;
        var f = facts(now, now - 20 * DAY, now - 1 * DAY, true, 200 * GB, true);
        assertEquals("cleanup", ReminderPolicy.next(f, config(Map.of())).orElseThrow().id());
        assertTrue(ReminderPolicy.next(f, config(Map.of("cleanup", now - 10 * DAY))).isEmpty());
        assertTrue(ReminderPolicy.next(f, config(Map.of("cleanup", now - 15 * DAY))).isPresent());
    }

    @Test
    void recentWorkSilencesTheRelevantReminder() {
        long now = FIRST + 60 * DAY;
        assertTrue(ReminderPolicy.next(facts(now, now - 3 * DAY, now - 3 * DAY, true, 200 * GB, true), config(Map.of())).isEmpty());
        assertEquals("duplicates", ReminderPolicy.next(facts(now, now - 3 * DAY, 0, true, 200 * GB, true), config(Map.of())).orElseThrow().id());
        assertEquals("watch", ReminderPolicy.next(facts(now, now - 3 * DAY, now - 3 * DAY, false, 200 * GB, true), config(Map.of())).orElseThrow().id());
    }

    @Test
    void lowDiskIsTheOneReminderThatWorksOffline() {
        long now = FIRST + 1 * DAY;
        var low = facts(now, 0, 0, false, 3 * GB, false);
        assertEquals("low-disk", ReminderPolicy.next(low, config(Map.of())).orElseThrow().id());
        assertTrue(ReminderPolicy.next(low, config(Map.of("low-disk", now - 3 * DAY))).isEmpty(), "once a week at most");
        assertEquals("low-disk", ReminderPolicy.next(facts(now, 0, 0, false, 40 * GB, true), config(Map.of())).orElseThrow().id(),
                "under 10% of 500 GB is low");
    }

    @Test
    void turnedOffSnoozedOrUnavailableMeansSilence() {
        long now = FIRST + 60 * DAY;
        var f = facts(now, 0, 0, false, 1 * GB, true);
        assertTrue(ReminderPolicy.next(f, new Config(false, 2, true, 0, Map.of())).isEmpty());
        assertTrue(ReminderPolicy.next(f, new Config(true, 2, true, now + DAY, Map.of())).isEmpty());
        var none = new Facts(now, FIRST, 0, 0, false, 1 * GB, 500 * GB, false, false, false, true);
        assertTrue(ReminderPolicy.next(none, config(Map.of())).isEmpty(), "no modules, nothing to point at");
        assertTrue(ReminderPolicy.next(new Facts(now, 0, 0, 0, false, 1 * GB, 500 * GB, true, true, true, true), config(Map.of())).isEmpty(),
                "first use unknown");
    }

    @Test
    void storedStateRoundTripsAndToleratesDamage() {
        assertEquals(Map.of("a", 5L, "b", 7L), ReminderPolicy.parse("a@5,b@7"));
        assertEquals(Map.of("a", 5L), ReminderPolicy.parse("a@5,junk,b@x,@3,,"));
        assertEquals("a@5", ReminderPolicy.format(Map.of("a", 5L)));
    }

    @Test
    void serviceShowsOneNoticeRecordsItAndRespectsStopAction() throws Exception {
        try (AppContext c = AppContext.open(dir.resolve("data"), List.of(Path.of(System.getProperty("filestudio.test.modules"))))) {
            long[] now = {FIRST + 40 * DAY};
            File lowDisk = new File(dir.toFile(), "x") {
                @Override public long getUsableSpace() { return 200 * GB; }
                @Override public long getTotalSpace() { return 500 * GB; }
            };
            c.reminders().setTestHooks(() -> now[0], () -> true, lowDisk);
            c.settings().set("app.firstRun", Long.toString(FIRST));
            var first = c.reminders().evaluate();
            assertTrue(first.isPresent());
            Thread.sleep(300);
            assertEquals("reminders", c.notifications().history(5).get(0).category());
            assertTrue(c.settings().get("reminders.shown").contains(first.get().id() + "@"));
            assertTrue(c.reminders().evaluate().isEmpty(), "never two in a row");
            now[0] += 4 * DAY;
            assertTrue(c.reminders().evaluate().isPresent(), "a different one after the gap");
            c.settings().set("reminders.enabled", false);
            now[0] += 30 * DAY;
            assertTrue(c.reminders().evaluate().isEmpty());
        }
    }
}
