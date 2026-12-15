package com.vitalsoft.filestudio.views;

import com.vitalsoft.filestudio.application.AppContext;
import com.vitalsoft.filestudio.notifications.Toasts;
import com.vitalsoft.filestudio.runtime.ModuleDescriptor;
import com.vitalsoft.filestudio.services.MarketplaceService;
import com.vitalsoft.filestudio.services.MarketplaceService.Entry;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.MenuButton;
import javafx.scene.control.MenuItem;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.TextField;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.ToggleGroup;
import javafx.scene.control.Tooltip;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The marketplace page: a searchable grid or list of modules with publisher, rating, downloads and description.
 * Banned or risky modules are shown with the reason and cannot be installed. All network and install work runs on
 * a background thread.
 */
public final class MarketplaceView {
    private static final String ALL = "All categories";

    private final AppContext context;
    private final Toasts toasts;
    private final MarketplaceService market;
    private final VBox results = new VBox(10);
    private final Label status = Ui.label("", "muted");
    private final TextField search = new TextField();
    private final ComboBox<String> category = new ComboBox<>();
    private final ToggleButton gridButton = new ToggleButton("Grid");
    private final ToggleButton listButton = new ToggleButton("List");
    private final Button refresh = new Button("Refresh");
    private volatile boolean disposed;
    private boolean list;

    public MarketplaceView(AppContext context, Toasts toasts) {
        this.context = context;
        this.toasts = toasts;
        this.market = context.marketplace();
    }

    public void dispose() {
        disposed = true;
    }

    public Node build() {
        list = "list".equals(context.settings().get("marketplace.view"));
        search.setId("market-search");
        search.setPromptText("Search modules, publishers, tags");
        HBox.setHgrow(search, Priority.ALWAYS);
        category.setId("market-category");
        category.getItems().add(ALL);
        category.setValue(ALL);
        gridButton.setId("market-grid");
        listButton.setId("market-list");
        ToggleGroup group = new ToggleGroup();
        gridButton.setToggleGroup(group);
        listButton.setToggleGroup(group);
        (list ? listButton : gridButton).setSelected(true);
        group.selectedToggleProperty().addListener((o, a, b) -> {
            if (b == null) {
                a.setSelected(true); // one of the two always stays selected
                return;
            }
            list = b == listButton;
            context.settings().set("marketplace.view", list ? "list" : "grid");
            render();
        });
        refresh.setId("market-refresh");
        refresh.setOnAction(e -> load());
        status.setId("market-status");
        results.setId("market-results");
        search.textProperty().addListener((o, a, b) -> render());
        category.valueProperty().addListener((o, a, b) -> render());
        HBox bar = new HBox(8, search, category, gridButton, listButton, refresh);
        bar.setAlignment(Pos.CENTER_LEFT);
        ScrollPane page = Ui.page("Marketplace", "Modules from other publishers. Each one is checked against its published SHA-256 before it is installed.",
                bar, status, results);
        if (!market.known().isEmpty()) {
            fillCategories(market.known());
            render();
        }
        if (market.configured()) {
            load();
        } else {
            status.setText("The marketplace is not available right now.");
        }
        return page;
    }

    private void load() {
        refresh.setDisable(true);
        status.setText(market.known().isEmpty() ? "Loading..." : "Refreshing...");
        Thread t = new Thread(() -> {
            String message;
            try {
                market.refresh();
                message = "";
            } catch (IOException | RuntimeException e) {
                message = "Could not reach the marketplace" + (market.known().isEmpty() ? "" : "; showing the last saved listing") + ": " + e.getMessage();
            }
            String shown = message;
            Platform.runLater(() -> {
                if (disposed) {
                    return;
                }
                refresh.setDisable(false);
                status.setText(shown);
                fillCategories(market.known());
                render();
                warnAboutBlockedInstalled();
            });
        }, "marketplace-load");
        t.setDaemon(true);
        t.start();
    }

    private void fillCategories(List<Entry> entries) {
        String keep = category.getValue();
        List<String> cats = new ArrayList<>(entries.stream().map(Entry::category).filter(c -> !c.isBlank()).distinct().sorted().toList());
        cats.add(0, ALL);
        category.getItems().setAll(cats);
        category.setValue(cats.contains(keep) ? keep : ALL);
    }

    private void warnAboutBlockedInstalled() {
        for (Entry e : market.known()) {
            if (e.blocked() && context.registry().descriptor(e.id()) != null) {
                toasts.show(Toasts.Severity.WARNING, e.name() + " is installed but is " + e.status() + " in the marketplace and will not run.");
            }
        }
    }

    /** Terms must all appear in the name, id, description, publisher, category or a tag. */
    static boolean matches(Entry e, String query) {
        String hay = (e.name() + " " + e.id() + " " + e.description() + " " + e.publisher() + " " + e.category() + " "
                + String.join(" ", e.tags())).toLowerCase(Locale.ROOT);
        for (String term : query.toLowerCase(Locale.ROOT).trim().split("\\s+")) {
            if (!term.isEmpty() && !hay.contains(term)) {
                return false;
            }
        }
        return true;
    }

    private void render() {
        results.getChildren().clear();
        List<Entry> shown = market.known().stream()
                .filter(e -> category.getValue() == null || category.getValue().equals(ALL) || e.category().equals(category.getValue()))
                .filter(e -> matches(e, search.getText()))
                .toList();
        if (shown.isEmpty()) {
            results.getChildren().add(Ui.label(market.known().isEmpty() ? "Nothing to show yet." : "No module matches your search.", "muted"));
            return;
        }
        if (list) {
            shown.forEach(e -> results.getChildren().add(card(e, true)));
        } else {
            FlowPane flow = new FlowPane();
            flow.getStyleClass().add("cards");
            flow.setId("market-flow");
            shown.forEach(e -> flow.getChildren().add(card(e, false)));
            results.getChildren().add(flow);
        }
    }

    private Node icon(Entry e) {
        Node fallback = Icons.of("modules");
        if (e.iconUrl().isEmpty() || !context.settings().getBoolean("marketplace.showIcons")) {
            return fallback;
        }
        StackPane box = new StackPane(fallback);
        box.setMinSize(48, 48);
        box.setMaxSize(48, 48);
        try {
            Image image = new Image(e.iconUrl(), 48, 48, true, true, true);
            image.errorProperty().addListener((o, a, failed) -> {
                if (failed) {
                    box.getChildren().setAll(fallback);
                }
            });
            image.progressProperty().addListener((o, a, p) -> {
                if (p.doubleValue() >= 1.0 && !image.isError()) {
                    box.getChildren().setAll(new ImageView(image));
                }
            });
        } catch (IllegalArgumentException ex) {
            // A bad address just keeps the default icon.
        }
        return box;
    }

    private static String count(long n) {
        return n >= 1_000_000 ? String.format(Locale.ROOT, "%.1fM", n / 1_000_000.0)
                : n >= 1000 ? String.format(Locale.ROOT, "%.1fk", n / 1000.0) : Long.toString(n);
    }

    private Node card(Entry e, boolean row) {
        ModuleDescriptor installed = context.registry().descriptor(e.id());
        String installedVersion = installed == null ? null : installed.version();
        boolean update = installedVersion != null && MarketplaceService.compare(e.version(), installedVersion) > 0;

        Label name = Ui.label(e.name(), "card-title");
        Label meta = Ui.label("by " + (e.publisher().isBlank() ? "unknown" : e.publisher()) + " · v" + e.version()
                + (e.category().isBlank() ? "" : " · " + e.category()), "muted");
        Label stats = Ui.label((e.ratingCount() > 0 ? "★ " + String.format(Locale.ROOT, "%.1f", e.rating()) + " (" + e.ratingCount() + ")" : "No ratings yet")
                + " · " + count(e.downloads()) + (e.downloads() == 1 ? " download" : " downloads"), "muted");
        Label description = Ui.label(e.description(), "");
        if (!row) {
            description.setMaxHeight(64);
        }
        VBox text = new VBox(3, name, meta, stats, description);
        if (e.blocked()) {
            Label why = Ui.label((e.status().equals("banned") ? "Banned: " : "Marked risky: ")
                    + (e.statusReason().isBlank() ? "violates the marketplace rules." : e.statusReason()), "note");
            why.setId("market-blocked-" + e.id());
            text.getChildren().add(why);
        } else if (!e.changelog().isBlank()) {
            Tooltip.install(text, new Tooltip("What changed: " + e.changelog()));
        }
        if (installedVersion != null) {
            text.getChildren().add(Ui.label("Installed: " + installedVersion + (update ? " (update available)" : ""), "muted"));
        }

        Button action = new Button();
        action.setId("market-action-" + e.id());
        String problem = market.problem(e);
        if (installedVersion != null && !update) {
            action.setText("Remove");
            action.setOnAction(ev -> run(action, e, "Removing...", () -> market.remove(e.id()), "Removed " + e.name() + ". Restart FileStudio to finish."));
        } else {
            action.setText(update ? "Update" : "Install");
            action.setDisable(!problem.isEmpty());
            if (!problem.isEmpty()) {
                action.setTooltip(new Tooltip(problem));
            }
            action.setOnAction(ev -> run(action, e, "Installing...", () -> market.install(e),
                    (update ? "Updated " : "Installed ") + e.name() + ". Restart FileStudio to use it."));
        }
        VBox buttons = new VBox(6, action);
        buttons.setAlignment(Pos.TOP_RIGHT);
        if (installedVersion != null && !e.blocked()) {
            MenuButton rate = new MenuButton("Rate");
            for (int s = 5; s >= 1; s--) {
                int stars = s;
                MenuItem item = new MenuItem("★".repeat(s));
                item.setOnAction(ev -> background(() -> market.rate(e.id(), stars), "Thanks for rating " + e.name() + ".", null));
                rate.getItems().add(item);
            }
            buttons.getChildren().add(rate);
        }
        if (!problem.isEmpty() && !e.blocked() && installedVersion == null) {
            Label p = Ui.label(problem, "muted");
            text.getChildren().add(p);
        }

        Node icon = icon(e);
        HBox.setHgrow(text, Priority.ALWAYS);
        VBox card;
        if (row) {
            HBox h = new HBox(12, icon, text, buttons);
            h.setAlignment(Pos.TOP_LEFT);
            card = Ui.card(h);
        } else {
            HBox top = new HBox(10, icon, text);
            Region spacer = new Region();
            VBox.setVgrow(spacer, Priority.ALWAYS);
            card = Ui.card(top, spacer, buttons);
            card.getStyleClass().add("module-card");
            card.setPrefWidth(300);
            buttons.setAlignment(Pos.BOTTOM_RIGHT);
        }
        card.setPadding(new Insets(12));
        card.setId("market-card-" + e.id());
        if (e.blocked()) {
            card.setOpacity(0.7);
        }
        return card;
    }

    private interface Task {
        com.vitalsoft.filestudio.services.UpdateService.Result run() throws IOException;
    }

    private void run(Button button, Entry e, String working, Task task, String done) {
        button.setDisable(true);
        status.setText(working);
        Thread t = new Thread(() -> {
            String message;
            boolean ok;
            try {
                var r = task.run();
                ok = !r.status().equals("failed");
                message = r.status().equals("skipped") ? e.name() + ": " + r.detail() : done;
            } catch (IOException | RuntimeException ex) {
                ok = false;
                message = e.name() + ": " + ex.getMessage();
            }
            String shown = message;
            boolean succeeded = ok;
            Platform.runLater(() -> {
                if (disposed) {
                    return;
                }
                status.setText(shown);
                toasts.show(succeeded ? Toasts.Severity.INFO : Toasts.Severity.WARNING, shown);
                render();
            });
        }, "marketplace-task");
        t.setDaemon(true);
        t.start();
    }

    private interface Call {
        void run() throws IOException;
    }

    private void background(Call call, String ok, String unused) {
        Thread t = new Thread(() -> {
            String message;
            try {
                call.run();
                message = ok;
            } catch (IOException | RuntimeException ex) {
                message = "Could not send the rating: " + ex.getMessage();
            }
            String shown = message;
            Platform.runLater(() -> {
                if (!disposed) {
                    toasts.show(Toasts.Severity.INFO, shown);
                }
            });
        }, "marketplace-rate");
        t.setDaemon(true);
        t.start();
    }
}
