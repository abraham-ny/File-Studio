package com.vitalsoft.filestudio.onboarding;

import com.vitalsoft.filestudio.application.AppContext;
import com.vitalsoft.filestudio.services.ExpiryPolicy;
import com.vitalsoft.filestudio.services.UpdateService;
import com.vitalsoft.filestudio.views.Ui;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.stage.Modality;
import javafx.stage.Stage;
import javafx.stage.Window;

import java.io.IOException;
import java.nio.file.Path;
import java.util.function.Consumer;

/**
 * The window for the forced update check (see ExpiryPolicy). While it is open nothing else in FileStudio can be
 * used and it cannot be closed with the window's close button. It ends when the check finds the application up
 * to date; if an update exists the only ways forward are to download it or quit.
 */
public final class ExpiryGate {
    private final AppContext context;
    private final ExpiryPolicy policy;
    private final Window owner;
    private final Consumer<Scene> registerTheme;
    private final Consumer<Scene> unregisterTheme;
    private final Runnable quit;
    private Stage stage;

    public ExpiryGate(AppContext context, ExpiryPolicy policy, Window owner, Consumer<Scene> registerTheme,
                      Consumer<Scene> unregisterTheme, Runnable quit) {
        this.context = context;
        this.policy = policy;
        this.owner = owner;
        this.registerTheme = registerTheme;
        this.unregisterTheme = unregisterTheme;
        this.quit = quit;
    }

    public boolean isShowing() {
        return stage != null && stage.isShowing();
    }

    /** Shows the check if one is due and none is already on screen. Call on the FX thread. */
    public void showIfDue() {
        if (!isShowing() && policy.due()) {
            show();
        }
    }

    private void show() {
        Label title = Ui.label("Time to check for updates", "page-title");
        Label message = Ui.label("", "");
        message.setId("expiry-message");
        message.setWrapText(true);
        Label detail = Ui.label("", "muted");
        detail.setId("expiry-detail");
        detail.setWrapText(true);
        Button primary = new Button();
        primary.setId("expiry-primary");
        Button secondary = new Button();
        secondary.setId("expiry-secondary");
        HBox buttons = new HBox(8, primary, secondary);
        VBox root = new VBox(12, title, message, detail, buttons);
        root.setPadding(new Insets(20));
        root.getStyleClass().add("dialog-root");

        stage = new Stage();
        stage.initOwner(owner);
        stage.initModality(Modality.APPLICATION_MODAL);
        stage.setTitle("FileStudio update check");
        Scene scene = new Scene(root, 520, 280);
        registerTheme.accept(scene);
        stage.setScene(scene);
        stage.setOnCloseRequest(e -> e.consume()); // no way around the check
        stage.setOnHidden(e -> unregisterTheme.accept(scene));
        stage.show();
        runCheck(message, detail, primary, secondary);
    }

    private void runCheck(Label message, Label detail, Button primary, Button secondary) {
        message.setText("It has been three months since FileStudio was installed or last checked, so it needs to check "
                + "for a new version before you continue.");
        detail.setText("Checking...");
        primary.setVisible(false);
        secondary.setVisible(false);
        UpdateService service = context.updates();
        Thread t = new Thread(() -> {
            try {
                UpdateService.AppCheck c = service.appCheck();
                Platform.runLater(() -> checked(c, message, detail, primary, secondary));
            } catch (IOException | RuntimeException e) {
                Platform.runLater(() -> failed(e.getMessage(), message, detail, primary, secondary));
            }
        }, "expiry-check");
        t.setDaemon(true);
        t.start();
    }

    private void checked(UpdateService.AppCheck c, Label message, Label detail, Button primary, Button secondary) {
        if (!c.update()) {
            policy.recordCheck();
            stage.close();
            return;
        }
        message.setText("FileStudio " + c.available() + " is available (you have " + c.installed()
                + "). This version has to be updated before you can keep using it.");
        detail.setText(c.changelog().isBlank() ? "" : c.changelog());
        primary.setText("Download update");
        primary.setVisible(true);
        primary.setDisable(false);
        primary.setOnAction(e -> download(message, detail, primary));
        secondary.setText("Quit FileStudio");
        secondary.setVisible(true);
        secondary.setOnAction(e -> quit.run());
    }

    private void download(Label message, Label detail, Button primary) {
        primary.setDisable(true);
        detail.setText("Downloading and verifying...");
        Thread t = new Thread(() -> {
            try {
                UpdateService.Result r = context.updates().appDownload();
                Platform.runLater(() -> {
                    message.setText("The update was downloaded and verified. Close FileStudio and run the downloaded file to install it.");
                    detail.setText(Path.of(r.path()).toString());
                    primary.setVisible(false);
                });
            } catch (IOException | RuntimeException e) {
                Platform.runLater(() -> {
                    detail.setText("The download failed: " + e.getMessage());
                    primary.setDisable(false);
                });
            }
        }, "expiry-download");
        t.setDaemon(true);
        t.start();
    }

    private void failed(String why, Label message, Label detail, Button primary, Button secondary) {
        message.setText("The update check could not be completed.");
        detail.setText(why + "\nIf you are offline you can try again later; FileStudio will ask again after a day.");
        primary.setText("Try again");
        primary.setVisible(true);
        primary.setDisable(false);
        primary.setOnAction(e -> runCheck(message, detail, primary, secondary));
        secondary.setText("Try later");
        secondary.setVisible(true);
        secondary.setOnAction(e -> {
            policy.postpone();
            stage.close();
        });
    }
}
