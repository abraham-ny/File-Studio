package com.vitalsoft.filestudio.application;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class ModuleSeederTest {
    @TempDir Path dir;

    private static void module(Path root, String id, String version, String binary) throws IOException {
        Path m = Files.createDirectories(root.resolve(id));
        Files.writeString(m.resolve("module.json"), "{\"id\":\"" + id + "\",\"version\":\"" + version + "\"}");
        Path exe = m.resolve(id);
        Files.writeString(exe, binary);
        exe.toFile().setExecutable(true);
    }

    @Test
    void firstRunCopiesEverythingAndKeepsTheExecutableBit() throws IOException {
        Path bundled = dir.resolve("app/modules"), data = dir.resolve("data/modules");
        module(bundled, "alpha", "1.0.0", "A1");
        module(bundled, "beta-two", "2.1.0", "B1");
        Files.createDirectories(bundled.resolve("not-a-module"));
        Files.writeString(Files.createDirectories(bundled.resolve("Bad Name")).resolve("module.json"), "{\"version\":\"1.0.0\"}");
        var r = ModuleSeeder.seed(bundled, data, "3.0.0");
        assertEquals(java.util.List.of("alpha", "beta-two"), r.copied());
        assertTrue(r.problems().isEmpty(), r.problems().toString());
        assertEquals("A1", Files.readString(data.resolve("alpha/alpha")));
        if (!System.getProperty("os.name").startsWith("Windows")) {
            assertTrue(Files.isExecutable(data.resolve("alpha/alpha")));
        }
        assertFalse(Files.exists(data.resolve("not-a-module")));
    }

    @Test
    void anUpdatedModuleAndTheSameVersionAreTreatedDifferently() throws IOException {
        Path bundled = dir.resolve("app/modules"), data = dir.resolve("data/modules");
        module(bundled, "alpha", "1.0.0", "A1");
        ModuleSeeder.seed(bundled, data, "3.0.0");

        // the updater installed 1.2.0 beside the shipped files
        Path v = Files.createDirectories(data.resolve("alpha/versions/1.2.0"));
        Files.writeString(v.resolve("module.json"), "{\"version\":\"1.2.0\"}");
        Files.writeString(data.resolve("alpha/current.json"), "{\"version\":\"1.2.0\"}");

        // same app version, same shipped version: nothing happens, the update survives
        var again = ModuleSeeder.seed(bundled, data, "3.0.0");
        assertEquals(java.util.List.of("alpha"), again.kept());
        assertTrue(Files.exists(data.resolve("alpha/current.json")));

        // a new app version with a rebuilt binary and the same number: refreshed, updater files carried over
        Files.writeString(bundled.resolve("alpha/alpha"), "A1-rebuilt");
        var refreshed = ModuleSeeder.seed(bundled, data, "3.0.1");
        assertEquals(java.util.List.of("alpha"), refreshed.replaced());
        assertEquals("A1-rebuilt", Files.readString(data.resolve("alpha/alpha")));
        assertTrue(Files.exists(data.resolve("alpha/versions/1.2.0/module.json")));
        assertTrue(Files.exists(data.resolve("alpha/current.json")));

        // an app update shipping 1.3.0 replaces the shipped files; the old pointer stays but is not newer, so the shell ignores it
        module(bundled, "alpha", "1.3.0", "A3");
        var upgraded = ModuleSeeder.seed(bundled, data, "3.1.0");
        assertEquals(java.util.List.of("alpha"), upgraded.replaced());
        assertTrue(Files.readString(data.resolve("alpha/module.json")).contains("1.3.0"));

        // a copy that is newer than the shipped one (shipped goes back to 1.0.0) is never downgraded
        module(bundled, "alpha", "1.0.0", "A1");
        var kept = ModuleSeeder.seed(bundled, data, "3.2.0");
        assertEquals(java.util.List.of("alpha"), kept.kept());
        assertEquals("A3", Files.readString(data.resolve("alpha/alpha")));
    }

    @Test
    void aBrokenModuleDoesNotStopTheOthersAndInterruptedSwapsAreRecovered() throws IOException {
        Path bundled = dir.resolve("app/modules"), data = dir.resolve("data/modules");
        module(bundled, "good", "1.0.0", "G");
        Files.createDirectories(bundled.resolve("broken"));
        Files.writeString(bundled.resolve("broken/module.json"), "{\"id\":\"broken\",\"version\":\"one\"}");
        var r = ModuleSeeder.seed(bundled, data, "3.0.0");
        assertEquals(java.util.List.of("good"), r.copied());
        assertEquals(1, r.problems().size());
        assertTrue(r.problems().get(0).startsWith("broken:"));

        // a crash after "x" was renamed to ".old-x" and before the new one was moved in
        Files.move(data.resolve("good"), data.resolve(".old-good"));
        Files.createDirectories(data.resolve(".tmp-other"));
        var again = ModuleSeeder.seed(dir.resolve("nothing-bundled"), data, "3.0.0");
        assertTrue(again.problems().isEmpty());
        assertTrue(Files.exists(data.resolve("good/module.json")), "restored");
        assertFalse(Files.exists(data.resolve(".tmp-other")));
    }

    @Test
    void buildInfoDefaultsToTheDevelopmentVersion() {
        assertEquals(BuildInfo.DEVELOPMENT, BuildInfo.VERSION);
    }
}
