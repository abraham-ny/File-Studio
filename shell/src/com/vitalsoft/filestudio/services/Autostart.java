package com.vitalsoft.filestudio.services;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;

/**
 * Starts FileStudio at login by placing one small file where the operating system looks for them. Nothing is
 * run through a shell and nothing is built from user input: the only variable part is the path of our own
 * launcher, which is checked before it is written. Removing the file undoes it.
 *
 * <ul>
 *   <li>Linux: an XDG autostart entry in ~/.config/autostart</li>
 *   <li>macOS: a launch agent in ~/Library/LaunchAgents</li>
 *   <li>Windows: a small .cmd file in the per-user Startup folder</li>
 * </ul>
 */
public final class Autostart {
    public enum Os { LINUX, MACOS, WINDOWS }

    /** The file to write and what goes in it. */
    public record Entry(Path file, String content) { }

    public static final String FLAG = "--background";

    private Autostart() { }

    public static Os currentOs() {
        String name = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        return name.contains("win") ? Os.WINDOWS : name.contains("mac") || name.contains("darwin") ? Os.MACOS : Os.LINUX;
    }

    /**
     * The installed program to start, or null when running from the build folder (no stable path to register).
     * jpackage sets jpackage.app-path for the launcher it creates; -Dfilestudio.launcher overrides it.
     */
    public static String launcher() {
        String explicit = System.getProperty("filestudio.launcher");
        String path = explicit != null && !explicit.isBlank() ? explicit : System.getProperty("jpackage.app-path");
        return path == null || path.isBlank() ? null : path;
    }

    /** Throws when the launcher path holds characters that could change what the file means. */
    static void check(String launcher, Os os) {
        if (launcher == null || launcher.isBlank()) {
            throw new IllegalArgumentException("There is no installed program to start.");
        }
        for (char c : launcher.toCharArray()) {
            if (c < 0x20 || c == 0x7f) {
                throw new IllegalArgumentException("The program path contains a control character.");
            }
        }
        boolean absolute = os == Os.WINDOWS ? launcher.matches("^([A-Za-z]:[\\\\/]|\\\\\\\\).*") : launcher.startsWith("/");
        if (!absolute) {
            throw new IllegalArgumentException("The program path must be absolute.");
        }
        if (os == Os.WINDOWS && launcher.matches(".*[\"%^&|<>!].*")) {
            throw new IllegalArgumentException("The program path contains a character that a Windows startup file cannot hold safely.");
        }
    }

    /** What to write for this system. */
    public static Entry entry(Os os, String launcher, Path home, String appData) {
        check(launcher, os);
        return switch (os) {
            case LINUX -> new Entry(home.resolve(".config").resolve("autostart").resolve("filestudio.desktop"), desktopEntry(launcher));
            case MACOS -> new Entry(home.resolve("Library").resolve("LaunchAgents").resolve("com.vitalsoft.filestudio.plist"), plist(launcher));
            case WINDOWS -> {
                Path base = appData == null || appData.isBlank() ? home.resolve("AppData").resolve("Roaming") : Path.of(appData);
                yield new Entry(base.resolve("Microsoft").resolve("Windows").resolve("Start Menu").resolve("Programs")
                        .resolve("Startup").resolve("FileStudio.cmd"), cmdFile(launcher));
            }
        };
    }

    /** Exec values are quoted, then backslashes doubled for the file layer (Desktop Entry specification). */
    static String desktopEntry(String launcher) {
        String quoted = launcher.replace("\\", "\\\\").replace("\"", "\\\"").replace("`", "\\`").replace("$", "\\$").replace("%", "%%");
        String exec = "\"" + quoted.replace("\\", "\\\\") + "\" " + FLAG;
        return "[Desktop Entry]\nType=Application\nName=FileStudio\nComment=Keeps watching folders and running scheduled cleanups\n"
                + "Exec=" + exec + "\nTerminal=false\nX-GNOME-Autostart-enabled=true\n";
    }

    static String plist(String launcher) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n"
                + "<plist version=\"1.0\">\n<dict>\n"
                + "  <key>Label</key>\n  <string>com.vitalsoft.filestudio</string>\n"
                + "  <key>ProgramArguments</key>\n  <array>\n    <string>" + xml(launcher) + "</string>\n    <string>" + FLAG + "</string>\n  </array>\n"
                + "  <key>RunAtLoad</key>\n  <true/>\n</dict>\n</plist>\n";
    }

    private static String xml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    static String cmdFile(String launcher) {
        return "@echo off\r\nstart \"\" \"" + launcher + "\" " + FLAG + "\r\n";
    }

    /** Writes the file (replacing an older one). */
    public static void enable(Entry entry) throws IOException {
        Files.createDirectories(entry.file().getParent());
        Path tmp = entry.file().resolveSibling(entry.file().getFileName() + ".tmp");
        Files.writeString(tmp, entry.content(), StandardCharsets.UTF_8);
        Files.move(tmp, entry.file(), StandardCopyOption.REPLACE_EXISTING);
    }

    public static void disable(Entry entry) throws IOException {
        Files.deleteIfExists(entry.file());
    }

    public static boolean isEnabled(Entry entry) {
        return Files.isRegularFile(entry.file());
    }
}
