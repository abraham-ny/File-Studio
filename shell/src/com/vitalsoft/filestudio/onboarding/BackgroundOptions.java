package com.vitalsoft.filestudio.onboarding;

import com.vitalsoft.filestudio.application.BackgroundMode;
import com.vitalsoft.filestudio.services.Autostart;
import com.vitalsoft.filestudio.services.SettingsService;
import com.vitalsoft.filestudio.views.Ui;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Label;
import javafx.scene.layout.VBox;

/** The two background choices, shared by the setup wizard and Settings. Each change is saved at once. */
public final class BackgroundOptions {
    private BackgroundOptions() { }

    public static VBox build(SettingsService s, String idPrefix) {
        return build(s, idPrefix, BackgroundMode.trayAvailable(), Autostart.launcher() != null);
    }

    static VBox build(SettingsService s, String idPrefix, boolean tray, boolean installed) {
        CheckBox keep = new CheckBox("Keep FileStudio running in the system tray when I close the window");
        keep.setId(idPrefix + "-keep");
        keep.setWrapText(true);
        keep.setSelected(tray && s.getBoolean(BackgroundMode.ENABLED));
        keep.setDisable(!tray);
        CheckBox login = new CheckBox("Start FileStudio in the tray when I log in");
        login.setId(idPrefix + "-login");
        login.setWrapText(true);
        login.setSelected(installed && s.getBoolean(BackgroundMode.START_AT_LOGIN));
        login.setDisable(!installed);
        Label status = Ui.label("", "muted");
        status.setId(idPrefix + "-status");
        status.setWrapText(true);
        status.setText(!tray ? "This desktop has no system tray that FileStudio can use, so closing the window quits it."
                : !installed ? "Start at login is available in the installed app, not when run from a build folder."
                : "Both can be changed here at any time.");
        keep.setOnAction(e -> {
            s.set(BackgroundMode.ENABLED, keep.isSelected());
            if (!keep.isSelected() && login.isSelected()) {
                // A login start without a tray would leave nothing to bring the window back with.
                login.setSelected(false);
                change(s, login, status);
            }
        });
        login.setOnAction(e -> change(s, login, status));
        VBox box = new VBox(8, keep, login, status);
        return box;
    }

    private static void change(SettingsService s, CheckBox login, Label status) {
        String problem = BackgroundMode.applyStartAtLogin(login.isSelected());
        if (problem != null) {
            login.setSelected(!login.isSelected());
            status.setText(problem);
            return;
        }
        s.set(BackgroundMode.START_AT_LOGIN, login.isSelected());
    }
}
