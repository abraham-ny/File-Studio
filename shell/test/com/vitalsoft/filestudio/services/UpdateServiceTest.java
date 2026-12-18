package com.vitalsoft.filestudio.services;

import com.vitalsoft.filestudio.application.AppContext;
import com.vitalsoft.filestudio.runtime.ModuleDescriptor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Drives the real updater program: module check and install, app check and download. */
class UpdateServiceTest {
    @TempDir Path dir;

    private static Path updaterFolder() {
        String p = System.getProperty("filestudio.test.updater");
        assumeTrue(p != null, "the updater was not built for this run");
        return Path.of(p);
    }

    @Test
    void updatesAModuleWithTheBuildForThisSystem() throws Exception {
        System.setProperty("filestudio.updater", updaterFolder().toString());
        try {
            Path data = dir.resolve("data");
            UpdateFixture fx = UpdateFixture.create(dir, "upd-demo", "1.0.0", "1.1.0", "99.0.0");
            try (AppContext c = AppContext.open(data, List.of(fx.modulesDir))) {
                UpdateService u = c.updates();
                assertTrue(u.available());
                assertEquals("abraham-ny/File-Studio", c.settings().get(UpdateService.MODULES_KEY), "built-in source");
                c.settings().set(UpdateService.MODULES_KEY, ""); // the tests never reach the network
                IOException none = assertThrows(IOException.class, u::check);
                assertTrue(none.getMessage().contains("no update source"), none.getMessage());

                c.settings().set(UpdateService.MODULES_KEY, fx.modulesJson.toString());
                UpdateService.Check chk = u.check();
                assertEquals(1, chk.items().size());
                var item = chk.items().get(0);
                assertEquals("update", item.action());
                assertEquals("1.0.0", item.installed());
                assertEquals("1.1.0", item.available(), "the build for this system, not the other system's 9.0.0");
                assertEquals("Fixes things.", item.changelog());

                var results = u.apply(List.of());
                assertEquals("installed", results.get(0).status(), results.toString());
                var scan = ModuleDescriptor.scan(List.of(fx.modulesDir));
                assertTrue(scan.problems().isEmpty(), scan.problems().toString());
                assertEquals("1.1.0", scan.modules().get(0).version(), "the shell now loads the updated module");
                assertEquals("old", Files.readString(fx.modulesDir.resolve("upd-demo").resolve(
                        System.getProperty("os.name").startsWith("Windows") ? "upd-demo.exe" : "upd-demo")), "original files untouched");
                assertTrue(u.check().items().isEmpty(), "nothing left to update");
                assertEquals("update", u.history().get(0).action());
            }
        } finally {
            System.clearProperty("filestudio.updater");
        }
    }

    @Test
    void aDamagedDownloadIsRefusedAndNothingChanges() throws Exception {
        System.setProperty("filestudio.updater", updaterFolder().toString());
        try {
            Path data = dir.resolve("data");
            UpdateFixture fx = UpdateFixture.create(dir, "upd-demo", "1.0.0", "1.1.0", "99.0.0");
            Files.writeString(dir.resolve("release").resolve(UpdateFixture.thisOs()).resolve("module.json"), "{}"); // no longer matches its hash
            try (AppContext c = AppContext.open(data, List.of(fx.modulesDir))) {
                c.settings().set(UpdateService.MODULES_KEY, fx.modulesJson.toString());
                var results = c.updates().apply(List.of());
                assertEquals("failed", results.get(0).status(), results.toString());
                assertEquals("1.0.0", ModuleDescriptor.scan(List.of(fx.modulesDir)).modules().get(0).version());
                assertFalse(Files.exists(fx.modulesDir.resolve("upd-demo").resolve("versions")));
            }
        } finally {
            System.clearProperty("filestudio.updater");
        }
    }

    @Test
    void checksAndDownloadsTheFullApplication() throws Exception {
        System.setProperty("filestudio.updater", updaterFolder().toString());
        try {
            UpdateFixture fx = UpdateFixture.create(dir, "upd-demo", "1.0.0", "1.1.0", "99.0.0");
            try (AppContext c = AppContext.open(dir.resolve("data"), List.of(fx.modulesDir))) {
                UpdateService u = c.updates();
                c.settings().set(UpdateService.APP_KEY, ""); // the built-in source is a real repository, which a test must not reach
                assertThrows(IOException.class, u::appCheck);
                c.settings().set(UpdateService.APP_KEY, fx.appJson.toString());
                var check = u.appCheck();
                assertTrue(check.update());
                assertEquals("99.0.0", check.available());
                assertEquals("Everything is new.", check.changelog());
                var r = u.appDownload();
                assertEquals("staged", r.status());
                assertEquals("full app package", Files.readString(Path.of(r.path())));
            }
        } finally {
            System.clearProperty("filestudio.updater");
        }
    }

    @Test
    void withoutAnUpdaterNothingBreaks() throws Exception {
        System.setProperty("filestudio.updater", dir.resolve("nowhere").toString());
        try (AppContext c = AppContext.open(dir.resolve("data"), List.of(dir.resolve("modules")))) {
            assertFalse(c.updates().available());
            assertThrows(IOException.class, () -> c.updates().check());
            assertTrue(c.updates().history().isEmpty());
        } finally {
            System.clearProperty("filestudio.updater");
        }
    }
}
