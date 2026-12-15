package com.vitalsoft.filestudio.services;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.vitalsoft.filestudio.application.AppContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class CleanupTest {
    @TempDir Path dir;

    private static final long DAY = TimeUnit.DAYS.toMillis(1);

    @Test
    void scheduleArithmetic() {
        CleanupSchedule monthly = new CleanupSchedule("monthly", 5);
        assertEquals(30, monthly.intervalDays());
        assertEquals(7, new CleanupSchedule("weekly", 5).intervalDays());
        assertEquals(5, new CleanupSchedule("custom", 5).intervalDays());
        assertFalse(new CleanupSchedule("off", 5).enabled());
        assertFalse(new CleanupSchedule("nonsense", 5).enabled());
        long first = 1_000 * DAY;
        assertFalse(monthly.isDue(first + 29 * DAY, 0, first), "not yet");
        assertTrue(monthly.isDue(first + 30 * DAY, 0, first));
        assertFalse(monthly.isDue(first + 40 * DAY, first + 20 * DAY, first), "counted from the last cleanup");
        assertTrue(monthly.isDue(first + 51 * DAY, first + 20 * DAY, first));
        assertFalse(monthly.isDue(first + 90 * DAY, 0, 0), "first use unknown");
        assertFalse(new CleanupSchedule("off", 5).isDue(first + 900 * DAY, 0, first));
        assertTrue(monthly.mayAskAgain(10 * DAY, 0));
        assertFalse(monthly.mayAskAgain(10 * DAY, 9 * DAY));
        assertTrue(monthly.mayAskAgain(10 * DAY, 7 * DAY));
    }

    @Test
    void dueFollowsSettingsAndPromptSpacing() throws Exception {
        try (AppContext c = AppContext.open(dir.resolve("data"), List.of())) {
            CleanupManager m = c.cleanup();
            long[] now = {1_000 * DAY};
            m.setClock(() -> now[0]);
            m.start();
            assertEquals(1_000 * DAY, c.settings().getLong("app.firstRun"), "first use is recorded");
            assertFalse(m.dueNow());
            now[0] += 31 * DAY;
            assertTrue(m.dueNow(), "monthly by default");
            c.settings().set("cleanup.lastPrompt", Long.toString(now[0] - DAY));
            assertFalse(m.dueNow(), "asked yesterday");
            c.settings().set("cleanup.lastPrompt", Long.toString(now[0] - 4 * DAY));
            assertTrue(m.dueNow());
            c.settings().set("cleanup.schedule", "off");
            assertFalse(m.dueNow());
        }
    }

    @Test
    void askingAndReportingNotifications() throws Exception {
        try (AppContext c = AppContext.open(dir.resolve("data"), List.of())) {
            CleanupManager m = c.cleanup();
            m.setClock(() -> 5_000 * DAY);
            m.found(JsonParser.parseString("{\"bytes_found\": 1000, \"notice\": \"tiny\"}").getAsJsonObject());
            Thread.sleep(300);
            assertTrue(c.notifications().history(10).isEmpty(), "a few KB is not worth a notification");
            assertEquals(5_000 * DAY, c.settings().getLong("cleanup.lastRun"));

            m.found(JsonParser.parseString("{\"bytes_found\": 900000000, \"notice\": \"858.3 MB in 100 files can be cleaned up.\"}").getAsJsonObject());
            Thread.sleep(300);
            var history = c.notifications().history(10);
            assertEquals(1, history.size());
            assertEquals("Time to free up space", history.get(0).title());
            assertTrue(history.get(0).body().contains("858.3 MB") && history.get(0).body().contains("Nothing has been deleted"));
            assertEquals(5_000 * DAY, c.settings().getLong("cleanup.lastPrompt"));

            m.finished(JsonParser.parseString("{\"files_removed\": 3, \"could_not_remove\": 1, \"notice\": \"Freed 1.0 MB by removing 3 files; 1 were in use.\"}").getAsJsonObject());
            Thread.sleep(300);
            assertEquals("Scheduled cleanup finished", c.notifications().history(10).get(0).title());
            assertEquals("WARNING", c.notifications().history(10).get(0).severity());
            assertEquals("0", c.settings().get("cleanup.lastPrompt"));
        }
    }

    @Test
    void manualRunsRestartTheSchedule() throws Exception {
        try (AppContext c = AppContext.open(dir.resolve("data"), List.of())) {
            c.cleanup().setClock(() -> 77 * DAY);
            c.cleanup().noteManualRun("duplicate-finder", JsonParser.parseString("{\"files_removed\":1}").getAsJsonObject());
            assertEquals(0, c.settings().getLong("cleanup.lastRun"), "only the cleanup module counts");
            c.cleanup().noteManualRun("cleanup", JsonParser.parseString("{\"files_found\":1}").getAsJsonObject());
            assertEquals(0, c.settings().getLong("cleanup.lastRun"), "a scan does not count");
            c.cleanup().noteManualRun("cleanup", JsonParser.parseString("{\"files_removed\":1,\"notice\":\"Freed\"}").getAsJsonObject());
            assertEquals(77 * DAY, c.settings().getLong("cleanup.lastRun"));
            assertEquals("Freed", c.settings().get("cleanup.lastNotice"));
        }
    }

    @Test
    void scheduledJobsCarryTheRightFlags() throws Exception {
        try (AppContext c = AppContext.open(dir.resolve("data"), List.of())) {
            c.settings().set("cleanup.categories", "temp, thumbnails ,");
            c.settings().set("cleanup.minAgeDays", "14");
            JsonObject scan = c.cleanup().parameters("scan", false);
            JsonObject o = scan.getAsJsonObject("options");
            assertEquals("scan", o.get("action").getAsString());
            assertFalse(o.get("confirm").getAsBoolean(), "a scan never carries a confirmation");
            assertEquals(2, o.getAsJsonArray("categories").size());
            assertEquals(14, o.get("min_age_days").getAsInt());
            JsonObject clean = c.cleanup().parameters("clean", true).getAsJsonObject("options");
            assertTrue(clean.get("confirm").getAsBoolean());
            assertTrue(clean.get("unattended").getAsBoolean());
        }
    }
}
