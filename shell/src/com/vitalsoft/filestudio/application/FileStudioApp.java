package com.vitalsoft.filestudio.application;

import com.vitalsoft.filestudio.notifications.Notice;
import com.vitalsoft.filestudio.views.MainWindow;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.scene.control.Alert;
import javafx.stage.Stage;

import java.nio.file.Path;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class FileStudioApp extends Application {
    public static final String VERSION = BuildInfo.VERSION;

    private static final Logger LOG = Logger.getLogger(FileStudioApp.class.getName());

    private AppContext context;
    private MainWindow window;
    private SingleInstance instance;
    private BackgroundMode background;

    @Override
    public void start(Stage stage) {
        Path dataDir = AppPaths.dataDir();
        Logging.start(dataDir);
        try {
            instance = SingleInstance.acquire(dataDir);
            if (instance == null) {
                // Another copy (possibly hidden in the tray) owns the data folder: ask it to show itself.
                SingleInstance.requestShow(dataDir);
                Platform.exit();
                return;
            }
            context = AppContext.open(dataDir);
            Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
            AppContext opened = context;
            Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
                opened.telemetry().crash(error); // the class name only; a no-op unless statistics are on
                if (previous != null) {
                    previous.uncaughtException(thread, error);
                }
            });
            context.telemetry().start();
            window = new MainWindow(context, stage);
            background = new BackgroundMode(context.settings(), window::bringForward, Platform::exit,
                    () -> context.notifications().post(Notice.of(Notice.SYSTEM, Notice.Severity.INFO,
                            "FileStudio is still running",
                            "It keeps watching your folders and running scheduled cleanups from the system tray. "
                                    + "Use the tray icon to open or quit it. You can change this under Settings.")));
            window.setBackground(background);
            boolean trayOn = context.settings().getBoolean(BackgroundMode.ENABLED) && background.install();
            // A login start stays hidden, but only if something can bring the window back.
            boolean hidden = trayOn && BackgroundMode.isBackgroundStart(getParameters().getRaw());
            instance.onShowRequest(dataDir, () -> Platform.runLater(window::bringForward));
            if (!hidden) {
                window.show();
            }
            context.watcher().start();
            context.cleanup().start();
            context.reminders().start();
            context.storage().start();
            context.updates().startAutoCheck();
            if (!hidden) {
                window.expiryGate().showIfDue(); // the forced three-month update check, if it is due
                if (!window.expiryGate().isShowing()) {
                    window.onboarding().startupFlow();
                }
            }
        } catch (Exception e) {
            LOG.log(Level.SEVERE, "Startup failed", e);
            Alert alert = new Alert(Alert.AlertType.ERROR);
            alert.setHeaderText("FileStudio could not start");
            alert.setContentText(e.getMessage() + "\n\nData folder: " + dataDir);
            alert.showAndWait();
            Platform.exit();
        }
    }

    @Override
    public void stop() {
        if (window != null) {
            window.saveState();
        }
        if (background != null) {
            background.close();
        }
        if (context != null) {
            context.close();
        }
        if (instance != null) {
            instance.close();
        }
        Logging.stop();
    }
}
