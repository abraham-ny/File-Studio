package com.vitalsoft.filestudio.modules;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.vitalsoft.filestudio.application.AppContext;
import com.vitalsoft.filestudio.models.Category;
import com.vitalsoft.filestudio.models.TabState;
import com.vitalsoft.filestudio.notifications.Notice;
import com.vitalsoft.filestudio.notifications.Toasts;
import com.vitalsoft.filestudio.runtime.Job;
import com.vitalsoft.filestudio.runtime.JobListener;
import com.vitalsoft.filestudio.runtime.JobState;
import com.vitalsoft.filestudio.runtime.ModuleDescriptor;
import com.vitalsoft.filestudio.services.CategoryRules;
import com.vitalsoft.filestudio.views.Pickers;
import com.vitalsoft.filestudio.views.Ui;
import javafx.application.Platform;
import javafx.beans.property.ReadOnlyStringWrapper;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.collections.transformation.FilteredList;
import javafx.collections.transformation.SortedList;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.ListView;
import javafx.scene.control.ProgressBar;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.control.TextField;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.stage.FileChooser;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * The generic interface for an installed module. The template decides the input
 * area; the module's schema fills Runtime Additions. It knows no module by name.
 * Each instance has its own inputs, job and results.
 */
public final class ModuleView implements ModuleTab {
    private static final int MAX_ROWS = 20_000;
    private static final int MAX_PROBLEMS = 500;

    private final AppContext context;
    private final ModuleDescriptor module;
    private final String icon;
    private final Toasts toasts;
    private final Consumer<String> onFolderChosen;

    private final TextField primary = new TextField();
    private final TextField destination = new TextField();
    private final ListView<String> inputs = new ListView<>();
    private final DynamicForm form;
    private final Button start = new Button("Start");
    private final Button cancel = new Button("Cancel");
    private final ProgressBar progress = new ProgressBar(0);
    private final javafx.scene.control.Label status = Ui.label("Ready", "muted");
    private final javafx.scene.control.Label summary = Ui.label("No results yet.", "muted");
    private final ObservableList<JsonObject> rows = FXCollections.observableArrayList();
    private final FilteredList<JsonObject> filtered = new FilteredList<>(rows);
    private final TableView<JsonObject> table = new TableView<>();
    private final List<String> columns = new ArrayList<>();
    private final VBox findings = new VBox(8);
    private final ListView<String> problems = new ListView<>();
    private final VBox problemCard;
    private final Button openResult = new Button("Browse this tree");
    private final Button undoButton = new Button("Undo this job");
    private final TreeBrowser browser;
    private final TabPane modes;
    private final Node content;

    private final Queue<Runnable> events = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean drainScheduled = new AtomicBoolean();
    private Runnable titleChanged = () -> { };
    private Job job;
    private int droppedRows;
    private boolean disposed;

    public ModuleView(AppContext context, ModuleDescriptor module, String icon, String initialFolder,
                      Toasts toasts, Consumer<String> onFolderChosen) {
        this.context = context;
        this.module = module;
        this.icon = icon;
        this.toasts = toasts;
        this.onFolderChosen = onFolderChosen;
        this.form = new DynamicForm(module.ui(), context.settings(),
                context.moduleSettings().load(module.id(), module.ui().version()));

        VBox body = new VBox(12);
        body.getChildren().add(inputCard(initialFolder));
        if (!module.ui().controls().isEmpty()) {
            VBox additions = Ui.card(Ui.label("Runtime Additions", "card-title"), form);
            additions.setId("runtime-additions");
            body.getChildren().add(additions);
        }

        start.setId("start-job");
        start.setDefaultButton(false);
        start.setOnAction(e -> startJob());
        cancel.setId("cancel-job");
        cancel.setDisable(true);
        cancel.setOnAction(e -> {
            if (job != null) {
                job.cancel();
            }
        });
        progress.setId("job-progress");
        progress.setMaxWidth(Double.MAX_VALUE);
        HBox.setHgrow(progress, Priority.ALWAYS);
        status.setId("job-status");
        HBox actions = new HBox(start, cancel, progress);
        actions.getStyleClass().addAll("row", "job-actions");
        VBox actionBar = new VBox(6, actions, status);
        actionBar.getStyleClass().add("action-bar");

        summary.setId("job-summary");
        openResult.setId("browse-result");
        showNode(openResult, false);
        undoButton.setId("undo-job");
        showNode(undoButton, false);
        TextField filter = new TextField();
        filter.setPromptText("Filter results");
        filter.textProperty().addListener((o, a, text) -> {
            String needle = text.toLowerCase(Locale.ROOT);
            filtered.setPredicate(row -> needle.isEmpty()
                    || columns.stream().anyMatch(c -> Results.cell(row.get(c)).toLowerCase(Locale.ROOT).contains(needle)));
        });
        Button export = new Button("Export CSV…");
        export.setOnAction(e -> exportCsv());
        SortedList<JsonObject> sorted = new SortedList<>(filtered);
        sorted.comparatorProperty().bind(table.comparatorProperty());
        table.setItems(sorted);
        table.setId("job-table");
        table.setPrefHeight(240);
        HBox tools = new HBox(filter, export);
        tools.getStyleClass().add("row");
        findings.getChildren().addAll(tools, table);
        showNode(findings, false);
        body.getChildren().add(Ui.card(Ui.label("Results", "card-title"), summary, openResult, undoButton, findings));

        problems.setId("job-problems");
        problems.setPrefHeight(120);
        problemCard = Ui.card(Ui.label("Warnings and errors", "card-title"), problems);
        showNode(problemCard, false);
        body.getChildren().add(problemCard);

        body.getStyleClass().add("module-body");
        BorderPane run = new BorderPane(Ui.page(module.name(), module.description(), body));
        run.setBottom(actionBar);

        if (module.capabilities().contains("tree-browse")) {
            browser = new TreeBrowser(context.settings(), toasts);
            Tab runTab = new Tab("Capture", run);
            Tab browseTab = new Tab("Browse", browser);
            modes = new TabPane(runTab, browseTab);
            modes.setId("module-modes");
            modes.setTabClosingPolicy(TabPane.TabClosingPolicy.UNAVAILABLE);
            content = modes;
        } else {
            browser = null;
            modes = null;
            content = run;
        }
    }

    private Node inputCard(String initialFolder) {
        VBox card = Ui.card(Ui.label("Input", "card-title"));
        switch (module.template()) {
            case "scanner" -> card.getChildren().add(pathRow("Folder to scan", primary, "module-folder", true));
            case "organizer" -> {
                card.getChildren().add(pathRow("Source folder", primary, "module-folder", true));
                card.getChildren().add(pathRow("Destination folder", destination, "module-destination", true));
                card.getChildren().add(Ui.label("Categories come from Settings, Organizer.", "muted"));
                destination.setText(context.settings().get("organizer.destinationDir"));
            }
            case "archive-manager" -> {
                card.getChildren().add(pathRow("Archive file (to create: where to save it)", primary, "module-folder", false));
                card.getChildren().add(pathRow("Folder (extract into it, or pack it)", destination, "module-destination", true));
            }
            case "file-processor" -> {
                inputs.setId("module-inputs");
                inputs.setPrefHeight(130);
                Button files = new Button("Add files…");
                files.setOnAction(e -> {
                    List<File> chosen = new FileChooser().showOpenMultipleDialog(files.getScene().getWindow());
                    if (chosen != null) {
                        chosen.forEach(f -> addInput(f.getAbsolutePath()));
                    }
                });
                Button folder = new Button("Add folder…");
                folder.setOnAction(e -> Pickers.folder(folder.getScene().getWindow(), "Add folder", "",
                        context.settings()).ifPresent(this::addInput));
                Button remove = new Button("Remove");
                remove.setOnAction(e -> inputs.getItems().removeAll(
                        List.copyOf(inputs.getSelectionModel().getSelectedItems())));
                Button clear = new Button("Clear");
                clear.setOnAction(e -> inputs.getItems().clear());
                inputs.getSelectionModel().setSelectionMode(javafx.scene.control.SelectionMode.MULTIPLE);
                HBox buttons = new HBox(files, folder, remove, clear);
                buttons.getStyleClass().add("row");
                card.getChildren().addAll(inputs, buttons,
                        pathRow("Destination (optional)", destination, "module-destination", true));
                if (!initialFolder.isBlank()) {
                    addInput(initialFolder);
                }
            }
            default -> card.getChildren().add(Ui.label("This tool needs no file input.", "muted"));
        }
        if (module.template().equals("scanner") || module.template().equals("organizer")) {
            String fallback = module.template().equals("organizer") ? context.settings().get("organizer.sourceDir") : "";
            primary.setText(initialFolder.isBlank() ? fallback : initialFolder);
        }
        return card;
    }

    private Node pathRow(String label, TextField field, String id, boolean directory) {
        field.setId(id);
        field.setPromptText("Not selected");
        HBox.setHgrow(field, Priority.ALWAYS);
        Button choose = new Button("Choose…");
        choose.setOnAction(e -> {
            if (directory) {
                Pickers.folder(choose.getScene().getWindow(), label, field.getText(), context.settings())
                        .ifPresent(path -> {
                            field.setText(path);
                            onFolderChosen.accept(path);
                            titleChanged.run();
                        });
            } else {
                File file = new FileChooser().showOpenDialog(choose.getScene().getWindow());
                if (file != null) {
                    field.setText(file.getAbsolutePath());
                    titleChanged.run();
                }
            }
        });
        HBox row = new HBox(field, choose);
        row.getStyleClass().add("row");
        return new VBox(4, Ui.label(label, "muted"), row);
    }

    private void addInput(String path) {
        if (!inputs.getItems().contains(path)) {
            inputs.getItems().add(path);
        }
    }

    /** Builds the job parameters for this template. */
    private JsonObject parameters() {
        JsonObject params = new JsonObject();
        switch (module.template()) {
            case "scanner" -> params.addProperty("root", existing(primary, "Choose a folder to scan.", true));
            case "organizer" -> {
                params.addProperty("source", existing(primary, "Choose a source folder.", true));
                params.addProperty("destination", existing(destination, "Choose a destination folder.", true));
                List<Category> categories = context.presets().organizerCategories();
                if (context.settings().isOverridden("organizer.categories")) {
                    categories = CategoryRules.fromJson(context.settings().get("organizer.categories"));
                }
                params.add("categories", JsonParser.parseString(CategoryRules.toJson(categories)));
            }
            case "archive-manager" -> {
                // The worker checks the archive: when creating one it does not exist yet.
                String archive = primary.getText().trim();
                if (archive.isEmpty() || !new File(archive).isAbsolute()) {
                    throw new IllegalArgumentException("Enter the full path of the archive.");
                }
                params.addProperty("archive", archive);
                params.addProperty("destination", destination.getText().trim());
            }
            case "file-processor" -> {
                if (inputs.getItems().isEmpty()) {
                    throw new IllegalArgumentException("Add at least one file or folder.");
                }
                JsonArray list = new JsonArray();
                inputs.getItems().forEach(list::add);
                params.add("inputs", list);
                params.addProperty("destination", destination.getText().trim());
            }
            default -> { }
        }
        params.add("options", form.collect());
        addCommon(params);
        return params;
    }

    /** What every worker may use: the Ignore List and the places for undo records and quarantined files. */
    private void addCommon(JsonObject params) {
        JsonArray ignore = new JsonArray();
        context.watch().activePatterns().forEach(ignore::add);
        params.add("ignore", ignore);
        params.addProperty("journal_dir", context.journalDir().toString());
        params.addProperty("quarantine_dir", context.quarantineDir().toString());
    }

    private static String existing(TextField field, String message, boolean directory) {
        String path = field.getText().trim();
        File file = new File(path);
        if (path.isEmpty() || (directory ? !file.isDirectory() : !file.isFile())) {
            throw new IllegalArgumentException(message);
        }
        return file.getAbsolutePath();
    }

    public void startJob() {
        if (hasActiveJob()) {
            return;
        }
        JsonObject params;
        try {
            params = parameters();
        } catch (IllegalArgumentException e) {
            status.setText(e.getMessage());
            toasts.show(Toasts.Severity.ERROR, e.getMessage());
            return;
        }
        context.moduleSettings().save(module.id(), module.ui().version(), form.snapshot());
        launch(params);
    }

    /** Reverses a finished job from its undo record. */
    public void undo(String journal) {
        if (hasActiveJob()) {
            return;
        }
        JsonObject params = new JsonObject();
        params.addProperty("journal", journal);
        JsonObject options = new JsonObject();
        options.addProperty("action", "undo");
        params.add("options", options);
        addCommon(params);
        launch(params);
    }

    private void launch(JsonObject params) {
        events.clear();
        showNode(undoButton, false);
        rows.clear();
        columns.clear();
        table.getColumns().clear();
        problems.getItems().clear();
        droppedRows = 0;
        showNode(findings, false);
        showNode(problemCard, false);
        showNode(openResult, false);
        summary.setText("Working…");
        try {
            job = context.jobs().start(module, params, new JobListener() {
                @Override
                public void message(Job source, String type, JsonObject message) {
                    post(() -> onMessage(source, type, message));
                }

                @Override
                public void stateChanged(Job source) {
                    post(() -> onState(source));
                }
            });
        } catch (IOException e) {
            status.setText("Could not start: " + e.getMessage());
            summary.setText("No results.");
            toasts.show(Toasts.Severity.ERROR, module.name() + " could not start: " + e.getMessage());
            return;
        }
        start.setDisable(true);
        cancel.setDisable(false);
        progress.setProgress(ProgressBar.INDETERMINATE_PROGRESS);
        status.setText("Starting…");
    }

    /** Batches runtime-thread events so a chatty worker cannot flood the UI queue. */
    private void post(Runnable event) {
        events.add(event);
        if (drainScheduled.compareAndSet(false, true)) {
            Platform.runLater(this::drain);
        }
    }

    private void drain() {
        drainScheduled.set(false);
        for (int i = 0; i < 2000; i++) {
            Runnable event = events.poll();
            if (event == null) {
                return;
            }
            if (!disposed) {
                event.run();
            }
        }
        if (drainScheduled.compareAndSet(false, true)) {
            Platform.runLater(this::drain);
        }
    }

    private void onMessage(Job source, String type, JsonObject message) {
        if (source != job) {
            return;
        }
        switch (type) {
            case "progress" -> {
                if (message.has("percent") && !message.get("percent").isJsonNull()) {
                    progress.setProgress(message.get("percent").getAsDouble() / 100);
                } else {
                    progress.setProgress(ProgressBar.INDETERMINATE_PROGRESS);
                }
                if (job.state() == JobState.RUNNING) {
                    status.setText(Results.cell(message.get("message")));
                }
            }
            case "message" -> status.setText(Results.cell(message.get("message")));
            case "item" -> {
                if (message.has("data") && message.get("data").isJsonObject()) {
                    addRow(message.getAsJsonObject("data"));
                }
            }
            default -> {
                if (problems.getItems().size() < MAX_PROBLEMS) {
                    String path = Results.cell(message.get("path"));
                    problems.getItems().add((path.isEmpty() ? "" : path + ": ") + Results.cell(message.get("message")));
                    showNode(problemCard, true);
                }
            }
        }
    }

    private void addRow(JsonObject row) {
        if (rows.size() >= MAX_ROWS) {
            droppedRows++;
            return;
        }
        if (columns.isEmpty()) {
            row.keySet().stream().limit(12).forEach(key -> {
                columns.add(key);
                TableColumn<JsonObject, String> column = new TableColumn<>(key);
                column.setCellValueFactory(c -> new ReadOnlyStringWrapper(Results.cell(c.getValue().get(key))));
                column.setComparator(ModuleView::compareCells);
                column.setPrefWidth(160);
                table.getColumns().add(column);
            });
            showNode(findings, true);
        }
        rows.add(row);
    }

    private static int compareCells(String a, String b) {
        if (a.matches("-?\\d{1,18}") && b.matches("-?\\d{1,18}")) {
            return Long.compare(Long.parseLong(a), Long.parseLong(b));
        }
        return a.compareToIgnoreCase(b);
    }

    private void onState(Job source) {
        if (source != job) {
            return;
        }
        JobState state = source.state();
        if (state == JobState.CANCEL_REQUESTED) {
            status.setText("Cancelling…");
            cancel.setDisable(true);
            return;
        }
        if (!state.isFinished()) {
            return;
        }
        start.setDisable(false);
        cancel.setDisable(true);
        progress.setProgress(state == JobState.COMPLETED ? 1 : 0);
        switch (state) {
            case COMPLETED -> {
                status.setText("Completed");
                showSummary(source.summary());
                notifyCompleted(source.summary());
                context.cleanup().noteManualRun(module.id(), source.summary());
            }
            case CANCELLED -> {
                status.setText(source.forced() ? "Cancelled (the worker had to be ended)" : "Cancelled");
                summary.setText("The job was cancelled.");
            }
            default -> {
                status.setText("Failed: " + source.error());
                summary.setText("The job failed.");
                context.notifications().post(Notice.of(Notice.JOBS, Notice.Severity.CRITICAL,
                        module.name() + " failed", String.valueOf(source.error())).about(module.id(), source.id()));
            }
        }
    }

    private void notifyCompleted(JsonObject result) {
        // A worker can say in one sentence what happened; that reads better than a list of values.
        if (result.has("notice") && result.get("notice").isJsonPrimitive()) {
            context.notifications().post(Notice.of(Notice.JOBS, Notice.Severity.SUCCESS, module.name() + " finished",
                    result.get("notice").getAsString()).about(module.id(), ""));
            return;
        }
        StringBuilder text = new StringBuilder();
        int shown = 0;
        for (var e : result.entrySet()) {
            if (e.getValue().isJsonPrimitive() && !e.getKey().equals("undo_journal") && !e.getKey().endsWith("_file")
                    && shown++ < 4) {
                text.append(text.length() > 0 ? ", " : "").append(e.getKey().replace('_', ' ')).append(' ')
                        .append(Results.cell(e.getValue()));
            }
        }
        context.notifications().post(Notice.of(Notice.JOBS, Notice.Severity.SUCCESS, module.name() + " finished",
                text.toString()).about(module.id(), ""));
    }

    private void showSummary(JsonObject result) {
        StringBuilder text = new StringBuilder();
        if (result.has("notice") && result.get("notice").isJsonPrimitive()) {
            text.append(result.get("notice").getAsString()).append("\n\n");
        }
        result.entrySet().stream().filter(e -> !e.getKey().equals("notice")).forEach(e -> text.append(e.getKey().replace('_', ' '))
                .append(": ").append(Results.cell(e.getValue())).append('\n'));
        if (droppedRows > 0) {
            text.append(droppedRows).append(" further rows are not shown.\n");
        }
        summary.setText(text.length() == 0 ? "Done." : text.toString().trim());
        if (result.has("undo_journal")) {
            String journal = result.get("undo_journal").getAsString();
            undoButton.setOnAction(e -> undo(journal));
            showNode(undoButton, true);
        }
        if (browser != null && result.has("output_file")) {
            Path file = Path.of(result.get("output_file").getAsString());
            openResult.setOnAction(e -> {
                modes.getSelectionModel().select(1);
                browser.load(file);
            });
            showNode(openResult, true);
        }
    }

    private void exportCsv() {
        FileChooser chooser = new FileChooser();
        chooser.setInitialFileName(module.id() + "-results.csv");
        File file = chooser.showSaveDialog(table.getScene().getWindow());
        if (file == null) {
            return;
        }
        try {
            Files.writeString(file.toPath(), Results.csv(columns, List.copyOf(table.getItems())), StandardCharsets.UTF_8);
            toasts.show(Toasts.Severity.INFO, "Exported to " + file);
        } catch (IOException e) {
            toasts.show(Toasts.Severity.ERROR, "Could not export: " + e.getMessage());
        }
    }

    private static void showNode(Node node, boolean visible) {
        node.setVisible(visible);
        node.setManaged(visible);
    }

    /** Lets the tab header follow the chosen folder. */
    public void onTitleChanged(Runnable listener) {
        titleChanged = listener;
        primary.textProperty().addListener((o, a, b) -> listener.run());
    }

    @Override
    public String folder() {
        if (module.template().equals("file-processor")) {
            return inputs.getItems().stream().filter(p -> new File(p).isDirectory()).findFirst().orElse("");
        }
        return module.template().equals("archive-manager") ? "" : primary.getText();
    }

    @Override
    public String title() {
        String path = folder();
        // File, not Path: a half-typed path must not throw.
        String name = path.isBlank() ? "" : new File(path).getName();
        return name.isEmpty() ? module.name() : module.name() + " – " + name;
    }

    @Override
    public String icon() { return icon; }

    @Override
    public Node content() { return content; }

    @Override
    public TabState state(boolean selected) {
        return new TabState("module", module.id(), folder(), selected);
    }

    @Override
    public boolean hasActiveJob() {
        return job != null && !job.state().isFinished();
    }

    @Override
    public void dispose() {
        disposed = true;
        if (job != null) {
            job.cancel();
        }
    }
}
