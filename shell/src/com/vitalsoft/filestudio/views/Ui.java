package com.vitalsoft.filestudio.views;

import javafx.scene.Node;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.layout.VBox;

/** Small building blocks shared by pages. */
public final class Ui {
    private Ui() { }

    public static Label label(String text, String styleClass) {
        Label l = new Label(text);
        l.getStyleClass().add(styleClass);
        l.setWrapText(true);
        l.setMnemonicParsing(false);
        l.setMinHeight(javafx.scene.layout.Region.USE_PREF_SIZE);
        return l;
    }

    public static VBox card(Node... children) {
        VBox box = new VBox(children);
        box.getStyleClass().add("card");
        return box;
    }

    /** A scrolling page with a title and subtitle. */
    public static ScrollPane page(String title, String subtitle, Node... children) {
        VBox body = new VBox(label(title, "page-title"), label(subtitle, "muted"));
        body.getChildren().addAll(children);
        body.getStyleClass().add("page");
        ScrollPane scroll = new ScrollPane(body);
        scroll.setFitToWidth(true);
        scroll.getStyleClass().add("page-scroll");
        return scroll;
    }
}
