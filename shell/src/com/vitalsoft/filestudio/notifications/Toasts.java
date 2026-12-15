package com.vitalsoft.filestudio.notifications;

import javafx.animation.FadeTransition;
import javafx.animation.PauseTransition;
import javafx.animation.SequentialTransition;
import javafx.geometry.Pos;
import javafx.scene.control.Label;
import javafx.scene.layout.VBox;
import javafx.util.Duration;

import java.util.function.BooleanSupplier;

/** Short in-app messages, bottom right. Native notifications arrive in Phase 8. */
public final class Toasts extends VBox {
    public enum Severity { INFO, WARNING, ERROR }

    private final BooleanSupplier animate;

    public Toasts(BooleanSupplier animate) {
        this.animate = animate;
        getStyleClass().add("toasts");
        setAlignment(Pos.BOTTOM_RIGHT);
        setPickOnBounds(false);
    }

    public void show(Severity severity, String message) {
        Label toast = new Label(message);
        toast.setWrapText(true);
        toast.setMaxWidth(380);
        toast.getStyleClass().addAll("toast", "toast-" + severity.name().toLowerCase(java.util.Locale.ROOT));
        toast.setOnMouseClicked(e -> getChildren().remove(toast));
        while (getChildren().size() >= 4) {
            getChildren().remove(0);
        }
        getChildren().add(toast);

        PauseTransition stay = new PauseTransition(Duration.seconds(severity == Severity.ERROR ? 8 : 4));
        FadeTransition fade = new FadeTransition(Duration.millis(animate.getAsBoolean() ? 300 : 1), toast);
        fade.setToValue(0);
        SequentialTransition life = new SequentialTransition(stay, fade);
        life.setOnFinished(e -> getChildren().remove(toast));
        life.play();
    }
}
