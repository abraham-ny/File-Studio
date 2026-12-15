package com.vitalsoft.filestudio.services;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * Shipped defaults overlaid with the user's changes. Only changes are stored, so
 * a newer default reaches everyone who never touched that setting.
 */
public final class SettingsService {
    private final Database database;
    private final Map<String, String> defaults;
    private final Map<String, String> overrides = new HashMap<>();
    private final List<Consumer<String>> listeners = new CopyOnWriteArrayList<>();

    public SettingsService(Database database, Map<String, String> defaults) throws SQLException {
        this.database = database;
        this.defaults = Map.copyOf(defaults);
        database.read(c -> {
            try (Statement s = c.createStatement();
                 ResultSet r = s.executeQuery("SELECT key, value FROM settings")) {
                while (r.next()) {
                    overrides.put(r.getString(1), r.getString(2));
                }
            }
            return null;
        });
    }

    public String get(String key) {
        String value = overrides.get(key);
        return value != null ? value : defaults.getOrDefault(key, "");
    }

    public boolean getBoolean(String key) {
        return Boolean.parseBoolean(get(key));
    }

    /** A whole number such as a time in milliseconds; 0 when empty or unreadable. */
    public long getLong(String key) {
        try {
            return Long.parseLong(get(key).trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** Falls back to the default when unreadable and clamps to the given range. */
    public int getInt(String key, int min, int max) {
        int value;
        try {
            value = Integer.parseInt(get(key).trim());
        } catch (NumberFormatException e) {
            try {
                value = Integer.parseInt(defaults.getOrDefault(key, ""));
            } catch (NumberFormatException bad) {
                value = min;
            }
        }
        return Math.max(min, Math.min(max, value));
    }

    public boolean isOverridden(String key) {
        return overrides.containsKey(key);
    }

    public void set(String key, String value) {
        if (value.equals(get(key))) {
            return;
        }
        if (value.equals(defaults.get(key))) {
            reset(key);
            return;
        }
        overrides.put(key, value);
        database.write(c -> {
            try (PreparedStatement p = c.prepareStatement(
                    "INSERT INTO settings(key, value) VALUES(?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value")) {
                p.setString(1, key);
                p.setString(2, value);
                return p.executeUpdate();
            }
        });
        notifyChanged(key);
    }

    public void set(String key, boolean value) {
        set(key, Boolean.toString(value));
    }

    public void reset(String key) {
        if (overrides.remove(key) == null) {
            return;
        }
        database.write(c -> {
            try (PreparedStatement p = c.prepareStatement("DELETE FROM settings WHERE key = ?")) {
                p.setString(1, key);
                return p.executeUpdate();
            }
        });
        notifyChanged(key);
    }

    public void addListener(Consumer<String> listener) {
        listeners.add(listener);
    }

    public void removeListener(Consumer<String> listener) {
        listeners.remove(listener);
    }

    private void notifyChanged(String key) {
        listeners.forEach(l -> l.accept(key));
    }
}
