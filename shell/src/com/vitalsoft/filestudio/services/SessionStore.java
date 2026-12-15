package com.vitalsoft.filestudio.services;

import com.vitalsoft.filestudio.models.TabState;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/** Open tabs, so they can be restored at the next start. */
public final class SessionStore {
    private final Database database;

    public SessionStore(Database database) {
        this.database = database;
    }

    public List<TabState> load() throws SQLException {
        return database.read(c -> {
            List<TabState> tabs = new ArrayList<>();
            try (Statement s = c.createStatement();
                 ResultSet r = s.executeQuery("SELECT kind, target, folder, selected FROM open_tabs ORDER BY position")) {
                while (r.next()) {
                    tabs.add(new TabState(r.getString(1), r.getString(2), r.getString(3), r.getInt(4) != 0));
                }
            }
            return tabs;
        });
    }

    public void save(List<TabState> tabs) {
        List<TabState> copy = List.copyOf(tabs);
        database.write(c -> {
            try (Statement s = c.createStatement()) {
                s.executeUpdate("DELETE FROM open_tabs");
            }
            try (PreparedStatement p = c.prepareStatement(
                    "INSERT INTO open_tabs(position, kind, target, folder, selected) VALUES(?, ?, ?, ?, ?)")) {
                for (int i = 0; i < copy.size(); i++) {
                    TabState t = copy.get(i);
                    p.setInt(1, i);
                    p.setString(2, t.kind());
                    p.setString(3, t.target());
                    p.setString(4, t.folder());
                    p.setInt(5, t.selected() ? 1 : 0);
                    p.executeUpdate();
                }
            }
            return null;
        });
    }
}
