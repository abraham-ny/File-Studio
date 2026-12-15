package com.vitalsoft.filestudio.onboarding;

import com.vitalsoft.filestudio.application.AppContext;
import com.vitalsoft.filestudio.application.FileStudioApp;
import com.vitalsoft.filestudio.views.Ui;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.RadioButton;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.ToggleGroup;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.DirectoryChooser;
import javafx.stage.Modality;
import javafx.stage.Stage;
import javafx.stage.Window;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * The first-time setup and the "what's new" window shown after an update. Everything chosen in the setup is saved
 * as it is chosen, so closing the window early keeps what was set and the defaults for the rest.
 */
public final class Onboarding {
    public enum Step { WIZARD, WHATS_NEW, NONE }

    private final AppContext context;
    private final Window owner;
    private final Consumer<Scene> registerTheme;
    private final Consumer<Scene> unregisterTheme;
    private final Changelog changelog;
    private Stage open;

    public Onboarding(AppContext context, Window owner, Consumer<Scene> registerTheme, Consumer<Scene> unregisterTheme) {
        this(context, owner, registerTheme, unregisterTheme, Changelog.load());
    }

    Onboarding(AppContext context, Window owner, Consumer<Scene> registerTheme, Consumer<Scene> unregisterTheme,
               Changelog changelog) {
        this.context = context;
        this.owner = owner;
        this.registerTheme = registerTheme;
        this.unregisterTheme = unregisterTheme;
        this.changelog = changelog;
    }

    /** What to show at start-up. */
    public static Step decide(boolean setupDone, String lastSeen, String current, Changelog log) {
        if (!setupDone) {
            return Step.WIZARD;
        }
        if (Versions.compare(current, lastSeen.isEmpty() ? "0.0.0" : lastSeen) > 0
                && !log.since(lastSeen.isEmpty() ? "0.0.0" : lastSeen, current, 5).isEmpty()) {
            return Step.WHATS_NEW;
        }
        return Step.NONE;
    }

    /** Called once after the main window is open. */
    public void startupFlow() {
        var s = context.settings();
        switch (decide(s.getBoolean("app.setupDone"), s.get("app.lastSeenVersion"), FileStudioApp.VERSION, changelog)) {
            case WIZARD -> showSetup();
            case WHATS_NEW -> showWhatsNew(false);
            case NONE -> {
                if (!s.get("app.lastSeenVersion").equals(FileStudioApp.VERSION)) {
                    s.set("app.lastSeenVersion", FileStudioApp.VERSION);
                }
            }
        }
    }

    public boolean isShowing() {
        return open != null && open.isShowing();
    }

    // ---- What's new ----

    /** @param everything false: only what is new since the last version seen; true: the whole history */
    public void showWhatsNew(boolean everything) {
        String seen = context.settings().get("app.lastSeenVersion");
        List<Changelog.Entry> entries = everything ? changelog.all()
                : changelog.since(seen.isEmpty() ? "0.0.0" : seen, FileStudioApp.VERSION, 5);
        VBox list = new VBox(14);
        list.setPadding(new Insets(4, 4, 4, 0));
        if (entries.isEmpty()) {
            list.getChildren().add(Ui.label("There is nothing new to show.", "muted"));
        }
        for (Changelog.Entry e : entries) {
            Label head = Ui.label("Version " + e.version() + (e.date().isEmpty() ? "" : " · " + e.date()), "section-title");
            VBox box = new VBox(6, head);
            if (!e.title().isEmpty()) {
                box.getChildren().add(Ui.label(e.title(), "muted"));
            }
            for (Changelog.Change c : e.changes()) {
                Label tag = new Label(switch (c.type()) {
                    case "new" -> "New";
                    case "fixed" -> "Fixed";
                    case "changed" -> "Changed";
                    default -> "Note";
                });
                tag.getStyleClass().addAll("badge");
                tag.setMinWidth(52);
                Label text = new Label(c.text());
                text.setWrapText(true);
                HBox.setHgrow(text, Priority.ALWAYS);
                HBox row = new HBox(10, tag, text);
                row.setAlignment(Pos.TOP_LEFT);
                box.getChildren().add(row);
            }
            list.getChildren().add(box);
        }
        ScrollPane scroll = new ScrollPane(list);
        scroll.setFitToWidth(true);
        scroll.setId("whats-new-scroll");
        scroll.getStyleClass().add("page-scroll");
        VBox.setVgrow(scroll, Priority.ALWAYS);
        Button done = new Button(everything ? "Close" : "Got it");
        done.setId("whats-new-close");
        done.setDefaultButton(true);
        VBox root = new VBox(12, Ui.label(everything ? "What's new in FileStudio" : "FileStudio was updated", "page-title"),
                Ui.label("You are now using version " + FileStudioApp.VERSION + ".", "muted"), scroll, footer(done));
        root.setPadding(new Insets(20));
        Stage stage = dialog("What's new", root, 560, 520);
        done.setOnAction(e -> stage.close());
        stage.setOnHidden(e -> {
            context.settings().set("app.lastSeenVersion", FileStudioApp.VERSION);
            unregisterTheme.accept(stage.getScene());
        });
        stage.show();
    }

    // ---- First-time setup ----

    public void showSetup() {
        new Wizard().show();
    }

    private Stage dialog(String title, Region root, double w, double h) {
        if (open != null && open.isShowing()) {
            open.close();
        }
        Stage stage = new Stage();
        stage.initOwner(owner);
        stage.initModality(Modality.WINDOW_MODAL);
        stage.setTitle(title);
        root.getStyleClass().add("dialog-root");
        Scene scene = new Scene(root, w, h);
        registerTheme.accept(scene);
        stage.setScene(scene);
        stage.setMinWidth(480);
        open = stage;
        return stage;
    }

    private static HBox footer(Node... buttons) {
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        HBox box = new HBox(8, spacer);
        box.getChildren().addAll(buttons);
        box.setAlignment(Pos.CENTER_RIGHT);
        return box;
    }

    private final class Wizard {
        private final List<Node> pages = new ArrayList<>();
        private final List<String> titles = new ArrayList<>();
        private final VBox holder = new VBox();
        private final Label title = Ui.label("", "page-title");
        private final Label progress = Ui.label("", "muted");
        private final Button back = new Button("Back");
        private final Button next = new Button("Next");
        private final Button skip = new Button("Skip setup");
        private final Label summary = new Label();
        private int index;
        private Stage stage;

        void show() {
            var s = context.settings();
            add("Welcome to FileStudio", welcome());
            add("Choose a look", look());
            add("Notifications and reminders", reminders());
            add("Keep your disk tidy", cleanup());
            add("Watch your folders", watching());
            add("Keep working in the background", background());
            add("You are ready", finish());
            back.setId("wizard-back");
            next.setId("wizard-next");
            skip.setId("wizard-skip");
            title.setId("wizard-title");
            next.setDefaultButton(true);
            back.setOnAction(e -> go(index - 1));
            next.setOnAction(e -> {
                if (index == pages.size() - 1) {
                    complete();
                } else {
                    go(index + 1);
                }
            });
            skip.setOnAction(e -> complete());
            holder.setId("wizard-page");
            VBox.setVgrow(holder, Priority.ALWAYS);
            VBox root = new VBox(14, progress, title, holder, footer(skip, back, next));
            root.setPadding(new Insets(22));
            stage = dialog("FileStudio setup", root, 600, 500);
            stage.setOnCloseRequest(e -> {
                // Closing the window counts as finishing: nothing is lost and it will not nag again.
                markDone();
            });
            stage.setOnHidden(e -> unregisterTheme.accept(stage.getScene()));
            go(0);
            stage.show();
            if (s.get("app.firstRun").equals("0")) {
                s.set("app.firstRun", Long.toString(System.currentTimeMillis()));
            }
        }

        private void add(String heading, Node page) {
            titles.add(heading);
            pages.add(page);
        }

        private void go(int to) {
            index = Math.max(0, Math.min(pages.size() - 1, to));
            holder.getChildren().setAll(pages.get(index));
            title.setText(titles.get(index));
            progress.setText("Step " + (index + 1) + " of " + pages.size());
            back.setDisable(index == 0);
            next.setText(index == pages.size() - 1 ? "Finish" : "Next");
            skip.setVisible(index < pages.size() - 1);
            if (index == pages.size() - 1) {
                summary.setText(describe());
            }
        }

        private void markDone() {
            context.settings().set("app.setupDone", true);
            context.settings().set("app.lastSeenVersion", FileStudioApp.VERSION);
        }

        private void complete() {
            markDone();
            stage.close();
        }

        private VBox page(Node... nodes) {
            VBox box = new VBox(12, nodes);
            return box;
        }

        private Label text(String s) {
            Label l = new Label(s);
            l.setWrapText(true);
            return l;
        }

        private Node welcome() {
            return page(text("FileStudio is a set of file tools in one window: rename, organize, find duplicates, "
                            + "browse archives, clean up and keep watch on folders."),
                    text("It works offline. FileStudio does not send your files or any usage information anywhere; "
                            + "usage statistics are off."),
                    text("This takes about a minute and everything can be changed later in Settings. "
                            + "Skip it if you like; sensible defaults are already set."));
        }

        private Node look() {
            var s = context.settings();
            ToggleGroup group = new ToggleGroup();
            VBox box = new VBox(8);
            for (String[] option : new String[][] {{"system", "Follow my system (recommended)"}, {"light", "Light"}, {"dark", "Dark"}}) {
                RadioButton r = new RadioButton(option[1]);
                r.setId("wizard-theme-" + option[0]);
                r.setToggleGroup(group);
                r.setSelected(s.get("appearance.theme").equals(option[0]));
                r.setOnAction(e -> s.set("appearance.theme", option[0]));
                box.getChildren().add(r);
            }
            return page(text("Pick how FileStudio looks. The change applies at once."), box);
        }

        private Node reminders() {
            var s = context.settings();
            ToggleGroup group = new ToggleGroup();
            VBox box = new VBox(8);
            String[][] options = {{"normal", "Helpful: up to two a week, when there is something worth doing"},
                    {"quiet", "Quiet: at most one a week"}, {"none", "None: only alerts you asked for"}};
            String current = !s.getBoolean("reminders.enabled") ? "none" : s.getInt("reminders.perWeek", 1, 7) <= 1 ? "quiet" : "normal";
            for (String[] option : options) {
                RadioButton r = new RadioButton(option[1]);
                r.setId("wizard-reminders-" + option[0]);
                r.setToggleGroup(group);
                r.setSelected(current.equals(option[0]));
                r.setOnAction(e -> {
                    s.set("reminders.enabled", !option[0].equals("none"));
                    s.set("reminders.perWeek", option[0].equals("quiet") ? "1" : "2");
                });
                box.getChildren().add(r);
            }
            Button test = new Button("Show a test notification");
            test.setId("wizard-test-notification");
            test.setOnAction(e -> context.notifications().post(com.vitalsoft.filestudio.notifications.Notice.of(
                    com.vitalsoft.filestudio.notifications.Notice.SYSTEM, com.vitalsoft.filestudio.notifications.Notice.Severity.INFO,
                    "This is a notification", "Results, alerts and reminders appear like this.")));
            return page(text("Notifications appear in a small window in the corner of your screen. Reminders are occasional "
                            + "suggestions, for example to free up space. They appear while FileStudio is running, which can be in the tray with the window closed."),
                    box, test);
        }

        private Node background() {
            return page(text("Folder watching, scheduled cleanups and reminders only work while FileStudio is running. "
                            + "It can stay in the system tray after you close the window, and optionally start there when you log in. "
                            + "You can always quit from the tray icon."),
                    BackgroundOptions.build(context.settings(), "wizard-background"));
        }

        private Node cleanup() {
            var s = context.settings();
            ComboBox<String> when = new ComboBox<>();
            when.setId("wizard-cleanup-schedule");
            java.util.Map<String, String> names = new java.util.LinkedHashMap<>();
            names.put("off", "Never - I will start it myself");
            names.put("weekly", "Every week");
            names.put("monthly", "Every month (recommended)");
            when.getItems().addAll(names.keySet());
            when.setConverter(new javafx.util.StringConverter<>() {
                @Override public String toString(String v) { return v == null ? "" : names.getOrDefault(v, v); }
                @Override public String fromString(String t) { return t; }
            });
            when.setValue(names.containsKey(s.get("cleanup.schedule")) ? s.get("cleanup.schedule") : "monthly");
            when.setOnAction(e -> s.set("cleanup.schedule", when.getValue()));
            ToggleGroup mode = new ToggleGroup();
            RadioButton ask = new RadioButton("Ask me first. Nothing is deleted until I confirm.");
            ask.setId("wizard-cleanup-ask");
            RadioButton auto = new RadioButton("Clean temporary files by itself, then tell me what was removed.");
            auto.setId("wizard-cleanup-auto");
            ask.setToggleGroup(mode);
            auto.setToggleGroup(mode);
            (s.get("cleanup.mode").equals("auto") ? auto : ask).setSelected(true);
            ask.setOnAction(e -> s.set("cleanup.mode", "ask"));
            auto.setOnAction(e -> s.set("cleanup.mode", "auto"));
            return page(text("Old temporary files, crash reports and caches add up. Cleanup finds the ones older than a week."),
                    Ui.label("How often should it look?", "muted"), when,
                    Ui.label("When it is time:", "muted"), ask, auto,
                    text("Automatic cleanups only touch temporary files that programs recreate. The schedule runs while "
                            + "FileStudio is open. Deleted files cannot be restored."));
        }

        private Node watching() {
            var watch = context.watch();
            Label added = new Label("No folder added yet.");
            added.setId("wizard-watch-added");
            added.setWrapText(true);
            Button choose = new Button("Add a folder to watch...");
            choose.setId("wizard-watch-add");
            choose.setOnAction(e -> {
                DirectoryChooser chooser = new DirectoryChooser();
                chooser.setTitle("Folder to watch");
                File dir = chooser.showDialog(stage);
                if (dir == null) {
                    return;
                }
                try {
                    watch.addEntry(dir.getAbsolutePath(), true);
                } catch (IllegalArgumentException ex) {
                    added.setText(ex.getMessage());
                    return;
                }
                added.setText("Watching " + watch.entries().size() + (watch.entries().size() == 1 ? " folder" : " folders") + ".");
            });
            return page(text("The Watch List can alert you when large files or sensitive files (such as keys and password "
                            + "files) appear in a folder, or when many files change at once. This is optional; you can add "
                            + "folders later from the Watch List button."),
                    choose, added);
        }

        private Node finish() {
            summary.setWrapText(true);
            summary.setId("wizard-summary");
            return page(text("That is all. Here is what is set:"), summary,
                    text("Change any of this in Settings. The Home page has quick actions for the most common jobs."));
        }

        private String describe() {
            var s = context.settings();
            String schedule = switch (s.get("cleanup.schedule")) {
                case "off" -> "Cleanup only when you start it";
                case "daily" -> "Cleanup every day";
                case "weekly" -> "Cleanup every week";
                case "custom" -> "Cleanup every " + s.get("cleanup.everyDays") + " days";
                default -> "Cleanup every month";
            } + (s.get("cleanup.schedule").equals("off") ? "" : s.get("cleanup.mode").equals("auto")
                    ? ", done by itself with a summary afterwards" : ", asking you first");
            String reminders = !s.getBoolean("reminders.enabled") ? "No reminders"
                    : "Reminders: at most " + s.get("reminders.perWeek") + " a week";
            int folders = context.watch().entries().size();
            return "- Theme: " + s.get("appearance.theme") + "\n- " + schedule + "\n- " + reminders + "\n- "
                    + (s.getBoolean("background.enabled") && com.vitalsoft.filestudio.application.BackgroundMode.trayAvailable()
                    ? "Keeps running in the tray when closed" + (s.getBoolean("background.startAtLogin") ? ", starts at login" : "")
                    : "Quits when the window is closed") + "\n- "
                    + (folders == 0 ? "No folders watched yet" : folders + " watched folders");
        }
    }
}
