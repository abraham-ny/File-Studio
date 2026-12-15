package com.vitalsoft.filestudio.notifications;

import com.vitalsoft.filestudio.services.Database;
import com.vitalsoft.filestudio.services.SettingsService;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Decides what is shown and keeps the history. Showing is left to a {@link Presenter}, so the rules can be
 * tested without a screen and so a different presenter (a system notification, say) can be added later.
 */
public final class NotificationCenter {
    public interface Presenter {
        /** Called on any thread; the presenter moves to the UI thread itself. */
        void present(Notice notice, int seconds);
    }

    public record Record(long id, long at, String category, String severity, String title, String body, boolean shown) { }

    private final SettingsService settings;
    private final Database database;
    private final AtomicReference<Presenter> presenter = new AtomicReference<>();
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();

    public NotificationCenter(SettingsService settings, Database database) {
        this.settings = settings;
        this.database = database;
    }

    public void setPresenter(Presenter p) {
        presenter.set(p);
    }

    /** Whether a popup is allowed for this notice right now. History is kept either way. */
    public boolean shouldPopup(Notice n) {
        if (!settings.getBoolean("notifications.enabled")) {
            return false;
        }
        boolean critical = n.severity() == Notice.Severity.CRITICAL;
        if (settings.getBoolean("notifications.dnd") && !(critical && settings.getBoolean("notifications.criticalBreaksDnd"))) {
            return false;
        }
        return switch (n.category()) {
            case Notice.JOBS -> settings.getBoolean("notifications.jobs");
            case Notice.WATCH -> settings.getBoolean("notifications.watch");
            case Notice.REMINDERS -> settings.getBoolean("notifications.reminders");
            default -> true;
        };
    }

    public int seconds() {
        return settings.getInt("notifications.durationSeconds", 2, 60);
    }

    public void post(Notice n) {
        boolean show = shouldPopup(n);
        Presenter p = presenter.get();
        boolean shown = show && p != null;
        database.write(c -> {
            try (PreparedStatement s = c.prepareStatement("INSERT INTO notifications(at, category, severity, title, body, shown) "
                    + "VALUES(?, ?, ?, ?, ?, ?)")) {
                s.setLong(1, System.currentTimeMillis());
                s.setString(2, n.category());
                s.setString(3, n.severity().name());
                s.setString(4, n.title());
                s.setString(5, n.body().length() > 2000 ? n.body().substring(0, 2000) : n.body());
                s.setInt(6, shown ? 1 : 0);
                return s.executeUpdate();
            }
        }, () -> listeners.forEach(Runnable::run));
        if (shown) {
            p.present(n, seconds());
        }
    }

    public List<Record> history(int limit) throws SQLException {
        return database.read(c -> {
            List<Record> out = new ArrayList<>();
            try (Statement s = c.createStatement();
                 ResultSet r = s.executeQuery("SELECT id, at, category, severity, title, body, shown FROM notifications "
                         + "ORDER BY id DESC LIMIT " + limit)) {
                while (r.next()) {
                    out.add(new Record(r.getLong(1), r.getLong(2), r.getString(3), r.getString(4), r.getString(5),
                            r.getString(6), r.getInt(7) != 0));
                }
            }
            return out;
        });
    }

    public void clearHistory() {
        database.write(c -> {
            try (Statement s = c.createStatement()) {
                return s.executeUpdate("DELETE FROM notifications");
            }
        }, () -> listeners.forEach(Runnable::run));
    }

    public void prune(int days) {
        long cutoff = System.currentTimeMillis() - days * 86_400_000L;
        database.write(c -> {
            try (PreparedStatement s = c.prepareStatement("DELETE FROM notifications WHERE at < ?")) {
                s.setLong(1, cutoff);
                return s.executeUpdate();
            }
        });
    }

    /** Runs on the database thread after each change. */
    public void addListener(Runnable l) { listeners.add(l); }

    public void removeListener(Runnable l) { listeners.remove(l); }
}
