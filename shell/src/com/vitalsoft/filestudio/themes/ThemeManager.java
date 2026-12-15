package com.vitalsoft.filestudio.themes;

import com.vitalsoft.filestudio.services.SettingsService;
import javafx.application.Platform;
import javafx.scene.Parent;
import javafx.scene.Scene;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/**
 * The only place colours are chosen. Stylesheets use looked-up colours
 * (-fs-*); this class switches the palette class and sets accent and font size.
 */
public final class ThemeManager {
    private static final Pattern HEX = Pattern.compile("#[0-9a-fA-F]{6}");

    private final SettingsService settings;
    private final BooleanSupplier systemProbe;
    private final List<Scene> scenes = new ArrayList<>();
    private boolean systemDark;

    public ThemeManager(SettingsService settings) {
        this(settings, SystemThemeDetector::isDark);
    }

    public ThemeManager(SettingsService settings, BooleanSupplier systemProbe) {
        this.settings = settings;
        this.systemProbe = systemProbe;
        settings.addListener(key -> {
            if (key.startsWith("appearance.")) {
                applyAll();
                if (key.equals("appearance.theme")) {
                    refreshSystemTheme();
                }
            }
        });
    }

    public void register(Scene scene) {
        scene.getStylesheets().add(Objects.requireNonNull(getClass().getResource("/css/app.css")).toExternalForm());
        scenes.add(scene);
        apply(scene);
    }

    public void unregister(Scene scene) {
        scenes.remove(scene);
    }

    /** Re-reads the OS preference in the background; cheap to call on focus. */
    public void refreshSystemTheme() {
        if (ThemeMode.parse(settings.get("appearance.theme")) != ThemeMode.SYSTEM) {
            return;
        }
        Thread probe = new Thread(() -> {
            boolean dark = systemProbe.getAsBoolean();
            Platform.runLater(() -> {
                if (dark != systemDark) {
                    systemDark = dark;
                    applyAll();
                }
            });
        }, "system-theme");
        probe.setDaemon(true);
        probe.start();
    }

    public boolean isDark() {
        return switch (ThemeMode.parse(settings.get("appearance.theme"))) {
            case DARK -> true;
            case LIGHT -> false;
            case SYSTEM -> systemDark;
        };
    }

    private void applyAll() {
        scenes.forEach(this::apply);
    }

    private void apply(Scene scene) {
        Parent root = scene.getRoot();
        root.getStyleClass().removeAll("theme-light", "theme-dark", "compact", "no-animations");
        root.getStyleClass().add(isDark() ? "theme-dark" : "theme-light");
        if ("compact".equals(settings.get("appearance.density"))) {
            root.getStyleClass().add("compact");
        }
        if (!settings.getBoolean("appearance.animations")) {
            root.getStyleClass().add("no-animations");
        }
        root.setStyle(inlineStyle(settings.get("appearance.accent"), settings.getInt("appearance.fontSize", 11, 18)));
    }

    /** Values that are not a plain hex colour never reach the style string. */
    static String inlineStyle(String accent, int fontSize) {
        String colour = HEX.matcher(accent).matches() ? accent : "#2563eb";
        return "-fs-accent: " + colour + "; -fx-font-size: " + fontSize + "px;";
    }
}
