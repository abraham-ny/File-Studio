package com.vitalsoft.filestudio.services;

import java.io.File;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Watched folders, ignore rules and the log of what was seen. Folders and rules are kept in memory as well as in
 * SQLite so the screens are correct the moment a change is made; events are read from the database.
 */
public final class WatchStore {
    public record Entry(String id, String path, boolean recursive, boolean enabled, long addedAt) { }

    public record Rule(long id, String pattern, String note, boolean enabled) { }

    public record Event(long id, long at, String entryId, String path, String event, long size, String flags) {
        public boolean has(String flag) {
            return ("," + flags + ",").contains("," + flag + ",");
        }
    }

    private final Database database;
    private final List<Entry> entries = new CopyOnWriteArrayList<>();
    private final List<Rule> rules = new CopyOnWriteArrayList<>();
    private final AtomicLong nextRule = new AtomicLong(1);
    private final List<Runnable> configListeners = new CopyOnWriteArrayList<>();
    private final List<Runnable> eventListeners = new CopyOnWriteArrayList<>();

    public WatchStore(Database database) throws SQLException {
        this.database = database;
        database.read(c -> {
            try (Statement s = c.createStatement()) {
                try (ResultSet r = s.executeQuery("SELECT id, path, recursive, enabled, added_at FROM watch_entries ORDER BY added_at")) {
                    while (r.next()) {
                        entries.add(new Entry(r.getString(1), r.getString(2), r.getInt(3) != 0, r.getInt(4) != 0, r.getLong(5)));
                    }
                }
                try (ResultSet r = s.executeQuery("SELECT id, pattern, note, enabled FROM ignore_rules ORDER BY id")) {
                    while (r.next()) {
                        rules.add(new Rule(r.getLong(1), r.getString(2), r.getString(3), r.getInt(4) != 0));
                        nextRule.set(Math.max(nextRule.get(), r.getLong(1) + 1));
                    }
                }
            }
            return null;
        });
    }

    // ---- watched folders ----

    public List<Entry> entries() {
        return List.copyOf(entries);
    }

    public List<Entry> enabledEntries() {
        return entries.stream().filter(Entry::enabled).toList();
    }

    /** @throws IllegalArgumentException when the folder cannot be watched */
    public Entry addEntry(String path, boolean recursive) {
        File dir = new File(path == null ? "" : path.trim());
        if (!dir.isAbsolute() || !dir.isDirectory()) {
            throw new IllegalArgumentException("Choose an existing folder.");
        }
        String normal = dir.toPath().toAbsolutePath().normalize().toString();
        if (entries.stream().anyMatch(e -> e.path().equals(normal))) {
            throw new IllegalArgumentException("That folder is already in the Watch List.");
        }
        Entry entry = new Entry(UUID.randomUUID().toString(), normal, recursive, true, System.currentTimeMillis());
        entries.add(entry);
        write("INSERT INTO watch_entries(id, path, recursive, enabled, added_at) VALUES(?, ?, ?, 1, ?)",
                entry.id(), entry.path(), recursive ? 1 : 0, entry.addedAt());
        configChanged();
        return entry;
    }

    public void removeEntry(String id) {
        if (entries.removeIf(e -> e.id().equals(id))) {
            write("DELETE FROM watch_entries WHERE id = ?", id);
            configChanged();
        }
    }

    public void updateEntry(String id, boolean recursive, boolean enabled) {
        for (int i = 0; i < entries.size(); i++) {
            Entry e = entries.get(i);
            if (e.id().equals(id)) {
                entries.set(i, new Entry(id, e.path(), recursive, enabled, e.addedAt()));
                write("UPDATE watch_entries SET recursive = ?, enabled = ? WHERE id = ?", recursive ? 1 : 0, enabled ? 1 : 0, id);
                configChanged();
                return;
            }
        }
    }

    // ---- ignore rules ----

    public List<Rule> rules() {
        return List.copyOf(rules);
    }

    public List<String> activePatterns() {
        return rules.stream().filter(Rule::enabled).map(Rule::pattern).toList();
    }

    /** @throws IllegalArgumentException for an empty, oversized or malformed pattern, or one already listed */
    public Rule addRule(String pattern, String note) {
        String p = pattern == null ? "" : pattern.trim();
        validatePattern(p);
        if (rules.stream().anyMatch(r -> r.pattern().equalsIgnoreCase(p))) {
            throw new IllegalArgumentException("That pattern is already in the Ignore List.");
        }
        Rule rule = new Rule(nextRule.getAndIncrement(), p, note == null ? "" : note.trim(), true);
        rules.add(rule);
        write("INSERT INTO ignore_rules(id, pattern, note, enabled) VALUES(?, ?, ?, 1)", rule.id(), rule.pattern(), rule.note());
        configChanged();
        return rule;
    }

    public void removeRule(long id) {
        if (rules.removeIf(r -> r.id() == id)) {
            write("DELETE FROM ignore_rules WHERE id = ?", id);
            configChanged();
        }
    }

    public void setRuleEnabled(long id, boolean enabled) {
        for (int i = 0; i < rules.size(); i++) {
            Rule r = rules.get(i);
            if (r.id() == id) {
                rules.set(i, new Rule(id, r.pattern(), r.note(), enabled));
                write("UPDATE ignore_rules SET enabled = ? WHERE id = ?", enabled ? 1 : 0, id);
                configChanged();
                return;
            }
        }
    }

    /** Patterns follow the workers' rules: * ? [..] globs, no separators means "any file or folder with that name". */
    static void validatePattern(String p) {
        if (p.isEmpty()) {
            throw new IllegalArgumentException("Enter a pattern, for example *.tmp or node_modules.");
        }
        if (p.length() > 300 || p.indexOf('\0') >= 0 || p.indexOf('\n') >= 0) {
            throw new IllegalArgumentException("That pattern is not valid.");
        }
        if (p.equals("*") || p.equals("*/*") || p.equals("/") || (p.indexOf('*') >= 0 && p.matches("[*?/]+"))) {
            throw new IllegalArgumentException("That pattern would ignore everything.");
        }
        int open = 0;
        boolean escaped = false;
        for (char ch : p.toCharArray()) {
            if (escaped) {
                escaped = false;
            } else if (ch == '\\' && File.separatorChar != '\\') {
                escaped = true;
            } else if (ch == '[') {
                open++;
            } else if (ch == ']' && open > 0) {
                open--;
            }
        }
        if (open > 0 || escaped) {
            throw new IllegalArgumentException("That pattern has an unclosed [ or a stray backslash.");
        }
    }

    // ---- events ----

    public void addEvents(List<Event> events) {
        if (events.isEmpty()) {
            return;
        }
        database.write(c -> {
            try (PreparedStatement p = c.prepareStatement(
                    "INSERT INTO watch_events(at, entry_id, path, event, size, flags) VALUES(?, ?, ?, ?, ?, ?)")) {
                for (Event e : events) {
                    p.setLong(1, e.at());
                    p.setString(2, e.entryId());
                    p.setString(3, e.path());
                    p.setString(4, e.event());
                    p.setLong(5, e.size());
                    p.setString(6, e.flags());
                    p.addBatch();
                }
                p.executeBatch();
            }
            return null;
        }, () -> eventListeners.forEach(Runnable::run));
    }

    /** Newest first. {@code flag} may be null, or "large", "sensitive" or "bulk". */
    public List<Event> events(int limit, String flag) throws SQLException {
        return database.read(c -> {
            List<Event> out = new ArrayList<>();
            String where = flag == null ? "" : " WHERE (',' || flags || ',') LIKE ?";
            try (PreparedStatement p = c.prepareStatement("SELECT id, at, entry_id, path, event, size, flags FROM watch_events"
                    + where + " ORDER BY id DESC LIMIT ?")) {
                int i = 1;
                if (flag != null) {
                    p.setString(i++, "%," + flag + ",%");
                }
                p.setInt(i, limit);
                try (ResultSet r = p.executeQuery()) {
                    while (r.next()) {
                        out.add(new Event(r.getLong(1), r.getLong(2), r.getString(3), r.getString(4), r.getString(5),
                                r.getLong(6), r.getString(7)));
                    }
                }
            }
            return out;
        });
    }

    public long countSince(long sinceMillis, String flag) throws SQLException {
        return database.read(c -> {
            String where = flag == null ? "" : " AND (',' || flags || ',') LIKE ?";
            try (PreparedStatement p = c.prepareStatement("SELECT COUNT(*) FROM watch_events WHERE at >= ?" + where)) {
                p.setLong(1, sinceMillis);
                if (flag != null) {
                    p.setString(2, "%," + flag + ",%");
                }
                try (ResultSet r = p.executeQuery()) {
                    return r.next() ? r.getLong(1) : 0L;
                }
            }
        });
    }

    public void prune(int days) {
        long cutoff = System.currentTimeMillis() - days * 86_400_000L;
        write("DELETE FROM watch_events WHERE at < ?", cutoff);
    }

    public void clearEvents() {
        database.write(c -> {
            try (Statement s = c.createStatement()) {
                return s.executeUpdate("DELETE FROM watch_events");
            }
        }, () -> eventListeners.forEach(Runnable::run));
    }

    public void addConfigListener(Runnable l) { configListeners.add(l); }

    public void removeConfigListener(Runnable l) { configListeners.remove(l); }

    public void addEventListener(Runnable l) { eventListeners.add(l); }

    public void removeEventListener(Runnable l) { eventListeners.remove(l); }

    private void configChanged() {
        configListeners.forEach(Runnable::run);
    }

    private void write(String sql, Object... values) {
        database.write(c -> {
            try (PreparedStatement p = c.prepareStatement(sql)) {
                for (int i = 0; i < values.length; i++) {
                    p.setObject(i + 1, values[i]);
                }
                return p.executeUpdate();
            }
        });
    }
}
