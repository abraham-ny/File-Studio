package com.vitalsoft.filestudio.services;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * One SQLite connection. Writes are queued on a single background thread so the
 * UI never waits on disk; reads happen under the same lock.
 */
public final class Database implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(Database.class.getName());

    /** Append only. Entry N upgrades the schema from version N to N+1. */
    private static final List<List<String>> MIGRATIONS = List.of(List.of(
            "CREATE TABLE settings (key TEXT PRIMARY KEY, value TEXT NOT NULL)",
            "CREATE TABLE recent_dirs (path TEXT PRIMARY KEY, used_at INTEGER NOT NULL)",
            "CREATE TABLE open_tabs (position INTEGER PRIMARY KEY, kind TEXT NOT NULL, "
                    + "target TEXT NOT NULL, folder TEXT NOT NULL, selected INTEGER NOT NULL)"),
            List.of(
            "CREATE TABLE modules (id TEXT PRIMARY KEY, version TEXT NOT NULL, enabled INTEGER NOT NULL, "
                    + "installed_at TEXT NOT NULL)",
            "CREATE TABLE module_settings (module_id TEXT PRIMARY KEY, schema_version INTEGER NOT NULL, "
                    + "values_json TEXT NOT NULL)",
            "CREATE TABLE jobs (id TEXT PRIMARY KEY, module_id TEXT NOT NULL, started_at TEXT NOT NULL, "
                    + "completed_at TEXT, status TEXT NOT NULL, input_json TEXT, result_json TEXT, error_message TEXT)",
            "CREATE TABLE job_events (job_id TEXT NOT NULL, seq INTEGER NOT NULL, at TEXT NOT NULL, "
                    + "type TEXT NOT NULL, message TEXT NOT NULL, PRIMARY KEY (job_id, seq))"),
            List.of(
            "CREATE TABLE watch_entries (id TEXT PRIMARY KEY, path TEXT NOT NULL UNIQUE, recursive INTEGER NOT NULL, "
                    + "enabled INTEGER NOT NULL, added_at INTEGER NOT NULL)",
            "CREATE TABLE ignore_rules (id INTEGER PRIMARY KEY, pattern TEXT NOT NULL UNIQUE, note TEXT NOT NULL, "
                    + "enabled INTEGER NOT NULL)",
            "CREATE TABLE watch_events (id INTEGER PRIMARY KEY AUTOINCREMENT, at INTEGER NOT NULL, entry_id TEXT NOT NULL, "
                    + "path TEXT NOT NULL, event TEXT NOT NULL, size INTEGER NOT NULL, flags TEXT NOT NULL)",
            "CREATE INDEX watch_events_at ON watch_events(at)",
            "CREATE TABLE notifications (id INTEGER PRIMARY KEY AUTOINCREMENT, at INTEGER NOT NULL, category TEXT NOT NULL, "
                    + "severity TEXT NOT NULL, title TEXT NOT NULL, body TEXT NOT NULL, shown INTEGER NOT NULL)",
            "CREATE INDEX notifications_at ON notifications(at)"));

    @FunctionalInterface
    public interface Work<T> {
        T run(Connection connection) throws SQLException;
    }

    private final Connection connection;
    private final ExecutorService writer = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "db-writer");
        t.setDaemon(true);
        return t;
    });

    private Database(Connection connection) {
        this.connection = connection;
    }

    public static Database open(Path file) throws SQLException, IOException {
        Files.createDirectories(file.toAbsolutePath().getParent());
        Connection connection = DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath());
        try {
            try (Statement s = connection.createStatement()) {
                s.execute("PRAGMA busy_timeout = 5000");
                s.execute("PRAGMA journal_mode = WAL");
            }
            migrate(connection);
        } catch (SQLException e) {
            connection.close();
            throw e;
        }
        return new Database(connection);
    }

    public static int latestSchema() {
        return MIGRATIONS.size();
    }

    private static void migrate(Connection c) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute("CREATE TABLE IF NOT EXISTS schema_version (version INTEGER NOT NULL)");
        }
        int current = 0;
        try (Statement s = c.createStatement();
             ResultSet r = s.executeQuery("SELECT MAX(version) FROM schema_version")) {
            if (r.next()) {
                current = r.getInt(1);
            }
        }
        if (current > MIGRATIONS.size()) {
            throw new SQLException("This data was written by a newer FileStudio (schema " + current + ").");
        }
        for (int version = current; version < MIGRATIONS.size(); version++) {
            c.setAutoCommit(false);
            try (Statement s = c.createStatement()) {
                for (String sql : MIGRATIONS.get(version)) {
                    s.execute(sql);
                }
                s.execute("INSERT INTO schema_version VALUES (" + (version + 1) + ")");
                c.commit();
            } catch (SQLException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(true);
            }
        }
    }

    public <T> T read(Work<T> work) throws SQLException {
        synchronized (connection) {
            return work.run(connection);
        }
    }

    /** Queues a write that runs in its own transaction. Failures are logged. */
    public void write(Work<?> work) {
        write(work, () -> { });
    }

    /** As {@link #write(Work)}, then runs {@code after} on the writer thread if it succeeded. */
    public void write(Work<?> work, Runnable after) {
        writer.execute(() -> {
            synchronized (connection) {
                try {
                    connection.setAutoCommit(false);
                    try {
                        work.run(connection);
                        connection.commit();
                    } catch (SQLException | RuntimeException e) {
                        connection.rollback();
                        throw e;
                    } finally {
                        connection.setAutoCommit(true);
                    }
                } catch (SQLException | RuntimeException e) {
                    LOG.log(Level.SEVERE, "Database write failed", e);
                    return;
                }
            }
            after.run();
        });
    }

    @Override
    public void close() {
        writer.shutdown();
        try {
            if (!writer.awaitTermination(5, TimeUnit.SECONDS)) {
                LOG.warning("Timed out waiting for database writes");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        try {
            connection.close();
        } catch (SQLException e) {
            LOG.log(Level.WARNING, "Closing the database failed", e);
        }
    }
}
