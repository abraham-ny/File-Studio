package com.vitalsoft.filestudio.application;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * Starts the installer of a downloaded and verified app update. The file was checked against its published size and
 * SHA-256 by the updater; nothing here is built from text other than that path, and no shell is involved (the
 * command is an argument list).
 *
 * <ul>
 *   <li>Windows: the setup program, silently, which closes FileStudio, replaces it and starts it again.</li>
 *   <li>macOS: the disk image is opened; the person drags the app to Applications.</li>
 *   <li>Linux: the package is opened with the desktop's package installer (xdg-open); a .tar.gz is not installed for them.</li>
 * </ul>
 */
public final class AppInstaller {
    private AppInstaller() { }

    /** The command to run, or null when this kind of file is not installed from here. */
    public static List<String> plan(String osName, Path file) {
        String os = osName.toLowerCase(Locale.ROOT);
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        if (os.startsWith("windows") && name.endsWith(".exe")) {
            return List.of(file.toString(), "/SILENT", "/SUPPRESSMSGBOXES", "/CLOSEAPPLICATIONS", "/NORESTART");
        }
        if (os.contains("mac") && name.endsWith(".dmg")) {
            return List.of("open", file.toString());
        }
        if (os.contains("linux") && (name.endsWith(".deb") || name.endsWith(".rpm"))) {
            return List.of("xdg-open", file.toString());
        }
        return null;
    }

    /** True if the installer was started. The caller should then close FileStudio (Windows needs the files free). */
    public static boolean launch(Path file) throws IOException {
        List<String> command = plan(System.getProperty("os.name", ""), file.toAbsolutePath());
        if (command == null) {
            return false;
        }
        new ProcessBuilder(command).inheritIO().start();
        return true;
    }
}
