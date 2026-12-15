package com.vitalsoft.filestudio.application;

import java.awt.Desktop;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Opens web pages in the user's browser without blocking the UI thread. */
public final class ExternalLinks {
    /** The licences list in the project repository (HEAD is the default branch). Commit THIRD_PARTY_LICENSES.md there. */
    public static final String OPEN_SOURCE_LICENSES_URL = "https://github.com/abraham-ny/File-Studio/blob/HEAD/THIRD_PARTY_LICENSES.md";

    /** The project page and the donation page; both are fixed and not editable in the application. */
    public static final String PROJECT_URL = "https://github.com/abraham-ny/File-Studio";
    public static final String DONATE_URL = "https://ko-fi.com/abrahamny";

    private static final Logger LOG = Logger.getLogger(ExternalLinks.class.getName());

    private ExternalLinks() { }

    public static boolean isPlaceholder(String url) {
        return url.contains("REPLACE-WITH");
    }

    /** onFailure runs on a background thread. */
    public static void open(String url, Consumer<String> onFailure) {
        Thread thread = new Thread(() -> {
            if (!tryDesktop(url) && !tryCommand(url)) {
                onFailure.accept(url);
            }
        }, "open-link");
        thread.setDaemon(true);
        thread.start();
    }

    private static boolean tryDesktop(String url) {
        // AWT's Desktop can hang alongside JavaFX's GTK on Linux, so Linux uses xdg-open.
        if (osName().contains("linux")) {
            return false;
        }
        try {
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                Desktop.getDesktop().browse(URI.create(url));
                return true;
            }
        } catch (Exception e) {
            LOG.log(Level.WARNING, "Desktop browse failed", e);
        }
        return false;
    }

    private static boolean tryCommand(String url) {
        String os = osName();
        // No shell is involved: the URL is passed as a single argument.
        List<String> command = os.startsWith("windows") ? List.of("rundll32", "url.dll,FileProtocolHandler", url)
                : os.startsWith("mac") ? List.of("open", url)
                : List.of("xdg-open", url);
        try {
            Process process = new ProcessBuilder(command)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            // Still running after a few seconds means the opener launched something.
            return !process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS) || process.exitValue() == 0;
        } catch (Exception e) {
            LOG.log(Level.WARNING, "Could not start a browser", e);
            return false;
        }
    }

    private static String osName() {
        return System.getProperty("os.name").toLowerCase(Locale.ROOT);
    }
}
