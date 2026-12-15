package com.vitalsoft.filestudio.modules;

import com.vitalsoft.filestudio.notifications.Toasts;
import com.vitalsoft.filestudio.services.SettingsService;
import com.vitalsoft.filestudio.views.Icons;
import com.vitalsoft.filestudio.views.Ui;
import javafx.application.Platform;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.TextField;
import javafx.scene.input.KeyCode;
import javafx.scene.input.MouseButton;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.stage.FileChooser;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/** A file-explorer view over a saved tree. */
public final class TreeBrowser extends VBox {
    private static final int SEARCH_LIMIT = 1_000;
    private static final DateTimeFormatter DATE =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());

    private final Toasts toasts;
    private final ListView<TreeSnapshot.Node> list = new ListView<>();
    private final Label location = Ui.label("No tree loaded.", "card-title");
    private final Label counts = Ui.label("", "muted");
    private final TextField search = new TextField();
    private final ComboBox<String> sort = new ComboBox<>();
    private final Button up = new Button("Up");
    private TreeSnapshot tree;
    private TreeSnapshot.Node current;
    private int loadNumber;

    public TreeBrowser(SettingsService settings, Toasts toasts) {
        this.toasts = toasts;
        getStyleClass().add("page");
        Button load = new Button("Load tree file…");
        load.setOnAction(e -> {
            FileChooser chooser = new FileChooser();
            chooser.getExtensionFilters().addAll(
                    new FileChooser.ExtensionFilter("Tree files", "*.json", "*.tres", "*.tree", "*.dtr", "*.fsd"),
                    new FileChooser.ExtensionFilter("All files", "*.*"));
            var file = chooser.showOpenDialog(getScene().getWindow());
            if (file != null) {
                load(file.toPath());
            }
        });
        up.setId("tree-up");
        up.setOnAction(e -> goUp());
        search.setId("tree-search");
        search.setPromptText("Search the whole tree");
        search.textProperty().addListener((o, a, b) -> refresh(null));
        HBox.setHgrow(search, Priority.ALWAYS);
        sort.setId("tree-sort");
        sort.getItems().addAll("Name", "Type", "Size", "Modified");
        sort.setValue("Name");
        sort.setOnAction(e -> refresh(null));
        HBox bar = new HBox(load, up, search, Ui.label("Sort", "muted"), sort);
        bar.getStyleClass().add("row");

        location.setId("tree-location");
        counts.setId("tree-counts");
        list.setId("tree-list");
        list.setPlaceholder(Ui.label("Nothing to show.", "muted"));
        list.setCellFactory(v -> new ListCell<>() {
            @Override
            protected void updateItem(TreeSnapshot.Node node, boolean empty) {
                super.updateItem(node, empty);
                setMnemonicParsing(false);
                if (empty || node == null) {
                    setText(null);
                    setGraphic(null);
                } else {
                    setText(describe(node, !search.getText().isEmpty()));
                    setGraphic(Icons.of(node.isDirectory() ? "folder" : "file"));
                }
            }
        });
        list.setOnMouseClicked(e -> {
            if (e.getButton() == MouseButton.PRIMARY && e.getClickCount() == 2) {
                enter(list.getSelectionModel().getSelectedItem());
            }
        });
        list.setOnKeyPressed(e -> {
            if (e.getCode() == KeyCode.ENTER) {
                enter(list.getSelectionModel().getSelectedItem());
            } else if (e.getCode() == KeyCode.BACK_SPACE) {
                goUp();
            }
        });
        VBox.setVgrow(list, Priority.ALWAYS);
        list.setPrefHeight(360);
        getChildren().addAll(bar, location, list, counts);
        up.setDisable(true);
    }

    /** Parses off the UI thread; the latest request wins. */
    public void load(Path file) {
        int number = ++loadNumber;
        location.setText("Loading " + file.getFileName() + "…");
        Thread loader = new Thread(() -> {
            try {
                TreeSnapshot loaded = TreeSnapshot.load(file);
                Platform.runLater(() -> {
                    if (number == loadNumber) {
                        show(loaded);
                    }
                });
            } catch (IOException | OutOfMemoryError e) {
                Platform.runLater(() -> {
                    if (number == loadNumber) {
                        location.setText(tree == null ? "No tree loaded." : current.path());
                        toasts.show(Toasts.Severity.ERROR, "Could not load the tree: " + e.getMessage());
                    }
                });
            }
        }, "tree-load");
        loader.setDaemon(true);
        loader.start();
    }

    private void show(TreeSnapshot loaded) {
        tree = loaded;
        current = loaded.root();
        search.clear();
        refresh(null);
    }

    public void enter(TreeSnapshot.Node node) {
        if (node != null && node.isDirectory()) {
            current = node;
            search.clear();
            refresh(null);
        }
    }

    public void goUp() {
        if (current != null && current.parent() != null) {
            TreeSnapshot.Node left = current;
            current = current.parent();
            search.clear();
            refresh(left);
        }
    }

    private void refresh(TreeSnapshot.Node select) {
        if (tree == null) {
            return;
        }
        boolean searching = !search.getText().isEmpty();
        List<TreeSnapshot.Node> shown = new ArrayList<>(
                searching ? tree.search(search.getText(), SEARCH_LIMIT) : current.children());
        shown.sort(order(sort.getValue()));
        list.getItems().setAll(shown);
        if (select != null) {
            list.getSelectionModel().select(select);
            list.scrollTo(select);
        }
        up.setDisable(current.parent() == null);
        location.setText(searching ? "Search results" : current.path());
        long folders = shown.stream().filter(TreeSnapshot.Node::isDirectory).count();
        counts.setText("Here: folders " + folders + ", files " + (shown.size() - folders)
                + (searching && shown.size() == SEARCH_LIMIT ? " (first " + SEARCH_LIMIT + " matches)" : "")
                + ". Whole tree: " + (tree.directories() - 1) + " folders, " + tree.files() + " files.");
    }

    /** Folders first, then by the chosen key, then by name. */
    static Comparator<TreeSnapshot.Node> order(String key) {
        Comparator<TreeSnapshot.Node> name = Comparator.comparing(n -> n.name().toLowerCase(Locale.ROOT));
        Comparator<TreeSnapshot.Node> chosen = switch (key) {
            case "Size" -> Comparator.<TreeSnapshot.Node>comparingLong(TreeSnapshot.Node::size).reversed();
            case "Modified" -> Comparator.<TreeSnapshot.Node>comparingLong(TreeSnapshot.Node::modified).reversed();
            case "Type" -> Comparator.comparing(n -> extension(n.name()));
            default -> name;
        };
        Comparator<TreeSnapshot.Node> foldersFirst = Comparator.comparing(n -> !n.isDirectory());
        return foldersFirst.thenComparing(chosen).thenComparing(name);
    }

    private static String extension(String name) {
        int dot = name.lastIndexOf('.');
        return dot <= 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static String describe(TreeSnapshot.Node node, boolean fullPath) {
        StringBuilder text = new StringBuilder(fullPath ? node.path() : node.name());
        if (node.kind() == TreeSnapshot.Kind.SYMLINK) {
            text.append("  (link)");
        }
        if (node.size() >= 0 && !node.isDirectory()) {
            text.append("    ").append(bytes(node.size()));
        }
        if (node.modified() >= 0) {
            text.append("    ").append(DATE.format(Instant.ofEpochSecond(node.modified())));
        }
        if (node.error() != null) {
            text.append("    [").append(node.error()).append(']');
        }
        return text.toString();
    }

    static String bytes(long size) {
        if (size < 1000) {
            return size + " B";
        }
        double value = size;
        int unit = -1;
        while (value >= 1000 && unit < 3) {
            value /= 1000;
            unit++;
        }
        return String.format(Locale.ROOT, "%.1f %sB", value, "kMGT".charAt(unit));
    }
}
