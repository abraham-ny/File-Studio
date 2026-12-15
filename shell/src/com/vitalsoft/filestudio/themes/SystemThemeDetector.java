package com.vitalsoft.filestudio.themes;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/** Asks the operating system whether it prefers dark mode. Call off the UI thread. */
public final class SystemThemeDetector {
    private SystemThemeDetector() { }

    public static boolean isDark() {
        String os = System.getProperty("os.name").toLowerCase(Locale.ROOT);
        if (os.startsWith("windows")) {
            return windowsIsDark(run(List.of("reg", "query",
                    "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize",
                    "/v", "AppsUseLightTheme")));
        }
        if (os.startsWith("mac")) {
            return run(List.of("defaults", "read", "-g", "AppleInterfaceStyle")).contains("Dark");
        }
        return linuxIsDark(System.getenv("GTK_THEME"),
                run(List.of("gsettings", "get", "org.gnome.desktop.interface", "color-scheme")),
                run(List.of("gsettings", "get", "org.gnome.desktop.interface", "gtk-theme")));
    }

    static boolean windowsIsDark(String regOutput) {
        return regOutput.matches("(?s).*AppsUseLightTheme\\s+REG_DWORD\\s+0x0\\b.*");
    }

    static boolean linuxIsDark(String gtkThemeEnv, String colorScheme, String gtkTheme) {
        if (gtkThemeEnv != null && !gtkThemeEnv.isBlank()) {
            return gtkThemeEnv.toLowerCase(Locale.ROOT).contains("dark");
        }
        if (colorScheme.contains("prefer-dark")) {
            return true;
        }
        if (colorScheme.contains("prefer-light")) {
            return false;
        }
        return gtkTheme.toLowerCase(Locale.ROOT).contains("dark");
    }

    /** Returns the output, or "" if the command is missing, fails or stalls. */
    private static String run(List<String> command) {
        try {
            Process p = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            if (!p.waitFor(2, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return "";
            }
            return p.exitValue() == 0 ? new String(p.getInputStream().readAllBytes()) : "";
        } catch (java.io.IOException e) {
            return "";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        }
    }
}
