package com.vitalsoft.filestudio.views;

import javafx.scene.Group;
import javafx.scene.Node;
import javafx.scene.layout.StackPane;
import javafx.scene.shape.SVGPath;

import java.util.Map;

/** Line icons drawn for this project on a 20x20 grid; coloured by CSS. */
public final class Icons {
    private static final Map<String, String> PATHS = Map.ofEntries(
            Map.entry("home", "M3 9 L10 3 L17 9 M5 8 V17 H15 V8"),
            Map.entry("rename", "M3 17 H8 L16 9 L11 4 L3 12 Z M10 17 H17"),
            Map.entry("organize", "M3 4 H8 V9 H3 Z M12 4 H17 V9 H12 Z M3 12 H8 V17 H3 Z M12 12 H17 V17 H12 Z"),
            Map.entry("tree", "M4 3 V15 H10 M4 8 H10 M11 6 H17 V10 H11 Z M11 13 H17 V17 H11 Z"),
            Map.entry("duplicate", "M7 7 H17 V17 H7 Z M13 7 V3 H3 V13 H7"),
            Map.entry("archive", "M3 4 H17 V8 H3 Z M4 8 V17 H16 V8 M8 11 H12"),
            Map.entry("modules", "M10 2 L17 6 V14 L10 18 L3 14 V6 Z M3 6 L10 10 L17 6 M10 10 V18"),
            Map.entry("repo", "M6 3 V13 M6 13 A2 2 0 1 0 6 17 A2 2 0 1 0 6 13 Z M6 3 A2 2 0 1 0 6 7 M14 6 A2 2 0 1 0 14 10 A2 2 0 1 0 14 6 Z M14 10 C14 13 6 11 6 13"),
            Map.entry("disk", "M3 7 H17 V15 H3 Z M3 11 H17 M13 13 H15"),
            Map.entry("broom", "M13 2 L9 9 M7 9 H15 L16 17 H6 Z M9 12 V15 M12 12 V15"),
            Map.entry("market", "M3 8 L5 3 H15 L17 8 Z M4 8 V17 H16 V8 M8 17 V12 H12 V17"),
            Map.entry("activity", "M2 11 H6 L8 5 L12 15 L14 11 H18"),
            Map.entry("settings", "M3 5 H17 M3 10 H17 M3 15 H17 M7 3 V7 M13 8 V12 M8 13 V17"),
            Map.entry("file", "M5 2 H12 L16 6 V18 H5 Z M12 2 V6 H16"),
            Map.entry("folder", "M2 5 H8 L10 7 H18 V16 H2 Z"),
            Map.entry("menu", "M3 5 H17 M3 10 H17 M3 15 H17"),
            Map.entry("watch", "M1 10 C4 5 16 5 19 10 C16 15 4 15 1 10 Z M10 7.5 A2.5 2.5 0 1 0 10 12.5 A2.5 2.5 0 1 0 10 7.5 Z"),
            Map.entry("share", "M15 2 A2 2 0 1 0 15 6 A2 2 0 1 0 15 2 Z M5 8 A2 2 0 1 0 5 12 A2 2 0 1 0 5 8 Z M15 14 A2 2 0 1 0 15 18 A2 2 0 1 0 15 14 Z M13.3 5 L6.7 9 M6.7 11 L13.3 15"),
            Map.entry("ignore", "M10 3 A7 7 0 1 0 10 17 A7 7 0 1 0 10 3 Z M5 15 L15 5"),
            Map.entry("bell", "M5 15 V9 A5 5 0 0 1 15 9 V15 L16 16 H4 Z M8.5 18 H11.5"),
            Map.entry("theme", "M10 3 A7 7 0 1 0 10 17 A7 7 0 1 0 10 3 Z M10 3 V17 M12 4 V16 M14 5 V15"));

    private Icons() { }

    public static Node of(String name) {
        SVGPath path = new SVGPath();
        path.setContent(PATHS.getOrDefault(name, PATHS.get("modules")));
        path.getStyleClass().add("icon");
        // The Group keeps every icon on the same grid regardless of its bounds.
        SVGPath grid = new SVGPath();
        grid.setContent("M0 0 H20 V20 H0 Z");
        grid.setStyle("-fx-fill: transparent;");
        StackPane box = new StackPane(new Group(grid, path));
        box.getStyleClass().add("icon-box");
        return box;
    }
}
