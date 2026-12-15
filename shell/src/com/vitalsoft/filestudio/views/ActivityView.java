package com.vitalsoft.filestudio.views;

import com.vitalsoft.filestudio.application.AppContext;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.vitalsoft.filestudio.notifications.Notice;
import com.vitalsoft.filestudio.notifications.NotificationCenter;
import com.vitalsoft.filestudio.runtime.Job;
import com.vitalsoft.filestudio.runtime.JobListener;
import com.vitalsoft.filestudio.runtime.JobState;
import com.vitalsoft.filestudio.services.JobHistory;
import javafx.application.Platform;
import javafx.beans.property.ReadOnlyStringWrapper;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.control.TextArea;

import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/** Job history. */
public final class ActivityView {
    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

    private final AppContext context;
    private final TableView<JobHistory.Entry> table = new TableView<>();
    private final TextArea details = new TextArea();
    private final AtomicBoolean pending = new AtomicBoolean();
    private final Runnable listener = () -> {
        if (pending.compareAndSet(false, true)) {
            Platform.runLater(this::reload);
        }
    };

    public ActivityView(AppContext context) {
        this.context = context;
    }

    public Node build() {
        table.setId("job-history");
        table.getColumns().add(column("Module", e -> {
            var module = context.registry().module(e.moduleId());
            return module == null ? e.moduleId() : module.name();
        }, 200));
        table.getColumns().add(column("Status", JobHistory.Entry::status, 100));
        table.getColumns().add(column("Started", e -> time(e.startedAt()), 170));
        table.getColumns().add(column("Finished", e -> time(e.completedAt()), 170));
        table.setPrefHeight(280);
        table.setPlaceholder(Ui.label("No jobs yet.", "muted"));
        table.getSelectionModel().selectedItemProperty().addListener((o, a, entry) -> describe(entry));
        details.setEditable(false);
        details.setId("job-details");
        details.setWrapText(true);
        details.setPrefRowCount(9);
        Button clear = new Button("Clear history");
        clear.setOnAction(e -> context.history().clear());
        Button undo = new Button("Undo the selected job");
        undo.setId("undo-selected");
        undo.setDisable(true);
        table.getSelectionModel().selectedItemProperty().addListener((o, a, entry) ->
                undo.setDisable(undoRecord(entry) == null));
        undo.setOnAction(e -> undo(table.getSelectionModel().getSelectedItem()));
        javafx.scene.layout.HBox buttons = new javafx.scene.layout.HBox(undo, clear);
        buttons.getStyleClass().add("row");

        notices.setId("notification-history");
        notices.getColumns().add(column2("Time", r -> TIME.format(Instant.ofEpochMilli(r.at())), 170));
        notices.getColumns().add(column2("Kind", r -> r.category(), 90));
        notices.getColumns().add(column2("Level", r -> r.severity().toLowerCase(java.util.Locale.ROOT), 90));
        notices.getColumns().add(column2("Message", r -> r.title() + (r.body().isBlank() ? "" : " – " + r.body().replace('\n', ' ')), 560));
        notices.setPrefHeight(220);
        notices.setPlaceholder(Ui.label("No notifications yet.", "muted"));
        Button clearNotices = new Button("Clear notification history");
        clearNotices.setOnAction(e -> context.notifications().clearHistory());
        context.notifications().addListener(noticeListener);
        context.history().addListener(listener);
        reload();
        reloadNotices();
        return Ui.page("Activity / History", "Finished, cancelled and failed jobs, and every notification. Select a job for details.",
                table, details, buttons, Ui.label("Notifications", "section-title"), notices, clearNotices);
    }

    public void dispose() {
        context.history().removeListener(listener);
        context.notifications().removeListener(noticeListener);
    }

    private final TableView<NotificationCenter.Record> notices = new TableView<>();
    private final Runnable noticeListener = () -> Platform.runLater(this::reloadNotices);

    private void reloadNotices() {
        try {
            notices.getItems().setAll(context.notifications().history(500));
        } catch (SQLException e) {
            details.setText("Notifications could not be read: " + e.getMessage());
        }
    }

    /** The undo record of a finished job, or null when it cannot be undone (or already was). */
    private String undoRecord(JobHistory.Entry entry) {
        if (entry == null || entry.result() == null || !entry.status().equals("completed")) {
            return null;
        }
        try {
            JsonObject result = JsonParser.parseString(entry.result()).getAsJsonObject();
            if (!result.has("undo_journal")) {
                return null;
            }
            String file = result.get("undo_journal").getAsString();
            return java.nio.file.Files.isRegularFile(java.nio.file.Path.of(file)) ? file : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private void undo(JobHistory.Entry entry) {
        String journal = undoRecord(entry);
        var module = entry == null ? null : context.registry().descriptor(entry.moduleId());
        if (journal == null || module == null) {
            return;
        }
        JsonObject params = new JsonObject();
        params.addProperty("journal", journal);
        JsonObject options = new JsonObject();
        options.addProperty("action", "undo");
        params.add("options", options);
        try {
            context.jobs().start(module, params, new JobListener() {
                @Override
                public void stateChanged(Job job) {
                    if (!job.state().isFinished()) {
                        return;
                    }
                    context.notifications().post(job.state() == JobState.COMPLETED
                            ? Notice.of(Notice.JOBS, Notice.Severity.SUCCESS, "Undo finished", module.name()
                                    + ": " + job.summary().toString())
                            : Notice.of(Notice.JOBS, Notice.Severity.CRITICAL, "Undo did not finish", String.valueOf(job.error())));
                }
            });
        } catch (java.io.IOException e) {
            context.notifications().post(Notice.of(Notice.JOBS, Notice.Severity.CRITICAL, "Undo could not start", e.getMessage()));
        }
    }

    private static TableColumn<NotificationCenter.Record, String> column2(String title,
            Function<NotificationCenter.Record, String> value, int width) {
        TableColumn<NotificationCenter.Record, String> column = new TableColumn<>(title);
        column.setCellValueFactory(c -> new ReadOnlyStringWrapper(value.apply(c.getValue())));
        column.setPrefWidth(width);
        return column;
    }

    private void reload() {
        pending.set(false);
        JobHistory.Entry selected = table.getSelectionModel().getSelectedItem();
        try {
            table.getItems().setAll(context.history().latest(500));
        } catch (SQLException e) {
            details.setText("History could not be read: " + e.getMessage());
            return;
        }
        if (selected != null) {
            table.getItems().stream().filter(i -> i.id().equals(selected.id())).findFirst()
                    .ifPresent(table.getSelectionModel()::select);
        }
    }

    private void describe(JobHistory.Entry entry) {
        if (entry == null) {
            details.clear();
            return;
        }
        StringBuilder text = new StringBuilder();
        if (entry.error() != null) {
            text.append("Error: ").append(entry.error()).append('\n');
        }
        if (entry.result() != null) {
            text.append("Result: ").append(entry.result()).append('\n');
        }
        text.append("Settings: ").append(entry.input()).append('\n');
        try {
            context.history().events(entry.id()).forEach(line -> text.append(line).append('\n'));
        } catch (SQLException e) {
            text.append(e.getMessage());
        }
        details.setText(text.toString());
    }

    private static String time(String instant) {
        return instant == null ? "" : TIME.format(Instant.parse(instant));
    }

    private static TableColumn<JobHistory.Entry, String> column(String title,
                                                                Function<JobHistory.Entry, String> value, int width) {
        TableColumn<JobHistory.Entry, String> column = new TableColumn<>(title);
        column.setCellValueFactory(c -> new ReadOnlyStringWrapper(value.apply(c.getValue())));
        column.setPrefWidth(width);
        return column;
    }
}
