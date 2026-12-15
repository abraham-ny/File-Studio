package com.vitalsoft.filestudio.application;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * The application version. Development builds report {@link #DEVELOPMENT}. A release build
 * ({@code java Build.java package -Dfilestudio.release=3.0.0}) writes the release number into
 * {@code build-version.txt} inside the jar, so one source tree makes both.
 */
public final class BuildInfo {
    /** Updated with each development phase; must have an entry in presets/changelog.json. */
    public static final String DEVELOPMENT = "3.0.0-phase10";
    public static final String VERSION = load();

    private BuildInfo() { }

    private static String load() {
        try (InputStream in = BuildInfo.class.getResourceAsStream("/build-version.txt")) {
            if (in != null) {
                String v = new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
                if (v.matches("\\d+\\.\\d+\\.\\d+(-[0-9A-Za-z.]+)?")) {
                    return v;
                }
            }
        } catch (IOException ignored) {
            // falls back to the development number
        }
        return DEVELOPMENT;
    }
}
