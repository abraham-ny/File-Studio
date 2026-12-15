package com.vitalsoft.filestudio.views;

import com.vitalsoft.filestudio.application.AppContext;
import com.vitalsoft.filestudio.notifications.Notice;
import com.vitalsoft.filestudio.services.Sizes;
import com.vitalsoft.filestudio.services.WatchManager;
import com.vitalsoft.filestudio.services.WatchStore;
import javafx.application.Platform;
import javafx.beans.property.ReadOnlyStringWrapper;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Spinner;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.control.TextArea;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.stage.Window;

import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/** The Watch List: which folders are monitored, what counts as large or sensitive, and the log of what was seen. */
public final class WatchListView {
    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());
    private static final String ALL = "All events";

    private final AppContext context;
    private final TableView<WatchStore.Entry> folders = new TableView<>();
    private final TableView<WatchStore.Event> log = new TableView<>();
    private final ComboBox<String> filter = new ComboBox<>();
    private final javafx.scene.control.Label status = Ui.label("", "muted");
    private final AtomicBoolean logPending = new AtomicBoolean();
    private final Runnable configListener = () -> Platform.runLater(this::reloadFolders);
    private final Runnable statusListener = () -> Platform.runLater(this::showStatus);
    private final Runnable eventListener = () -> {
        if (logPending.compareAndSet(false, true)) {
            Platform.runLater(this::reloadLog);
        }
    };

    public WatchListView(AppContext context) {
        this.context = context;
    }

    public Node build() {
        // Folders
        folders.setId("watch-folders");
        folders.getColumns().add(column(folders, "Folder", WatchStore.Entry::path, 420));
        folders.getColumns().add(column(folders, "Subfolders", e -> e.recursive() ? "Yes" : "No", 100));
        folders.getColumns().add(column(folders, "State", e -> e.enabled() ? "Watching" : "Paused", 100));
        folders.setPrefHeight(190);
        folders.setPlaceholder(Ui.label("No folders yet. Add one to start watching.", "muted"));
        Button add = new Button("Add folder…", Icons.of("folder"));
        add.setId("watch-add");
        add.setOnAction(e -> chooseFolder(add.getScene().getWindow()));
        Button remove = new Button("Remove");
        remove.setId("watch-remove");
        Button pause = new Button("Pause / resume");
        pause.setId("watch-pause");
        Button subfolders = new Button("Include subfolders: on / off");
        subfolders.setId("watch-recursive");
        for (Button b : List.of(remove, pause, subfolders)) {
            b.disableProperty().bind(folders.getSelectionModel().selectedItemProperty().isNull());
        }
        remove.setOnAction(e -> {
            WatchStore.Entry entry = folders.getSelectionModel().getSelectedItem();
            if (entry != null) {
                context.watch().removeEntry(entry.id());
            }
        });
        pause.setOnAction(e -> {
            WatchStore.Entry entry = folders.getSelectionModel().getSelectedItem();
            if (entry != null) {
                context.watch().updateEntry(entry.id(), entry.recursive(), !entry.enabled());
            }
        });
        subfolders.setOnAction(e -> {
            WatchStore.Entry entry = folders.getSelectionModel().getSelectedItem();
            if (entry != null) {
                context.watch().updateEntry(entry.id(), !entry.recursive(), entry.enabled());
            }
        });
        HBox folderButtons = new HBox(add, remove, pause, subfolders);
        folderButtons.getStyleClass().add("row");
        CheckBox master = new CheckBox("Watch these folders");
        master.setId("watch-master");
        master.setSelected(context.settings().getBoolean("watch.enabled"));
        master.setOnAction(e -> context.settings().set("watch.enabled", master.isSelected()));
        status.setId("watch-status");
        VBox foldersCard = Ui.card(Ui.label("Watched folders", "card-title"),
                Ui.label("FileStudio checks these folders every few seconds, even while you work in other tabs, and records "
                        + "what is created, changed or deleted. Files on the Ignore List are skipped.", "muted"),
                master, status, folders, folderButtons);

        // Alerts
        FlowPane checks = new FlowPane(
                check("watch.notifyLarge", "Alert for large files", "watch-notify-large"),
                check("watch.notifySensitive", "Alert for sensitive files", "watch-notify-sensitive"),
                check("watch.notifyBulk", "Alert for many changes at once", "watch-notify-bulk"),
                check("watch.notifyAll", "Alert for every change", "watch-notify-all"));
        checks.getStyleClass().add("quick-actions");
        Spinner<Integer> large = number("watch.largeMb", 1, 10_000_000, "watch-large-mb");
        Spinner<Integer> bulk = number("watch.bulkThreshold", 2, 100_000, "watch-bulk");
        Spinner<Integer> interval = number("watch.intervalSeconds", 1, 3600, "watch-interval");
        HBox numbers = new HBox(Ui.label("Large file from (MB)", "muted"), large,
                Ui.label("Many changes from", "muted"), bulk, Ui.label("Check every (seconds)", "muted"), interval);
        numbers.getStyleClass().add("row");
        TextArea sensitive = new TextArea(context.settings().get("watch.sensitive"));
        sensitive.setId("watch-sensitive");
        sensitive.setPrefRowCount(3);
        sensitive.setWrapText(true);
        Button saveSensitive = new Button("Save sensitive patterns");
        saveSensitive.setId("watch-save-sensitive");
        saveSensitive.setOnAction(e -> context.settings().set("watch.sensitive", sensitive.getText().replaceAll("\\s*\\n\\s*", ", ").trim()));
        Button reset = new Button("Reset to defaults");
        reset.setOnAction(e -> {
            context.settings().reset("watch.sensitive");
            sensitive.setText(context.settings().get("watch.sensitive"));
        });
        Button test = new Button("Send a test alert");
        test.setId("watch-test-alert");
        test.setOnAction(e -> context.notifications().post(Notice.of(Notice.WATCH, Notice.Severity.CRITICAL,
                "Sensitive file created", "id_rsa\n" + System.getProperty("user.home") + " (this is a test)")));
        VBox alertsCard = Ui.card(Ui.label("What counts as important", "card-title"), checks, numbers,
                Ui.label("Sensitive file names (comma separated, * and ? allowed, not case sensitive)", "muted"), sensitive,
                new HBox(saveSensitive, reset, test));
        ((HBox) alertsCard.getChildren().get(alertsCard.getChildren().size() - 1)).getStyleClass().add("row");

        // Log
        log.setId("watch-log");
        log.getColumns().add(column(log, "Time", e -> TIME.format(Instant.ofEpochMilli(e.at())), 160));
        log.getColumns().add(column(log, "Event", e -> describe(e.event()), 120));
        log.getColumns().add(column(log, "Flags", e -> e.flags().replace(",", ", "), 130));
        log.getColumns().add(column(log, "Size / count", e -> e.event().equals("bulk") ? String.valueOf(e.size())
                : e.event().equals("deleted") || e.event().startsWith("folder") ? "" : Sizes.human(e.size()), 110));
        log.getColumns().add(column(log, "Path", WatchStore.Event::path, 520));
        log.setPrefHeight(300);
        log.setPlaceholder(Ui.label("Nothing recorded yet.", "muted"));
        filter.getItems().addAll(ALL, "Large files", "Sensitive files", "Many changes");
        filter.setValue(ALL);
        filter.setId("watch-filter");
        filter.setOnAction(e -> reloadLog());
        Button clear = new Button("Clear log");
        clear.setId("watch-clear");
        clear.setOnAction(e -> context.watch().clearEvents());
        HBox logTools = new HBox(filter, clear);
        logTools.getStyleClass().add("row");
        VBox logCard = Ui.card(Ui.label("What was seen", "card-title"), logTools, log);

        context.watch().addConfigListener(configListener);
        context.watch().addEventListener(eventListener);
        context.watcher().addListener(statusListener);
        reloadFolders();
        reloadLog();
        showStatus();
        return Ui.page("Watch List", "Monitor folders and get an alert when something large or sensitive changes.",
                foldersCard, alertsCard, logCard);
    }

    public void dispose() {
        context.watch().removeConfigListener(configListener);
        context.watch().removeEventListener(eventListener);
        context.watcher().removeListener(statusListener);
    }

    private void chooseFolder(Window owner) {
        Pickers.folder(owner, "Watch a folder", "", context.settings()).ifPresent(path -> {
            try {
                context.watch().addEntry(path, true);
            } catch (IllegalArgumentException e) {
                status.setText(e.getMessage());
            }
        });
    }

    private void reloadFolders() {
        WatchStore.Entry selected = folders.getSelectionModel().getSelectedItem();
        folders.getItems().setAll(context.watch().entries());
        if (selected != null) {
            folders.getItems().stream().filter(e -> e.id().equals(selected.id())).findFirst()
                    .ifPresent(folders.getSelectionModel()::select);
        }
    }

    private void reloadLog() {
        logPending.set(false);
        String flag = switch (filter.getValue() == null ? ALL : filter.getValue()) {
            case "Large files" -> "large";
            case "Sensitive files" -> "sensitive";
            case "Many changes" -> "bulk";
            default -> null;
        };
        try {
            log.getItems().setAll(context.watch().events(1000, flag));
        } catch (SQLException e) {
            status.setText("The log could not be read: " + e.getMessage());
        }
    }

    private void showStatus() {
        WatchManager.Status s = context.watcher().status();
        status.setText(switch (s) {
            case RUNNING, IDLE, OFF, UNAVAILABLE, FAILED -> context.watcher().detail();
            case STOPPED -> "Not started yet.";
        });
    }

    private static String describe(String event) {
        return switch (event) {
            case "created" -> "Created";
            case "modified" -> "Changed";
            case "deleted" -> "Deleted";
            case "bulk" -> "Many changes";
            case "folder_missing" -> "Folder missing";
            case "folder_back" -> "Folder is back";
            default -> event;
        };
    }

    private CheckBox check(String key, String text, String id) {
        CheckBox box = new CheckBox(text);
        box.setId(id);
        box.setSelected(context.settings().getBoolean(key));
        box.setOnAction(e -> context.settings().set(key, box.isSelected()));
        return box;
    }

    private Spinner<Integer> number(String key, int min, int max, String id) {
        Spinner<Integer> spinner = new Spinner<>(min, max, context.settings().getInt(key, min, max));
        spinner.setEditable(true);
        spinner.setId(id);
        spinner.setPrefWidth(110);
        // Commit typed text when the field loses focus.
        spinner.focusedProperty().addListener((o, was, focused) -> {
            if (!focused) {
                try {
                    spinner.increment(0);
                } catch (RuntimeException ignored) {
                    spinner.getValueFactory().setValue(context.settings().getInt(key, min, max));
                }
            }
        });
        spinner.valueProperty().addListener((o, a, v) -> {
            if (v != null) {
                context.settings().set(key, String.valueOf(v));
            }
        });
        return spinner;
    }

    private static <T> TableColumn<T, String> column(TableView<T> table, String title, Function<T, String> value, int width) {
        TableColumn<T, String> column = new TableColumn<>(title);
        column.setCellValueFactory(c -> new ReadOnlyStringWrapper(value.apply(c.getValue())));
        column.setPrefWidth(width);
        return column;
    }
}
