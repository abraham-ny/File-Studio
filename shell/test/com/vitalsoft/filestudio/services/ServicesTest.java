package com.vitalsoft.filestudio.services;

import com.vitalsoft.filestudio.application.AppContext;
import com.vitalsoft.filestudio.models.Category;
import com.vitalsoft.filestudio.models.TabState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ServicesTest {
    @TempDir Path dir;

    @Test
    void settingsSurviveReopenAndStoreOnlyChanges() throws Exception {
        try (AppContext c = AppContext.open(dir)) {
            assertEquals("system", c.settings().get("appearance.theme"));
            c.settings().set("appearance.theme", "dark");
            c.settings().set("appearance.density", "compact");
            c.settings().set("appearance.density", "comfortable"); // back to default
        }
        try (AppContext c = AppContext.open(dir)) {
            assertEquals("dark", c.settings().get("appearance.theme"));
            assertFalse(c.settings().isOverridden("appearance.density"));
            c.settings().reset("appearance.theme");
        }
        try (AppContext c = AppContext.open(dir)) {
            assertEquals("system", c.settings().get("appearance.theme"));
        }
    }

    @Test
    void newDefaultsReachUntouchedSettingsOnly() throws Exception {
        Path file = dir.resolve("a.db");
        try (Database db = Database.open(file)) {
            SettingsService s = new SettingsService(db, Map.of("x", "1", "y", "1"));
            s.set("x", "mine");
        }
        try (Database db = Database.open(file)) {
            SettingsService s = new SettingsService(db, Map.of("x", "2", "y", "2"));
            assertEquals("mine", s.get("x"));
            assertEquals("2", s.get("y"));
        }
    }

    @Test
    void numbersAreClampedAndBadValuesFallBack() throws Exception {
        try (Database db = Database.open(dir.resolve("a.db"))) {
            SettingsService s = new SettingsService(db, Map.of("n", "13"));
            s.set("n", "999");
            assertEquals(18, s.getInt("n", 11, 18));
            s.set("n", "abc");
            assertEquals(13, s.getInt("n", 11, 18));
        }
    }

    @Test
    void recentFoldersAreOrderedDedupedAndLimited() throws Exception {
        try (AppContext c = AppContext.open(dir)) {
            c.settings().set("general.recentLimit", "3");
            for (String p : List.of("/a", "/b", "/c", "/a", "/d with space", "/é'\";--")) {
                c.recentFolders().add(p);
            }
        }
        try (AppContext c = AppContext.open(dir)) {
            assertEquals(List.of("/é'\";--", "/d with space", "/a"), c.recentFolders().list());
            c.recentFolders().clear();
        }
        try (AppContext c = AppContext.open(dir)) {
            assertTrue(c.recentFolders().list().isEmpty());
        }
    }

    @Test
    void sessionRoundTrips() throws Exception {
        List<TabState> tabs = new ArrayList<>(List.of(new TabState("page", "home", "", false),
                new TabState("module", "bulk-renamer", "/x", true)));
        try (AppContext c = AppContext.open(dir)) {
            c.session().save(tabs);
        }
        try (AppContext c = AppContext.open(dir)) {
            assertEquals(tabs, c.session().load());
        }
    }

    @Test
    void migrationIsRecordedOnceAndNewerDatabasesAreRefused() throws Exception {
        Path file = dir.resolve("a.db");
        Database.open(file).close();
        Database.open(file).close();
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + file); Statement s = c.createStatement()) {
            try (var r = s.executeQuery("SELECT COUNT(*) FROM schema_version")) {
                r.next();
                assertEquals(Database.latestSchema(), r.getInt(1));
            }
            s.execute("INSERT INTO schema_version VALUES (99)");
        }
        SQLException e = assertThrows(SQLException.class, () -> Database.open(file));
        assertTrue(e.getMessage().contains("newer"));
    }

    @Test
    void phaseOneDatabasesAreUpgradedWithoutLosingData() throws Exception {
        Path file = dir.resolve("filestudio.db");
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + file); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE schema_version (version INTEGER NOT NULL)");
            s.execute("CREATE TABLE settings (key TEXT PRIMARY KEY, value TEXT NOT NULL)");
            s.execute("CREATE TABLE recent_dirs (path TEXT PRIMARY KEY, used_at INTEGER NOT NULL)");
            s.execute("CREATE TABLE open_tabs (position INTEGER PRIMARY KEY, kind TEXT NOT NULL, "
                    + "target TEXT NOT NULL, folder TEXT NOT NULL, selected INTEGER NOT NULL)");
            s.execute("INSERT INTO schema_version VALUES (1)");
            s.execute("INSERT INTO settings VALUES ('appearance.theme', 'dark')");
        }
        try (AppContext c = AppContext.open(dir, List.of())) {
            assertEquals("dark", c.settings().get("appearance.theme"));
            assertTrue(c.history().latest(10).isEmpty());
        }
    }

    @Test
    void interruptedJobsAreMarkedFailed() throws Exception {
        try (AppContext c = AppContext.open(dir, List.of())) {
            c.database().write(db -> {
                try (Statement s = db.createStatement()) {
                    return s.executeUpdate("INSERT INTO jobs(id, module_id, started_at, status) VALUES "
                            + "('a', 'm', '" + java.time.Instant.now() + "', 'running')");
                }
            });
        }
        try (AppContext c = AppContext.open(dir, List.of())) {
            c.database().write(db -> 0);
            Thread.sleep(300);
            assertEquals("failed", c.history().latest(1).get(0).status());
        }
    }

    @Test
    void shippedPresetsAreValid() throws Exception {
        Presets p = Presets.load();
        assertEquals(8, p.modules().size());
        assertNull(CategoryRules.validate(p.organizerCategories()));
        assertEquals("false", p.defaultSettings().get("privacy.telemetry"));
    }

    @Test
    void badPresetsAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> Presets.parseModules("{\"schema_version\":2,\"modules\":[]}"));
        assertThrows(IllegalArgumentException.class,
                () -> Presets.parseModules("{\"schema_version\":1,\"modules\":[{\"id\":\"../x\"}]}"));
    }

    @Test
    void categoryRules() {
        assertEquals(List.of("jpg", "png", "gif"), CategoryRules.parseExtensions("jpg, .PNG *.gif jpg"));
        List<Category> ok = List.of(new Category("A", "A", List.of("x")));
        assertEquals(ok, CategoryRules.fromJson(CategoryRules.toJson(ok)));
        for (String folder : List.of("", "..", "a/b", "a\\b", "c:")) {
            assertNotNull(CategoryRules.validate(List.of(new Category("A", folder, List.of()))), folder);
        }
        assertNotNull(CategoryRules.validate(List.of(
                new Category("A", "A", List.of("x")), new Category("B", "B", List.of("x")))));
    }
}
