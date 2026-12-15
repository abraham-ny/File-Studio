package com.vitalsoft.filestudio.services;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.IntSupplier;

/** Most-recently-used folders, newest first. */
public final class RecentFolders {
    private final Database database;
    private final IntSupplier limit;
    private final List<String> folders = new ArrayList<>();
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();
    private long clock;

    public RecentFolders(Database database, IntSupplier limit) throws SQLException {
        this.database = database;
        this.limit = limit;
        database.read(c -> {
            try (Statement s = c.createStatement();
                 ResultSet r = s.executeQuery("SELECT path, used_at FROM recent_dirs ORDER BY used_at DESC")) {
                while (r.next()) {
                    folders.add(r.getString(1));
                    clock = Math.max(clock, r.getLong(2));
                }
            }
            return null;
        });
    }

    public List<String> list() {
        return List.copyOf(folders.subList(0, Math.min(folders.size(), limit.getAsInt())));
    }

    public void add(String path) {
        folders.remove(path);
        folders.add(0, path);
        // Strictly increasing, so two folders added in one millisecond keep their order.
        clock = Math.max(clock + 1, System.currentTimeMillis());
        long stamp = clock;
        int keep = limit.getAsInt();
        while (folders.size() > keep) {
            folders.remove(folders.size() - 1);
        }
        database.write(c -> {
            try (PreparedStatement p = c.prepareStatement(
                    "INSERT INTO recent_dirs(path, used_at) VALUES(?, ?) ON CONFLICT(path) DO UPDATE SET used_at = excluded.used_at")) {
                p.setString(1, path);
                p.setLong(2, stamp);
                p.executeUpdate();
            }
            try (PreparedStatement p = c.prepareStatement(
                    "DELETE FROM recent_dirs WHERE path NOT IN (SELECT path FROM recent_dirs ORDER BY used_at DESC LIMIT ?)")) {
                p.setInt(1, keep);
                return p.executeUpdate();
            }
        });
        listeners.forEach(Runnable::run);
    }

    public void clear() {
        folders.clear();
        database.write(c -> {
            try (Statement s = c.createStatement()) {
                return s.executeUpdate("DELETE FROM recent_dirs");
            }
        });
        listeners.forEach(Runnable::run);
    }

    public void addListener(Runnable listener) {
        listeners.add(listener);
    }
}
