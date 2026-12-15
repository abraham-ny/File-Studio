package com.vitalsoft.filestudio.views;

import com.vitalsoft.filestudio.application.AppContext;
import com.vitalsoft.filestudio.models.ModuleInfo;
import com.vitalsoft.filestudio.navigation.Page;
import javafx.beans.property.ReadOnlyStringWrapper;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.input.TransferMode;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;

import java.io.File;
import java.nio.file.FileStore;
import java.nio.file.FileSystems;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;

/** Builds the fixed pages (Settings has its own class). */
public final class Pages {
    private final AppContext context;
    private final Consumer<ModuleInfo> openModule;
    private final Consumer<String> useFolder;

    private final Consumer<Boolean> busy;
    private final Consumer<Page> openPage;
    private Dashboard dashboard;

    public Pages(AppContext context, Consumer<ModuleInfo> openModule, Consumer<String> useFolder,
                 Consumer<Boolean> busy, Consumer<Page> openPage) {
        this.busy = busy;
        this.openPage = openPage;
        this.context = context;
        this.openModule = openModule;
        this.useFolder = useFolder;
    }

    public Node home() {
        VBox recent = new VBox();
        recent.getStyleClass().add("list");
        recent.setId("recent-folders");
        Runnable fill = () -> {
            recent.getChildren().clear();
            List<String> folders = context.recentFolders().list();
            if (folders.isEmpty()) {
                recent.getChildren().add(Ui.label("No recent folders. Open one or drop it onto this window.", "muted"));
            }
            for (String path : folders) {
                Button b = new Button(path, Icons.of("folder"));
                b.setMnemonicParsing(false);
                b.getStyleClass().add("link-row");
                b.setMaxWidth(Double.MAX_VALUE);
                b.setOnAction(e -> useFolder.accept(path));
                recent.getChildren().add(b);
            }
        };
        context.recentFolders().addListener(fill);
        fill.run();

        VBox drives = new VBox(Ui.label("Reading drives…", "muted"));
        drives.getStyleClass().add("list");
        busy.accept(true);
        loadDrives(drives, () -> busy.accept(false));

        if (dashboard != null) {
            dashboard.dispose();
        }
        dashboard = new Dashboard(context, openModule, openPage, useFolder);
        List<Node> sections = new ArrayList<>(dashboard.build());
        sections.add(Ui.label("Tools", "section-title"));
        sections.add(moduleCards(context.registry().modules()));
        sections.add(Ui.label("Recent folders", "section-title"));
        sections.add(Ui.card(recent));
        sections.add(Ui.label("Storage", "section-title"));
        sections.add(Ui.card(drives));
        return Ui.page("FileStudio", "Your files at a glance. Pick a tool, or open a folder to work in.",
                sections.toArray(new Node[0]));
    }

    /** Stops the Home page from listening for changes. */
    public void disposeHome() {
        if (dashboard != null) {
            dashboard.dispose();
            dashboard = null;
        }
    }

    public Node category(Page page) {
        List<ModuleInfo> modules = context.registry().modules().stream()
                .filter(m -> m.category().equals(page.category())).toList();
        return Ui.page(page.title(), "Modules in this group.", moduleCards(modules));
    }

    public Node installed() {
        TableView<ModuleInfo> table = new TableView<>();
        table.setId("installed-modules");
        table.getColumns().add(column("Module", ModuleInfo::name, 220));
        table.getColumns().add(column("Edition", ModuleInfo::edition, 90));
        table.getColumns().add(column("Template", ModuleInfo::template, 160));
        table.getColumns().add(column("Status", m -> context.registry().status(m.id()), 170));
        table.getItems().addAll(context.registry().modules());
        table.setPrefHeight(260);
        Button toggle = new Button("Enable / disable");
        toggle.setDisable(true);
        table.getSelectionModel().selectedItemProperty().addListener((o, a, m) ->
                toggle.setDisable(m == null || context.registry().descriptor(m.id()) == null));
        toggle.setOnAction(e -> {
            ModuleInfo m = table.getSelectionModel().getSelectedItem();
            context.registry().setEnabled(m.id(), !context.registry().isEnabled(m.id()));
            table.refresh();
        });
        VBox problems = new VBox();
        context.registry().problems().forEach(p -> problems.getChildren().add(
                Ui.label("Not loaded: " + p.directory() + " – " + p.reason(), "note")));
        return Ui.page("Installed Modules", "Stock modules, and any other module with a valid descriptor.",
                table, toggle, problems);
    }

    private FlowPane moduleCards(List<ModuleInfo> modules) {
        FlowPane flow = new FlowPane();
        flow.getStyleClass().add("cards");
        for (ModuleInfo m : modules) {
            HBox heading = new HBox(Icons.of(m.icon()), Ui.label(m.name(), "card-title"));
            heading.getStyleClass().add("row");
            heading.setAlignment(Pos.CENTER_LEFT);
            Region gap = new Region();
            VBox.setVgrow(gap, Priority.ALWAYS);
            Button open = new Button("Open");
            open.setId("open-" + m.id());
            open.setAccessibleText("Open " + m.name());
            open.setOnAction(e -> openModule.accept(m));
            VBox card = Ui.card(heading, Ui.label(m.description(), "muted"), gap, open);
            card.getStyleClass().add("module-card");
            card.setOnDragOver(e -> {
                if (e.getDragboard().hasFiles() && e.getDragboard().getFiles().get(0).isDirectory()) {
                    e.acceptTransferModes(TransferMode.COPY);
                    e.consume();
                }
            });
            card.setOnDragDropped(e -> {
                File dropped = e.getDragboard().getFiles().get(0);
                useFolder.accept(dropped.getAbsolutePath());
                openModule.accept(m);
                e.setDropCompleted(true);
                e.consume();
            });
            flow.getChildren().add(card);
        }
        return flow;
    }

    /** Querying drives can stall on network or empty removable media. */
    private static void loadDrives(VBox target, Runnable done) {
        Thread thread = new Thread(() -> {
            List<String> lines = new ArrayList<>();
            for (FileStore store : FileSystems.getDefault().getFileStores()) {
                try {
                    long total = store.getTotalSpace();
                    // Skip pseudo file systems and small system mounts.
                    if (total < 1_000_000_000L || isPseudo(store.type())) {
                        continue;
                    }
                    lines.add(describe(store.toString(), store.getUsableSpace(), total));
                } catch (java.io.IOException e) {
                    lines.add(store + " – unavailable");
                }
            }
            javafx.application.Platform.runLater(() -> {
                done.run();
                target.getChildren().clear();
                if (lines.isEmpty()) {
                    target.getChildren().add(Ui.label("No drives to show.", "muted"));
                }
                lines.stream().distinct().forEach(l -> target.getChildren().add(Ui.label(l, "drive")));
            });
        }, "drive-info");
        thread.setDaemon(true);
        thread.start();
    }

    /** Memory-backed and image mounts are not drives the user manages. */
    static boolean isPseudo(String type) {
        return type.equals("tmpfs") || type.equals("devtmpfs") || type.equals("squashfs");
    }

    static String describe(String name, long free, long total) {
        return String.format("%s – %.1f GB free of %.1f GB", name, free / 1e9, total / 1e9);
    }

    private static TableColumn<ModuleInfo, String> column(String title, Function<ModuleInfo, String> value, int width) {
        TableColumn<ModuleInfo, String> column = new TableColumn<>(title);
        column.setCellValueFactory(c -> new ReadOnlyStringWrapper(value.apply(c.getValue())));
        column.setPrefWidth(width);
        return column;
    }
}
