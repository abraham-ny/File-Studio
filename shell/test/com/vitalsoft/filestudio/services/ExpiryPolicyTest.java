package com.vitalsoft.filestudio.services;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;

import static org.junit.jupiter.api.Assertions.*;

class ExpiryPolicyTest {
    @TempDir Path dir;

    private static Clock at(String iso) {
        return Clock.fixed(Instant.parse(iso), ZoneOffset.UTC);
    }

    private Database db;

    @org.junit.jupiter.api.AfterEach
    void close() {
        if (db != null) {
            db.close();
        }
    }

    private SettingsService settings() throws Exception {
        db = Database.open(dir.resolve("s.db"));
        return new SettingsService(db, java.util.Map.of());
    }

    @Test
    void dueThreeCalendarMonthsAfterInstallAndThenThreeAfterEachCheck() throws Exception {
        SettingsService s = settings();
        new ExpiryPolicy(s, at("2026-01-31T10:00:00Z")).recordRun("3.0.0");
        assertFalse(new ExpiryPolicy(s, at("2026-04-29T10:00:00Z")).due());
        assertTrue(new ExpiryPolicy(s, at("2026-05-01T10:00:00Z")).due());
        ExpiryPolicy later = new ExpiryPolicy(s, at("2026-05-02T10:00:00Z"));
        later.recordCheck();
        assertFalse(later.due());
        assertFalse(new ExpiryPolicy(s, at("2026-08-01T10:00:00Z")).due());
        assertTrue(new ExpiryPolicy(s, at("2026-08-03T10:00:00Z")).due());
    }

    @Test
    void updatingTheApplicationStartsANewPeriod() throws Exception {
        SettingsService s = settings();
        new ExpiryPolicy(s, at("2026-01-01T00:00:00Z")).recordRun("3.0.0");
        ExpiryPolicy p = new ExpiryPolicy(s, at("2026-06-01T00:00:00Z"));
        assertTrue(p.due());
        p.recordRun("3.0.0");
        assertTrue(p.due(), "same version: still due");
        p.recordRun("3.1.0");
        assertFalse(p.due(), "a new version was installed");
    }

    @Test
    void anUnansweredCheckStaysDueButAnOfflineOneCanWaitADay() throws Exception {
        SettingsService s = settings();
        new ExpiryPolicy(s, at("2026-01-01T00:00:00Z")).recordRun("3.0.0");
        new ExpiryPolicy(s, at("2026-06-01T00:00:00Z")).postpone();
        assertFalse(new ExpiryPolicy(s, at("2026-06-01T12:00:00Z")).due());
        assertTrue(new ExpiryPolicy(s, at("2026-06-02T00:00:01Z")).due());
    }

    @Test
    void damagedSettingsDoNotLockAnyoneOut() throws Exception {
        SettingsService s = settings();
        s.set(ExpiryPolicy.INSTALLED_VERSION, "3.0.0");
        s.set(ExpiryPolicy.INSTALLED_AT, "garbage");
        ExpiryPolicy p = new ExpiryPolicy(s, at("2026-06-01T00:00:00Z"));
        assertFalse(p.due());
        p.recordRun("3.0.0");
        assertNotNull(ZonedDateTime.ofInstant(p.dueAt(), ZoneId.of("UTC")));
    }
}
