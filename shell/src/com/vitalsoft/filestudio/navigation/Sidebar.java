package com.vitalsoft.filestudio.navigation;

import com.vitalsoft.filestudio.views.Icons;
import javafx.scene.control.Button;
import javafx.scene.control.ContentDisplay;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;

import java.util.EnumMap;
import java.util.Map;
import java.util.function.Consumer;

public final class Sidebar extends VBox {
    private final Map<Page, Button> buttons = new EnumMap<>(Page.class);

    public Sidebar(Consumer<Page> onSelect) {
        getStyleClass().add("sidebar");
        for (Page page : Page.values()) {
            if (!page.inSidebar()) {
                continue;
            }
            Button b = new Button(page.title(), Icons.of(page.icon()));
            b.getStyleClass().add("nav-button");
            b.setMaxWidth(Double.MAX_VALUE);
            b.setMnemonicParsing(false);
            b.setOnAction(e -> onSelect.accept(page));
            buttons.put(page, b);
            if (page == Page.INSTALLED) {
                Region gap = new Region();
                VBox.setVgrow(gap, Priority.ALWAYS);
                getChildren().add(gap);
            }
            getChildren().add(b);
        }
    }

    public void select(Page page) {
        buttons.forEach((p, b) -> {
            b.getStyleClass().remove("selected");
            if (p == page) {
                b.getStyleClass().add("selected");
            }
        });
    }

    public void setCollapsed(boolean collapsed) {
        getStyleClass().remove("collapsed");
        if (collapsed) {
            getStyleClass().add("collapsed");
        }
        buttons.forEach((page, b) -> {
            b.setContentDisplay(collapsed ? ContentDisplay.GRAPHIC_ONLY : ContentDisplay.LEFT);
            b.setTooltip(collapsed ? new Tooltip(page.title()) : null);
        });
    }

    public Button button(Page page) {
        return buttons.get(page);
    }
}
