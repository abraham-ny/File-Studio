package com.vitalsoft.filestudio.notifications;

import com.vitalsoft.filestudio.services.SettingsService;
import javafx.application.Platform;
import javafx.geometry.Rectangle2D;
import javafx.scene.Scene;
import javafx.stage.Screen;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/** Stacks popups in a screen corner, the oldest nearest the edge, and keeps their number in check. */
public final class PopupPresenter implements NotificationCenter.Presenter {
    private final SettingsService settings;
    private final Consumer<Scene> theme;
    private final Consumer<Scene> untheme;
    private final List<NotificationPopup> open = new ArrayList<>();
    private final List<Notice> waiting = new ArrayList<>();
    private int waitingSeconds = 8;

    public PopupPresenter(SettingsService settings, Consumer<Scene> theme, Consumer<Scene> untheme) {
        this.settings = settings;
        this.theme = theme;
        this.untheme = untheme;
    }

    @Override
    public void present(Notice notice, int seconds) {
        if (Platform.isFxApplicationThread()) {
            add(notice, seconds);
        } else {
            Platform.runLater(() -> add(notice, seconds));
        }
    }

    public int openCount() {
        return open.size();
    }

    public List<NotificationPopup> popups() {
        return List.copyOf(open);
    }

    private void add(Notice notice, int seconds) {
        int max = settings.getInt("notifications.maxVisible", 1, 8);
        if (open.size() >= max) {
            waiting.add(notice);
            waitingSeconds = seconds;
            // A long queue of old alerts is no use; the history keeps them.
            while (waiting.size() > 20) {
                waiting.remove(0);
            }
            return;
        }
        NotificationPopup[] self = new NotificationPopup[1];
        NotificationPopup real = new NotificationPopup(notice, seconds, settings.getBoolean("appearance.animations"),
                () -> closed(self[0]));
        self[0] = real;
        real.themed(theme);
        PopupLayout.Corner corner = PopupLayout.Corner.parse(settings.get("notifications.position"));
        Rectangle2D screen = Screen.getPrimary().getVisualBounds();
        double stacked = 0;
        for (NotificationPopup p : open) {
            stacked += p.stage().getHeight() + PopupLayout.GAP;
        }
        open.add(real);
        real.show(screen, corner, stacked);
    }

    private void closed(NotificationPopup popup) {
        if (popup != null) {
            open.remove(popup);
            untheme.accept(popup.stage().getScene());
        }
        relayout();
        if (!waiting.isEmpty() && open.size() < settings.getInt("notifications.maxVisible", 1, 8)) {
            add(waiting.remove(0), waitingSeconds);
        }
    }

    private void relayout() {
        PopupLayout.Corner corner = PopupLayout.Corner.parse(settings.get("notifications.position"));
        Rectangle2D screen = Screen.getPrimary().getVisualBounds();
        double stacked = 0;
        for (NotificationPopup p : open) {
            double h = p.stage().getHeight();
            p.moveTo(PopupLayout.position(screen, corner, p.stage().getWidth(), h, stacked)[1]);
            stacked += h + PopupLayout.GAP;
        }
    }

    /** Closes everything at once (used when the application exits). */
    public void closeAll() {
        waiting.clear();
        for (NotificationPopup p : new ArrayList<>(open)) {
            p.stage().hide();
            untheme.accept(p.stage().getScene());
        }
        open.clear();
    }
}
