package com.vitalsoft.filestudio.views;

import com.vitalsoft.filestudio.application.AppContext;
import com.vitalsoft.filestudio.services.IgnoreMatcher;
import com.vitalsoft.filestudio.services.WatchStore;
import javafx.application.Platform;
import javafx.beans.property.ReadOnlyStringWrapper;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.control.TextField;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.stage.Window;

import java.util.List;
import java.util.function.Function;

/** The Ignore List: names and folders that the watcher and every tool leave alone. */
public final class IgnoreListView {
    private static final List<String[]> COMMON = List.of(
            new String[] {"node_modules", "JavaScript packages"}, new String[] {".git", "Git data"},
            new String[] {"*.tmp", "Temporary files"}, new String[] {"Thumbs.db", "Windows thumbnails"},
            new String[] {".DS_Store", "macOS folder settings"}, new String[] {"desktop.ini", "Windows folder settings"},
            new String[] {"*.log", "Log files"}, new String[] {"__pycache__", "Python caches"});

    private final AppContext context;
    private final TableView<WatchStore.Rule> table = new TableView<>();
    private final javafx.scene.control.Label message = Ui.label("", "muted");
    private final TextField pattern = new TextField();
    private final TextField note = new TextField();
    private final TextField trial = new TextField();
    private final javafx.scene.control.Label trialResult = Ui.label("", "muted");
    private final Runnable listener = () -> Platform.runLater(this::reload);

    public IgnoreListView(AppContext context) {
        this.context = context;
    }

    public Node build() {
        pattern.setId("ignore-pattern");
        pattern.setPromptText("Pattern, for example *.tmp or node_modules");
        note.setId("ignore-note");
        note.setPromptText("Note (optional)");
        HBox.setHgrow(pattern, Priority.ALWAYS);
        HBox.setHgrow(note, Priority.ALWAYS);
        Button add = new Button("Add");
        add.setId("ignore-add");
        add.setDefaultButton(false);
        add.setOnAction(e -> addRule(pattern.getText(), note.getText(), true));
        pattern.setOnAction(e -> add.fire());
        HBox form = new HBox(pattern, note, add);
        form.getStyleClass().add("row");

        FlowPane common = new FlowPane();
        common.getStyleClass().add("quick-actions");
        for (String[] c : COMMON) {
            Button b = new Button(c[0]);
            b.setMnemonicParsing(false);
            b.setTooltip(new javafx.scene.control.Tooltip(c[1]));
            b.setOnAction(e -> addRule(c[0], c[1], false));
            common.getChildren().add(b);
        }

        table.setId("ignore-rules");
        table.getColumns().add(column("Active", r -> r.enabled() ? "Yes" : "No", 70));
        table.getColumns().add(column("Pattern", WatchStore.Rule::pattern, 300));
        table.getColumns().add(column("Note", WatchStore.Rule::note, 300));
        table.setPrefHeight(260);
        table.setPlaceholder(Ui.label("Nothing is ignored yet.", "muted"));
        Button remove = new Button("Remove");
        remove.setId("ignore-remove");
        Button toggle = new Button("Turn on / off");
        toggle.setId("ignore-toggle");
        remove.disableProperty().bind(table.getSelectionModel().selectedItemProperty().isNull());
        toggle.disableProperty().bind(table.getSelectionModel().selectedItemProperty().isNull());
        remove.setOnAction(e -> {
            WatchStore.Rule r = table.getSelectionModel().getSelectedItem();
            if (r != null) {
                context.watch().removeRule(r.id());
            }
        });
        toggle.setOnAction(e -> {
            WatchStore.Rule r = table.getSelectionModel().getSelectedItem();
            if (r != null) {
                context.watch().setRuleEnabled(r.id(), !r.enabled());
            }
        });
        Button folder = new Button("Ignore a folder…", Icons.of("folder"));
        folder.setOnAction(e -> chooseFolder(folder.getScene().getWindow()));
        HBox buttons = new HBox(remove, toggle, folder);
        buttons.getStyleClass().add("row");

        message.setId("ignore-message");
        trial.setId("ignore-try");
        trial.setPromptText("Type or paste a path to see whether it would be ignored");
        HBox.setHgrow(trial, Priority.ALWAYS);
        trialResult.setId("ignore-try-result");
        trial.textProperty().addListener((o, a, text) -> tryPath(text));

        context.watch().addConfigListener(listener);
        reload();
        VBox rules = Ui.card(Ui.label("Ignored names and folders", "card-title"),
                Ui.label("A pattern without a slash is matched against every file and folder name. A pattern with a slash "
                        + "is matched against the whole path, and a folder path ignores everything inside it. "
                        + "* stands for any characters, ? for one character. Capitals do not matter.", "muted"),
                form, message, table, buttons);
        return Ui.page("Ignore List", "Files and folders that the Watch List and all tools skip.",
                rules, Ui.card(Ui.label("Quick add", "card-title"), common),
                Ui.card(Ui.label("Try it", "card-title"), new HBox(trial), trialResult));
    }

    public void dispose() {
        context.watch().removeConfigListener(listener);
    }

    private void addRule(String text, String noteText, boolean fromForm) {
        try {
            context.watch().addRule(text, noteText);
            message.setText("Added.");
            if (fromForm) {
                pattern.clear();
                note.clear();
            }
        } catch (IllegalArgumentException e) {
            message.setText(e.getMessage());
        }
    }

    private void chooseFolder(Window owner) {
        Pickers.folder(owner, "Ignore a folder", "", context.settings())
                .ifPresent(path -> addRule(path, "Folder", false));
    }

    private void reload() {
        WatchStore.Rule selected = table.getSelectionModel().getSelectedItem();
        table.getItems().setAll(context.watch().rules());
        if (selected != null) {
            table.getItems().stream().filter(r -> r.id() == selected.id()).findFirst()
                    .ifPresent(table.getSelectionModel()::select);
        }
        tryPath(trial.getText());
    }

    private void tryPath(String text) {
        if (text == null || text.isBlank()) {
            trialResult.setText("");
            return;
        }
        boolean hit = new IgnoreMatcher(context.watch().activePatterns()).ignored(text.trim());
        trialResult.setText(hit ? "Ignored: a rule on the list matches this path." : "Not ignored.");
    }

    private static TableColumn<WatchStore.Rule, String> column(String title, Function<WatchStore.Rule, String> value, int width) {
        TableColumn<WatchStore.Rule, String> column = new TableColumn<>(title);
        column.setCellValueFactory(c -> new ReadOnlyStringWrapper(value.apply(c.getValue())));
        column.setPrefWidth(width);
        return column;
    }
}
