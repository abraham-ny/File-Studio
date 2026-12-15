package com.vitalsoft.filestudio.themes;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ThemeTest {
    @Test
    void windowsRegistryOutput() {
        assertTrue(SystemThemeDetector.windowsIsDark("  AppsUseLightTheme    REG_DWORD    0x0\r\n"));
        assertFalse(SystemThemeDetector.windowsIsDark("  AppsUseLightTheme    REG_DWORD    0x1\r\n"));
        assertFalse(SystemThemeDetector.windowsIsDark(""));
    }

    @Test
    void linuxPreferences() {
        assertTrue(SystemThemeDetector.linuxIsDark(null, "'prefer-dark'\n", "'Adwaita'"));
        assertFalse(SystemThemeDetector.linuxIsDark(null, "'prefer-light'\n", "'Adwaita-dark'"));
        assertTrue(SystemThemeDetector.linuxIsDark(null, "'default'", "'Adwaita-dark'"));
        assertTrue(SystemThemeDetector.linuxIsDark("Adwaita:dark", "", ""));
        assertFalse(SystemThemeDetector.linuxIsDark(null, "", ""));
    }

    @Test
    void accentCannotInjectStyle() {
        assertEquals("-fs-accent: #2563eb; -fx-font-size: 13px;",
                ThemeManager.inlineStyle("red; -fx-opacity: 0", 13));
        assertTrue(ThemeManager.inlineStyle("#aa00FF", 12).startsWith("-fs-accent: #aa00FF;"));
        assertEquals(ThemeMode.SYSTEM, ThemeMode.parse("nonsense"));
    }
}
