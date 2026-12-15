package com.vitalsoft.filestudio.application;

import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;

/** Where FileStudio keeps its data on each platform. */
public final class AppPaths {
    private AppPaths() { }

    public static Path dataDir() {
        return dataDir(System.getenv(), System.getProperty("os.name"), System.getProperty("user.home"));
    }

    public static Path dataDir(Map<String, String> env, String osName, String home) {
        String override = env.get("FILESTUDIO_HOME");
        if (override != null && !override.isBlank()) {
            return Path.of(override);
        }
        String os = osName.toLowerCase(Locale.ROOT);
        if (os.startsWith("windows")) {
            String appData = env.get("APPDATA");
            return appData != null ? Path.of(appData, "FileStudio") : Path.of(home, "AppData", "Roaming", "FileStudio");
        }
        if (os.startsWith("mac")) {
            return Path.of(home, "Library", "Application Support", "FileStudio");
        }
        String xdg = env.get("XDG_DATA_HOME");
        // The XDG specification says relative values must be ignored.
        if (xdg != null && Path.of(xdg).isAbsolute()) {
            return Path.of(xdg, "filestudio");
        }
        return Path.of(home, ".local", "share", "filestudio");
    }
}
