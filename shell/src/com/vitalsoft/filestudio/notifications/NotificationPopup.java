package com.vitalsoft.filestudio.notifications;

import com.vitalsoft.filestudio.views.Icons;
import javafx.animation.KeyFrame;
import javafx.animation.KeyValue;
import javafx.animation.Timeline;
import javafx.beans.property.DoubleProperty;
import javafx.beans.property.SimpleDoubleProperty;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.geometry.Rectangle2D;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.stage.Stage;
import javafx.stage.StageStyle;
import javafx.util.Duration;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * One borderless, transparent window in the style of a security product's alert: a severity stripe and icon,
 * a title and message, action buttons and a thin bar that counts down. It pauses while the pointer is over it.
 */
public final class NotificationPopup {
    public static final double WIDTH = 380;

    private final Stage stage = new Stage(StageStyle.TRANSPARENT);
    private final VBox card = new VBox();
    private final Notice notice;
    private final Timeline countdown;
    private final Region bar = new Region();
    private final Runnable onClosed;
    private boolean closed;

    public NotificationPopup(Notice notice, int seconds, boolean animate, Runnable onClosed) {
        this.notice = notice;
        this.onClosed = onClosed;
        String severity = notice.severity().name().toLowerCase(Locale.ROOT);

        Label brand = new Label("FileStudio  ·  " + LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm")));
        brand.getStyleClass().add("popup-brand");
        Button close = new Button("✕");
        close.getStyleClass().add("popup-close");
        close.setAccessibleText("Dismiss notification");
        close.setFocusTraversable(false);
        close.setOnAction(e -> dismiss());
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        HBox head = new HBox(brand, spacer, close);
        head.setAlignment(Pos.CENTER_LEFT);

        Label title = new Label(notice.title());
        title.getStyleClass().add("popup-title");
        title.setWrapText(true);
        title.setMnemonicParsing(false);
        VBox text = new VBox(4, title);
        if (!notice.body().isBlank()) {
            Label body = new Label(notice.body());
            body.getStyleClass().add("popup-body");
            body.setWrapText(true);
            body.setMnemonicParsing(false);
            body.setMaxHeight(96);
            text.getChildren().add(body);
        }
        Label badge = new Label(badgeFor(notice.severity()));
        badge.getStyleClass().addAll("popup-badge", "popup-badge-" + severity);
        badge.setMinSize(40, 40);
        badge.setMaxSize(40, 40);
        badge.setAlignment(Pos.CENTER);
        HBox.setHgrow(text, Priority.ALWAYS);
        HBox row = new HBox(12, badge, text);
        row.setAlignment(Pos.TOP_LEFT);

        card.getChildren().addAll(head, row);
        if (!notice.actions().isEmpty()) {
            HBox actions = new HBox(8);
            actions.setAlignment(Pos.CENTER_RIGHT);
            for (Notice.Action a : notice.actions()) {
                Button b = new Button(a.label());
                b.getStyleClass().add("popup-action");
                b.setMnemonicParsing(false);
                b.setFocusTraversable(false);
                b.setOnAction(e -> {
                    dismiss();
                    a.run().run();
                });
                actions.getChildren().add(b);
            }
            card.getChildren().add(actions);
        }
        bar.getStyleClass().addAll("popup-bar", "popup-bar-" + severity);
        bar.setMaxHeight(3);
        bar.setMinHeight(3);
        bar.setPrefWidth(WIDTH - 24);
        bar.setMaxWidth(WIDTH - 24);
        card.getChildren().add(bar);
        VBox.setMargin(bar, new Insets(2, 0, 0, 0));
        card.getStyleClass().addAll("popup-card", "popup-" + severity);
        card.setPrefWidth(WIDTH - 24);
        card.setMaxWidth(WIDTH - 24);

        // The shadow needs room, so the transparent window is a little larger than the card.
        StackPane root = new StackPane(card);
        root.getStyleClass().add("popup-root");
        root.setPadding(new Insets(12));
        Scene scene = new Scene(root);
        scene.setFill(Color.TRANSPARENT);
        stage.setScene(scene);
        stage.setAlwaysOnTop(true);
        stage.setTitle("FileStudio notification");

        countdown = new Timeline(new KeyFrame(Duration.ZERO, new KeyValue(bar.scaleXProperty(), 1.0)),
                new KeyFrame(Duration.seconds(seconds), new KeyValue(bar.scaleXProperty(), 0.0)));
        countdown.setOnFinished(e -> dismiss());
        card.setOnMouseEntered(e -> countdown.pause());
        card.setOnMouseExited(e -> {
            if (!closed) {
                countdown.play();
            }
        });
        this.animate = animate;
    }

    private final boolean animate;

    private static String badgeFor(Notice.Severity severity) {
        return switch (severity) {
            case INFO -> "i";
            case SUCCESS -> "✓";
            case WARNING -> "!";
            case CRITICAL -> "‼";
        };
    }

    /** Registers the theme on the popup's scene. */
    public void themed(java.util.function.Consumer<Scene> theme) {
        theme.accept(stage.getScene());
    }

    public Stage stage() { return stage; }

    public Notice notice() { return notice; }

    /** Shows the popup with {@code stacked} pixels of other popups between it and the screen edge. */
    public void show(Rectangle2D screen, PopupLayout.Corner corner, double stacked) {
        stage.setOpacity(0);
        stage.setX(screen.getMaxX()); // out of sight until its size is known
        stage.setY(screen.getMaxY());
        stage.show();
        stage.sizeToScene();
        double[] spot = PopupLayout.position(screen, corner, stage.getWidth(), stage.getHeight(), stacked);
        stage.setY(spot[1]);
        if (animate) {
            double from = PopupLayout.slideStart(screen, corner, stage.getWidth(), spot[0]);
            stage.setX(from);
            // Stage x and y are read-only properties, so a helper property drives them.
            DoubleProperty x = new SimpleDoubleProperty(from);
            x.addListener((o, a, v) -> stage.setX(v.doubleValue()));
            new Timeline(new KeyFrame(Duration.millis(220),
                    new KeyValue(x, spot[0]), new KeyValue(stage.opacityProperty(), 1))).play();
        } else {
            stage.setX(spot[0]);
            stage.setOpacity(1);
        }
        countdown.playFromStart();
    }

    /** Moves the popup to a new place in the stack (after another one closed). */
    public void moveTo(double y) {
        if (animate && stage.isShowing()) {
            DoubleProperty py = new SimpleDoubleProperty(stage.getY());
            py.addListener((o, a, v) -> stage.setY(v.doubleValue()));
            new Timeline(new KeyFrame(Duration.millis(160), new KeyValue(py, y))).play();
        } else {
            stage.setY(y);
        }
    }

    public void dismiss() {
        if (closed) {
            return;
        }
        closed = true;
        countdown.stop();
        if (animate && stage.isShowing()) {
            Timeline out = new Timeline(new KeyFrame(Duration.millis(180), new KeyValue(stage.opacityProperty(), 0)));
            out.setOnFinished(e -> finish());
            out.play();
        } else {
            finish();
        }
    }

    private void finish() {
        stage.hide();
        onClosed.run();
    }

    public boolean closed() { return closed; }
}
