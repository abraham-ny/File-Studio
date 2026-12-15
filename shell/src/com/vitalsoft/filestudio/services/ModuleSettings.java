package com.vitalsoft.filestudio.services;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Each module's last used option values, kept apart from global settings and tied to a schema version. */
public final class ModuleSettings {
    private static final Logger LOG = Logger.getLogger(ModuleSettings.class.getName());

    private record Stored(int version, String json) { }

    private final Database database;
    private final Map<String, Stored> cache = new HashMap<>();

    public ModuleSettings(Database database) {
        this.database = database;
    }

    public JsonObject load(String moduleId, int schemaVersion) {
        try {
            Stored stored = cache.get(moduleId);
            if (stored == null) {
                stored = database.read(c -> {
                    try (PreparedStatement p = c.prepareStatement(
                            "SELECT schema_version, values_json FROM module_settings WHERE module_id = ?")) {
                        p.setString(1, moduleId);
                        try (ResultSet r = p.executeQuery()) {
                            return r.next() ? new Stored(r.getInt(1), r.getString(2)) : null;
                        }
                    }
                });
            }
            if (stored != null && stored.version() == schemaVersion) {
                return JsonParser.parseString(stored.json()).getAsJsonObject();
            }
        } catch (SQLException | RuntimeException e) {
            LOG.log(Level.WARNING, "Could not read settings of " + moduleId, e);
        }
        return new JsonObject();
    }

    public void save(String moduleId, int schemaVersion, JsonObject values) {
        Stored stored = new Stored(schemaVersion, values.toString());
        cache.put(moduleId, stored);
        database.write(c -> {
            try (PreparedStatement p = c.prepareStatement("INSERT INTO module_settings VALUES(?, ?, ?) "
                    + "ON CONFLICT(module_id) DO UPDATE SET schema_version = excluded.schema_version, "
                    + "values_json = excluded.values_json")) {
                p.setString(1, moduleId);
                p.setInt(2, stored.version());
                p.setString(3, stored.json());
                return p.executeUpdate();
            }
        });
    }
}
