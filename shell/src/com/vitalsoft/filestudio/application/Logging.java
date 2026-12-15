package com.vitalsoft.filestudio.application;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.FileHandler;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;

/** Rotating log file in the data directory. */
public final class Logging {
    private static final Logger ROOT = Logger.getLogger("com.vitalsoft.filestudio");
    private static FileHandler handler;

    private Logging() { }

    public static void start(Path dataDir) {
        try {
            Path logs = Files.createDirectories(dataDir.resolve("logs"));
            // %% escapes '%' in the directory part of a FileHandler pattern.
            String pattern = logs.toString().replace("%", "%%") + "/shell-%g.log";
            handler = new FileHandler(pattern, 1_000_000, 3, true);
            handler.setFormatter(new SimpleFormatter());
            ROOT.addHandler(handler);
            ROOT.setLevel(Level.INFO);
        } catch (IOException e) {
            ROOT.log(Level.WARNING, "File logging is unavailable", e);
        }
    }

    public static void stop() {
        if (handler != null) {
            ROOT.removeHandler(handler);
            handler.close();
            handler = null;
        }
    }
}
