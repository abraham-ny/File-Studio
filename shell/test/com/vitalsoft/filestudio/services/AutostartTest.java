package com.vitalsoft.filestudio.services;

import com.vitalsoft.filestudio.services.Autostart.Os;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class AutostartTest {
    @TempDir Path home;

    @Test
    void linuxEntryIsAnXdgAutostartFile() {
        var e = Autostart.entry(Os.LINUX, "/opt/FileStudio/bin/FileStudio", home, null);
        assertEquals(home.resolve(".config/autostart/filestudio.desktop"), e.file());
        assertTrue(e.content().contains("Exec=\"/opt/FileStudio/bin/FileStudio\" --background\n"));
        assertTrue(e.content().startsWith("[Desktop Entry]"));
    }

    @Test
    void desktopQuotingEscapesSpecialCharacters() {
        String c = Autostart.desktopEntry("/opt/My $App/`x`\"y\"/FS");
        assertTrue(c.contains("Exec=\"/opt/My \\\\$App/\\\\`x\\\\`\\\\\"y\\\\\"/FS\" --background"), c);
    }

    @Test
    void macEntryIsALaunchAgentWithEscapedPath() {
        var e = Autostart.entry(Os.MACOS, "/Applications/File & Studio.app/Contents/MacOS/FileStudio", home, null);
        assertEquals(home.resolve("Library/LaunchAgents/com.vitalsoft.filestudio.plist"), e.file());
        assertTrue(e.content().contains("<string>/Applications/File &amp; Studio.app/Contents/MacOS/FileStudio</string>"));
        assertTrue(e.content().contains("<key>RunAtLoad</key>"));
        assertTrue(e.content().contains("<string>--background</string>"));
    }

    @Test
    void windowsEntryIsACmdFileInTheStartupFolder() {
        var e = Autostart.entry(Os.WINDOWS, "C:\\Program Files\\FileStudio\\FileStudio.exe", home, home.resolve("Roaming").toString());
        assertTrue(e.file().endsWith(Path.of("Startup", "FileStudio.cmd")), e.file().toString());
        assertTrue(e.file().startsWith(home.resolve("Roaming")));
        assertEquals("@echo off\r\nstart \"\" \"C:\\Program Files\\FileStudio\\FileStudio.exe\" --background\r\n", e.content());
    }

    @Test
    void unsafePathsAreRefused() {
        assertThrows(IllegalArgumentException.class, () -> Autostart.entry(Os.LINUX, null, home, null));
        assertThrows(IllegalArgumentException.class, () -> Autostart.entry(Os.LINUX, "relative/FileStudio", home, null));
        assertThrows(IllegalArgumentException.class, () -> Autostart.entry(Os.LINUX, "/opt/a\nExec=evil", home, null));
        assertThrows(IllegalArgumentException.class, () -> Autostart.entry(Os.WINDOWS, "C:\\a&calc\\x.exe", home, null));
        assertThrows(IllegalArgumentException.class, () -> Autostart.entry(Os.WINDOWS, "C:\\%TEMP%\\x.exe", home, null));
    }

    @Test
    void enableWritesAndDisableRemovesWithoutLeavingTemporaryFiles() throws Exception {
        var e = Autostart.entry(Os.LINUX, "/opt/fs/FileStudio", home, null);
        assertFalse(Autostart.isEnabled(e));
        Autostart.enable(e);
        Autostart.enable(e); // twice is fine
        assertTrue(Autostart.isEnabled(e));
        assertEquals(e.content(), Files.readString(e.file()));
        try (var list = Files.list(e.file().getParent())) {
            assertEquals(1, list.count());
        }
        Autostart.disable(e);
        assertFalse(Autostart.isEnabled(e));
        Autostart.disable(e); // nothing to remove is fine
    }

    @Test
    void withoutAnInstalledLauncherNothingIsWritten() {
        String before = System.getProperty("filestudio.launcher");
        System.clearProperty("filestudio.launcher");
        try {
            if (System.getProperty("jpackage.app-path") == null) {
                assertNull(Autostart.launcher());
                assertNotNull(com.vitalsoft.filestudio.application.BackgroundMode.applyStartAtLogin(true, home, null));
                assertNull(com.vitalsoft.filestudio.application.BackgroundMode.applyStartAtLogin(false, home, null));
            }
        } finally {
            if (before != null) {
                System.setProperty("filestudio.launcher", before);
            }
        }
    }

    @Test
    void launcherPropertyIsUsedWhenSet() {
        System.setProperty("filestudio.launcher", "/x/FileStudio");
        try {
            assertEquals("/x/FileStudio", Autostart.launcher());
        } finally {
            System.clearProperty("filestudio.launcher");
        }
    }
}
