package com.vitalsoft.filestudio.application;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Lets only one FileStudio use a data folder at a time. Two copies would both watch folders, both write the same
 * database and both show every alert. The operating system drops the lock if the process dies.
 */
public final class SingleInstance implements AutoCloseable {
    private final FileChannel channel;
    private final FileLock lock;

    private SingleInstance(FileChannel channel, FileLock lock) {
        this.channel = channel;
        this.lock = lock;
    }

    /** @return the lock, or null when another instance holds it */
    public static SingleInstance acquire(Path dataDir) throws IOException {
        Files.createDirectories(dataDir);
        FileChannel channel = FileChannel.open(dataDir.resolve("filestudio.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock lock;
        try {
            lock = channel.tryLock();
        } catch (java.nio.channels.OverlappingFileLockException e) {
            lock = null; // The same JVM already holds it.
        }
        if (lock == null) {
            channel.close();
            return null;
        }
        return new SingleInstance(channel, lock);
    }

    private static final String REQUEST = "show.request";

    /** Asks the running instance to bring its window forward. Used when a second copy is started. */
    public static void requestShow(Path dataDir) {
        try {
            Files.writeString(dataDir.resolve(REQUEST), Long.toString(System.currentTimeMillis()));
        } catch (IOException ignored) {
            // Nothing more can be done; the first copy keeps running.
        }
    }

    private volatile boolean watching;

    /** Runs the action (on a background thread) whenever a second copy asked for the window. */
    public void onShowRequest(Path dataDir, Runnable action) {
        watching = true;
        try {
            Files.deleteIfExists(dataDir.resolve(REQUEST)); // Left over from before this start.
        } catch (IOException ignored) {
            // Harmless.
        }
        Thread t = new Thread(() -> {
            Path request = dataDir.resolve(REQUEST);
            while (watching) {
                try {
                    if (Files.deleteIfExists(request)) {
                        action.run();
                    }
                    Thread.sleep(700);
                } catch (IOException e) {
                    // Try again on the next round.
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "show-request");
        t.setDaemon(true);
        t.start();
    }

    @Override
    public void close() {
        watching = false;
        try {
            lock.release();
            channel.close();
        } catch (IOException ignored) {
            // The lock ends with the process anyway.
        }
    }
}
