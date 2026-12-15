package com.vitalsoft.filestudio.services;

import com.vitalsoft.filestudio.models.ModuleInfo;
import com.vitalsoft.filestudio.runtime.ModuleDescriptor;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

/** The modules the shell knows: shipped presets, validated descriptors and the user's enable choices. */
public final class ModuleRegistry {
    private static final Logger LOG = Logger.getLogger(ModuleRegistry.class.getName());

    private final Database database;
    private final Map<String, ModuleInfo> modules = new LinkedHashMap<>();
    private final Map<String, ModuleDescriptor> installed = new HashMap<>();
    private final Map<String, Boolean> enabled = new HashMap<>();
    private final List<ModuleDescriptor.Problem> problems;

    public ModuleRegistry(Database database, Presets presets, ModuleDescriptor.Scan scan) throws SQLException {
        this.database = database;
        this.problems = scan.problems();
        problems.forEach(p -> LOG.warning(() -> "Module not loaded from " + p.directory() + ": " + p.reason()));
        presets.modules().forEach(m -> {
            modules.put(m.id(), m);
            enabled.put(m.id(), m.defaultEnabled());
        });
        for (ModuleDescriptor d : scan.modules()) {
            ModuleInfo preset = modules.get(d.id());
            installed.put(d.id(), d);
            enabled.putIfAbsent(d.id(), true);
            modules.put(d.id(), new ModuleInfo(d.id(), d.family(), d.name(), d.description(), d.category(),
                    d.template(), preset != null ? preset.icon() : d.icon(), d.edition(),
                    enabled.get(d.id()), preset == null || preset.multipleTabs(),
                    preset != null ? preset.plannedPhase() : 0, d.mode()));
        }
        database.read(c -> {
            try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT id, enabled FROM modules")) {
                while (r.next()) {
                    enabled.put(r.getString(1), r.getInt(2) != 0);
                }
            }
            return null;
        });
        installed.values().forEach(this::record);
    }

    private void record(ModuleDescriptor d) {
        boolean on = enabled.get(d.id());
        database.write(c -> {
            try (PreparedStatement p = c.prepareStatement("INSERT INTO modules(id, version, enabled, installed_at) "
                    + "VALUES(?, ?, ?, ?) ON CONFLICT(id) DO UPDATE SET version = excluded.version")) {
                p.setString(1, d.id());
                p.setString(2, d.version());
                p.setInt(3, on ? 1 : 0);
                p.setString(4, Instant.now().toString());
                return p.executeUpdate();
            }
        });
    }

    /** The modules people can open. Background workers (such as the directory watcher) are not listed. */
    public List<ModuleInfo> modules() {
        return modules.values().stream().filter(m -> !ModuleInfo.BACKGROUND.equals(m.mode())).collect(java.util.stream.Collectors.toCollection(ArrayList::new));
    }

    public ModuleInfo module(String id) {
        return modules.get(id);
    }

    /** Null when the module is not installed (planned, or its descriptor was rejected). */
    public ModuleDescriptor descriptor(String id) {
        return installed.get(id);
    }

    public boolean isEnabled(String id) {
        return enabled.getOrDefault(id, false);
    }

    public void setEnabled(String id, boolean on) {
        ModuleDescriptor d = installed.get(id);
        if (d == null) {
            return;
        }
        enabled.put(id, on);
        database.write(c -> {
            try (PreparedStatement p = c.prepareStatement("UPDATE modules SET enabled = ? WHERE id = ?")) {
                p.setInt(1, on ? 1 : 0);
                p.setString(2, id);
                return p.executeUpdate();
            }
        });
    }

    public List<ModuleDescriptor.Problem> problems() {
        return problems;
    }

    public String status(String id) {
        ModuleDescriptor d = installed.get(id);
        if (d != null) {
            return (isEnabled(id) ? "Installed " : "Disabled ") + d.version();
        }
        ModuleInfo m = modules.get(id);
        return "Planned (Phase " + (m == null ? "?" : m.plannedPhase()) + ")";
    }
}
