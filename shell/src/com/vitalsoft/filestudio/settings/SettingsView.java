package com.vitalsoft.filestudio.settings;

import com.vitalsoft.filestudio.application.AppContext;
import com.vitalsoft.filestudio.onboarding.Onboarding;
import com.vitalsoft.filestudio.application.ExternalLinks;
import com.vitalsoft.filestudio.application.FileStudioApp;
import com.vitalsoft.filestudio.models.Category;
import com.vitalsoft.filestudio.notifications.Toasts;
import com.vitalsoft.filestudio.services.CategoryRules;
import com.vitalsoft.filestudio.services.SettingsService;
import com.vitalsoft.filestudio.services.Sizes;
import com.vitalsoft.filestudio.services.ServiceManager;
import com.vitalsoft.filestudio.services.UpdateService;
import com.vitalsoft.filestudio.views.Pickers;
import com.vitalsoft.filestudio.views.Ui;
import javafx.application.Platform;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Label;
import javafx.scene.control.ColorPicker;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Spinner;
import javafx.scene.control.SpinnerValueFactory;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import com.vitalsoft.filestudio.application.AppInstaller;
import com.vitalsoft.filestudio.services.TelemetryService;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.util.StringConverter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Settings, saved as soon as they change. */
public final class SettingsView {
    private static final Logger LOG = Logger.getLogger(SettingsView.class.getName());

    private final AppContext context;
    private final SettingsService settings;
    private final Toasts toasts;
    /** Puts every control back in step with the stored values. */
    private final List<Runnable> refreshers = new ArrayList<>();
    private final Consumer<String> listener = key -> refreshers.forEach(Runnable::run);

    private final Onboarding onboarding;

    public SettingsView(AppContext context, Toasts toasts, Onboarding onboarding) {
        this.onboarding = onboarding;
        this.context = context;
        this.settings = context.settings();
        this.toasts = toasts;
    }

    public Node build() {
        TabPane tabs = new TabPane();
        tabs.setId("settings-tabs");
        tabs.getStyleClass().add("settings-tabs");
        tabs.setTabClosingPolicy(TabPane.TabClosingPolicy.UNAVAILABLE);
        tabs.getTabs().addAll(general(), appearance(), notificationsTab(), cleanupTab(), fileOperations(), organizer(), updates(), servicesTab(),
                repositories(), privacy(), about());
        VBox.setVgrow(tabs, Priority.ALWAYS);
        VBox root = new VBox(Ui.label("Settings", "page-title"),
                Ui.label("Changes are saved immediately.", "muted"), tabs);
        root.getStyleClass().add("page");
        settings.addListener(listener);
        return root;
    }

    /** Called when the Settings tab closes. */
    public void dispose() {
        settings.removeListener(listener);
    }

    private Tab general() {
        Form f = new Form("general");
        f.choice("When FileStudio starts", "general.startup",
                options("home", "Show Home", "restore", "Reopen last tabs"));
        f.check("Ask before exiting", "general.confirmExit");
        f.folder("Folder dialogs start in", "general.defaultPickerDir");
        f.number("Recent folders to keep", "general.recentLimit", 0, 50);
        f.choice("Language", "general.language", options("en", "English"));
        Button clear = new Button("Clear recent folders");
        clear.setOnAction(e -> {
            context.recentFolders().clear();
            toasts.show(Toasts.Severity.INFO, "Recent folders cleared.");
        });
        f.row("History", clear);
        f.row("Background", com.vitalsoft.filestudio.onboarding.BackgroundOptions.build(settings, "settings-background"));
        return f.tab("General", "Folder watching, scheduled cleanups and reminders run while FileStudio is running, "
                + "including in the tray with the window closed.");
    }

    private Tab appearance() {
        Form f = new Form("appearance");
        f.choice("Theme", "appearance.theme", options("system", "Follow system", "light", "Light", "dark", "Dark"));
        ColorPicker accent = new ColorPicker();
        accent.setId("appearance.accent");
        refreshers.add(() -> accent.setValue(Color.web(validColour(settings.get("appearance.accent")))));
        accent.setOnAction(e -> settings.set("appearance.accent", hex(accent.getValue())));
        f.row("Accent colour", accent);
        f.choice("Density", "appearance.density", options("comfortable", "Comfortable", "compact", "Compact"));
        f.check("Collapse sidebar to icons", "appearance.sidebarCollapsed");
        f.check("Animations", "appearance.animations");
        f.number("Font size", "appearance.fontSize", 11, 18);
        return f.tab("Appearance", null);
    }

    private Tab cleanupTab() {
        Form f = new Form("cleanup");
        f.choice("Clean up automatically", "cleanup.schedule", options("off", "Never (only when I start it)", "daily", "Every day",
                "weekly", "Every week", "monthly", "Every month", "custom", "Every number of days"));
        f.number("Number of days (for \"Every number of days\")", "cleanup.everyDays", 1, 365);
        f.choice("When it is time", "cleanup.mode", options("ask", "Ask me first (a notification; nothing is deleted)",
                "auto", "Clean up by itself, then tell me what was removed"));
        f.number("Only files older than (days)", "cleanup.minAgeDays", 0, 3650);
        VBox boxes = new VBox(6);
        Map<String, String> kinds = options("temp", "Temporary files", "crash-dumps", "Crash dumps and reports",
                "thumbnails", "Thumbnail cache", "logs", "Old log files", "trash", "Trash (never cleaned by itself)");
        List<CheckBox> checks = new ArrayList<>();
        kinds.forEach((id, label) -> {
            CheckBox box = new CheckBox(label);
            box.setId("cleanup-kind-" + id);
            checks.add(box);
            boxes.getChildren().add(box);
            box.setOnAction(e -> {
                List<String> chosen = new ArrayList<>();
                int n = 0;
                for (String known : kinds.keySet()) {
                    if (checks.get(n++).isSelected()) {
                        chosen.add(known);
                    }
                }
                settings.set("cleanup.categories", String.join(",", chosen));
            });
        });
        f.bind("cleanup.categories", () -> {
            List<String> chosen = List.of(settings.get("cleanup.categories").split(","));
            int i = 0;
            for (String id : kinds.keySet()) {
                checks.get(i++).setSelected(chosen.contains(id));
            }
        });
        f.row("What to look for", boxes);
        Label last = new Label();
        last.setId("cleanup-last");
        last.getStyleClass().add("muted");
        f.bind("cleanup.lastRun", () -> {
            long t = settings.getLong("cleanup.lastRun");
            last.setText(t == 0 ? "No cleanup has finished yet."
                    : "Last cleanup: " + java.time.LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(t),
                            java.time.ZoneId.systemDefault()).toString().replace('T', ' ').substring(0, 16)
                    + (settings.get("cleanup.lastNotice").isEmpty() ? "" : " - " + settings.get("cleanup.lastNotice")));
        });
        f.row("History", last);
        f.check("Show occasional reminders", "reminders.enabled");
        f.number("At most this many reminders a week", "reminders.perWeek", 1, 7);
        f.check("Only remind me when a network connection is detected", "reminders.onlyOnline");
        return f.tab("Cleanup and reminders", "Scheduled cleanups and reminders happen while FileStudio is running (it can stay in the tray, see General). "
                + "Deleted leftovers cannot be restored. Reminders never contact the internet: \"network connection\" "
                + "is a local check.");
    }

    private Tab notificationsTab() {
        Form f = new Form("notifications");
        f.check("Show notification popups", "notifications.enabled");
        f.choice("System notifications (native)", "notifications.system", options("hidden", "When the window is hidden or minimised",
                "always", "Always", "off", "Never (use FileStudio's popups)"));
        f.check("Do not disturb (alerts go to the history only)", "notifications.dnd");
        f.check("Critical alerts still show during Do not disturb", "notifications.criticalBreaksDnd");
        f.choice("Where popups appear", "notifications.position", options("bottom-right", "Bottom right",
                "bottom-left", "Bottom left", "top-right", "Top right", "top-left", "Top left"));
        f.number("Show each popup for (seconds)", "notifications.durationSeconds", 2, 60);
        f.number("Popups on screen at once", "notifications.maxVisible", 1, 8);
        f.check("Finished and failed jobs", "notifications.jobs");
        f.check("Watch List alerts", "notifications.watch");
        f.check("Occasional reminders (see Cleanup and reminders)", "notifications.reminders");
        f.number("Keep notification history (days)", "notifications.historyDays", 1, 3650);
        Button test = new Button("Show a test notification");
        test.setId("notifications-test");
        test.setOnAction(e -> context.notifications().post(com.vitalsoft.filestudio.notifications.Notice.of(
                com.vitalsoft.filestudio.notifications.Notice.SYSTEM, com.vitalsoft.filestudio.notifications.Notice.Severity.INFO,
                "Test notification", "Popups look like this. They pause while the pointer is over them.")));
        f.row("Try it", test);
        return f.tab("Notifications", "Every notification is also kept in the history on the Activity page.");
    }

    private Tab servicesTab() {
        Form f = new Form("services");
        VBox list = new VBox(10);
        list.setId("services-list");
        ServiceManager manager = context.services();
        Runnable[] refresh = new Runnable[1];
        refresh[0] = () -> {
            list.getChildren().clear();
            for (ServiceManager.Status st : manager.statuses()) {
                var installed = context.registry().descriptor(st.id());
                String shownVersion = !st.version().isEmpty() ? st.version() : installed == null ? "" : installed.version();
                Label title = Ui.label(st.name() + (shownVersion.isEmpty() ? "" : "  v" + shownVersion), "card-title");
                String extra = st.previousVersion().isEmpty() || st.previousVersion().equals(st.version()) ? "" : " (updated from " + st.previousVersion() + ")";
                Label state = Ui.label(st.state().name().toLowerCase(java.util.Locale.ROOT).replace('_', ' ') + extra
                        + (st.detail().isEmpty() ? "" : " - " + st.detail()), "muted");
                state.setWrapText(true);
                state.setId("service-state-" + st.id());
                Button start = new Button("Start");
                start.setId("service-start-" + st.id());
                start.setOnAction(e -> background(() -> manager.start(st.id())));
                Button stop = new Button("Stop");
                stop.setId("service-stop-" + st.id());
                stop.setOnAction(e -> background(() -> manager.stop(st.id())));
                Button restart = new Button("Restart");
                restart.setId("service-restart-" + st.id());
                restart.setOnAction(e -> background(() -> manager.restart(st.id())));
                boolean running = st.state() == ServiceManager.State.RUNNING || st.state() == ServiceManager.State.RESTARTING;
                start.setDisable(running || st.state() == ServiceManager.State.UNAVAILABLE);
                stop.setDisable(!running);
                restart.setDisable(st.state() == ServiceManager.State.UNAVAILABLE);
                ComboBox<String> policy = new ComboBox<>();
                policy.setId("service-policy-" + st.id());
                policy.getItems().addAll("With FileStudio", "Only when started");
                policy.setValue(st.start() == ServiceManager.Start.AUTO ? "With FileStudio" : "Only when started");
                policy.setOnAction(e -> manager.setStartPolicy(st.id(),
                        "With FileStudio".equals(policy.getValue()) ? ServiceManager.Start.AUTO : ServiceManager.Start.MANUAL));
                list.getChildren().add(Ui.card(title, state, new HBox(8, start, stop, restart, Ui.label("Start:", "muted"), policy)));
            }
            if (manager.statuses().isEmpty()) {
                list.getChildren().add(Ui.label("No services are registered.", "muted"));
            }
        };
        refresh[0].run();
        Runnable listener = new Runnable() {
            @Override
            public void run() {
                Platform.runLater(() -> {
                    if (list.getScene() == null) {
                        manager.removeListener(this); // the page was closed
                    } else {
                        refresh[0].run();
                    }
                });
            }
        };
        manager.addListener(listener);
        f.extra(list);
        return f.tab("Services", "Services are long-running helpers: the directory watcher for the Watch List and the system "
                + "notification host. FileStudio runs one copy of each, checks that it is alive, restarts it if it crashes "
                + "(a few times, with a growing delay), and stops it when FileStudio closes. A service updated by the updater "
                + "starts in its new version the next time it is started or restarted.");
    }

    private Tab fileOperations() {
        Form f = new Form("files");
        f.choice("When a file already exists", "files.conflictPolicy",
                options("ask", "Ask", "rename", "Keep both", "skip", "Skip", "overwrite", "Overwrite"));
        f.check("Confirm destructive operations", "files.confirmDestructive");
        f.check("Scans include hidden files", "files.includeHidden");
        f.check("Scans follow symbolic links", "files.followSymlinks");
        f.check("Remove temporary files after jobs", "files.cleanTemporary");
        f.number("Keep job history (days)", "files.historyDays", 0, 3650);
        return f.tab("File operations", "Saved now; modules will use these when they arrive.");
    }

    private Tab organizer() {
        Form f = new Form("organizer");
        f.folder("Default source folder", "organizer.sourceDir");
        f.folder("Default destination folder", "organizer.destinationDir");
        f.choice("Default action", "organizer.mode", options("move", "Move", "copy", "Copy"));
        f.choice("When a file already exists", "organizer.conflictPolicy",
                options("rename", "Keep both", "skip", "Skip", "ask", "Ask"));
        f.check("Include subfolders", "organizer.recursive");
        f.text("Exclude (patterns)", "organizer.exclusions");

        GridPane grid = new GridPane();
        grid.getStyleClass().add("form");
        List<TextField[]> rows = new ArrayList<>();
        Runnable fill = () -> {
            grid.getChildren().clear();
            rows.clear();
            grid.addRow(0, Ui.label("Category", "muted"), Ui.label("Folder", "muted"), Ui.label("Extensions", "muted"));
            for (Category c : categories()) {
                addCategoryRow(grid, rows, c.name(), c.folder(), String.join(", ", c.extensions()));
            }
        };
        fill.run();
        Button add = new Button("Add category");
        add.setOnAction(e -> addCategoryRow(grid, rows, "", "", ""));
        Button save = new Button("Save categories");
        save.setId("save-categories");
        save.setOnAction(e -> {
            List<Category> edited = new ArrayList<>();
            for (TextField[] r : rows) {
                // A row with its name cleared is removed.
                if (!r[0].getText().isBlank()) {
                    edited.add(new Category(r[0].getText().trim(), r[1].getText().trim(),
                            CategoryRules.parseExtensions(r[2].getText())));
                }
            }
            String problem = CategoryRules.validate(edited);
            if (problem != null) {
                toasts.show(Toasts.Severity.ERROR, problem);
                return;
            }
            // Storing an unchanged copy would block future preset updates.
            if (edited.equals(context.presets().organizerCategories())) {
                settings.reset("organizer.categories");
            } else {
                settings.set("organizer.categories", CategoryRules.toJson(edited));
            }
            fill.run();
            toasts.show(Toasts.Severity.INFO, "Categories saved.");
        });
        Button defaults = new Button("Use shipped categories");
        defaults.setOnAction(e -> {
            settings.reset("organizer.categories");
            fill.run();
        });
        HBox buttons = new HBox(add, save, defaults);
        buttons.getStyleClass().add("row");
        f.extra(Ui.label("Categories", "card-title"),
                Ui.label("Clear a category's name to remove it. Press Save categories to keep edits.", "muted"),
                grid, buttons);
        return f.tab("Organizer", "Saved now; the File Organizer will use these when it arrives.");
    }

    public List<Category> categories() {
        if (settings.isOverridden("organizer.categories")) {
            try {
                return CategoryRules.fromJson(settings.get("organizer.categories"));
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, "Stored categories are unreadable; showing the shipped ones", e);
            }
        }
        return context.presets().organizerCategories();
    }

    private static void addCategoryRow(GridPane grid, List<TextField[]> rows, String name, String folder, String ext) {
        TextField[] row = {new TextField(name), new TextField(folder), new TextField(ext)};
        row[0].setPrefColumnCount(11);
        row[1].setPrefColumnCount(11);
        GridPane.setHgrow(row[2], Priority.ALWAYS);
        rows.add(row);
        grid.addRow(rows.size(), row);
    }

    private Tab updates() {
        Form f = new Form("updates");
        f.check("Check for module updates automatically", "updates.autoCheck");
        f.check("Notify me about updates", "updates.notify");
        f.check("Show module icons from publishers' servers", "marketplace.showIcons");
        f.row("Installed shell", Ui.label(FileStudioApp.VERSION, "muted"));
        f.row("Next required update check", Ui.label(java.time.LocalDate.ofInstant(
                new com.vitalsoft.filestudio.services.ExpiryPolicy(settings, java.time.Clock.systemDefaultZone()).dueAt(),
                java.time.ZoneId.systemDefault()).toString(), "muted"));
        f.row("Java runtime", Ui.label(System.getProperty("java.version") + " ("
                + System.getProperty("java.vendor") + ")", "muted"));
        context.registry().modules().forEach(m -> {
            var installed = context.registry().descriptor(m.id());
            if (installed != null) {
                f.row(m.name(), Ui.label(installed.version(), "muted"));
            }
        });
        UpdateService service = context.updates();
        Label status = Ui.label(!service.available() ? "This installation has no updater program."
                : service.modulesSource().isEmpty() ? "Module updates are not available right now." : "", "muted");
        status.setId("update-status");
        status.setWrapText(true);
        VBox list = new VBox(6);
        list.setId("update-list");
        Button check = new Button("Check modules now");
        check.setId("update-check");
        Button install = new Button("Install module updates");
        install.setId("update-install");
        install.setDisable(true);
        List<String> pendingIds = new ArrayList<>();
        check.setDisable(!service.available());
        check.setOnAction(e -> {
            if (service.modulesSource().isEmpty()) {
                status.setText("Module updates are not available right now.");
                return;
            }
            check.setDisable(true);
            status.setText("Checking...");
            background(() -> {
                try {
                    UpdateService.Check c = service.check();
                    Platform.runLater(() -> {
                        list.getChildren().clear();
                        pendingIds.clear();
                        for (UpdateService.Item i : c.items()) {
                            Label l = Ui.label(i.id() + "  " + (i.installed().isEmpty() ? "not installed" : i.installed()) + " -> " + i.available()
                                    + "  (" + (i.action().equals("install") ? "new" : "update") + ", " + Sizes.human(i.size()) + ")"
                                    + (i.changelog().isEmpty() ? "" : "\n" + i.changelog()), "");
                            l.setWrapText(true);
                            list.getChildren().add(l);
                            if (i.action().equals("update")) {
                                pendingIds.add(i.id());
                            }
                        }
                        install.setDisable(pendingIds.isEmpty());
                        status.setText(c.items().isEmpty() ? "All modules are up to date." : pendingIds.size() + " update(s) available."
                                + (c.items().size() > pendingIds.size() ? " Modules you have not installed are listed but are not installed automatically." : ""));
                        check.setDisable(false);
                    });
                } catch (IOException | RuntimeException ex) {
                    Platform.runLater(() -> {
                        status.setText("Could not check: " + ex.getMessage());
                        check.setDisable(false);
                    });
                }
            });
        });
        install.setOnAction(e -> {
            install.setDisable(true);
            check.setDisable(true);
            status.setText("Installing...");
            background(() -> {
                String message;
                try {
                    List<UpdateService.Result> results = service.apply(List.of());
                    message = results.stream().map(r -> r.id() + ": " + r.status() + (r.detail().isEmpty() ? "" : " (" + r.detail() + ")"))
                            .collect(java.util.stream.Collectors.joining("\n"));
                    if (results.stream().anyMatch(r -> r.status().equals("installed"))) {
                        message += "\nRestart FileStudio to use the updated modules.";
                    }
                } catch (IOException | RuntimeException ex) {
                    message = "Could not install: " + ex.getMessage();
                }
                String shown = message.isBlank() ? "Nothing to install." : message;
                Platform.runLater(() -> {
                    status.setText(shown);
                    list.getChildren().clear();
                    check.setDisable(false);
                });
            });
        });

        Label appStatus = Ui.label("", "muted");
        appStatus.setId("app-update-status");
        appStatus.setWrapText(true);
        Button appCheck = new Button("Check for app update");
        appCheck.setId("app-update-check");
        Button appDownload = new Button("Download app update");
        appDownload.setId("app-update-download");
        appDownload.setDisable(true);
        appCheck.setDisable(!service.available());
        appCheck.setOnAction(e -> {
            appCheck.setDisable(true);
            appStatus.setText("Checking...");
            background(() -> {
                String text;
                boolean update = false;
                try {
                    UpdateService.AppCheck c = service.appCheck();
                    update = c.update();
                    text = c.update() ? "FileStudio " + c.available() + " is available (" + Sizes.human(c.size()) + "). "
                            + "It replaces the whole application, modules included."
                            + (c.changelog().isEmpty() ? "" : "\n" + c.changelog())
                            : "FileStudio is up to date (" + c.installed() + ").";
                    if (!c.update()) {
                        new com.vitalsoft.filestudio.services.ExpiryPolicy(settings, java.time.Clock.systemDefaultZone()).recordCheck();
                    }
                } catch (IOException | RuntimeException ex) {
                    text = "Could not check: " + ex.getMessage();
                }
                String shown = text;
                boolean canDownload = update;
                Platform.runLater(() -> {
                    appStatus.setText(shown);
                    appDownload.setDisable(!canDownload);
                    appCheck.setDisable(false);
                });
            });
        });
        Button appInstall = new Button("Install and restart");
        appInstall.setId("app-update-install");
        appInstall.setVisible(false);
        appInstall.setManaged(false);
        java.util.concurrent.atomic.AtomicReference<java.nio.file.Path> downloaded = new java.util.concurrent.atomic.AtomicReference<>();
        appInstall.setOnAction(e -> {
            java.nio.file.Path file = downloaded.get();
            try {
                if (file != null && AppInstaller.launch(file)) {
                    Platform.exit(); // FileStudio closes so the installer can replace its files
                } else {
                    appStatus.setText("This kind of file is not installed from here. Open it yourself: " + file);
                }
            } catch (IOException ex) {
                appStatus.setText("The installer could not be started: " + ex.getMessage() + "\nOpen it yourself: " + file);
            }
        });
        appDownload.setOnAction(e -> {
            appDownload.setDisable(true);
            appStatus.setText("Downloading and verifying...");
            background(() -> {
                String text;
                try {
                    UpdateService.Result r = service.appDownload();
                    text = "Downloaded and verified: " + r.path()
                            + "\nPress Install and restart, or close FileStudio and run that file yourself.";
                    downloaded.set(java.nio.file.Path.of(r.path()));
                    Platform.runLater(() -> {
                        boolean can = AppInstaller.plan(System.getProperty("os.name", ""), downloaded.get()) != null;
                        appInstall.setVisible(can);
                        appInstall.setManaged(can);
                    });
                } catch (IOException | RuntimeException ex) {
                    text = "The download failed: " + ex.getMessage();
                }
                String shown = text;
                Platform.runLater(() -> appStatus.setText(shown));
            });
        });
        f.extra(new HBox(8, check, install), status, list, Ui.label("FileStudio itself", "card-title"),
                new HBox(8, appCheck, appDownload, appInstall), appStatus);
        return f.tab("Updates", "Updates are downloaded and installed by a separate updater program. Modules update one by one; "
                + "an app update replaces everything. Every file is checked against its published size and SHA-256 before use, "
                + "which catches damaged downloads. Nothing is checked until you set a source. "
                + "Updated modules are used after a restart. Three months after an install or update, FileStudio requires an app update check.");
    }

    private static void background(Runnable r) {
        Thread t = new Thread(r, "updates-ui");
        t.setDaemon(true);
        t.start();
    }

    private Tab repositories() {
        Form f = new Form(null);
        f.row("Repositories", Ui.label("None configured. Repository management arrives in Phase 7.", "muted"));
        return f.tab("Repositories", null);
    }

    private Tab privacy() {
        var telemetry = context.telemetry();
        Form f = new Form("privacy");
        f.check("Share anonymous usage statistics", TelemetryService.ENABLED);
        Label status = Ui.label(telemetry.statusText(), "muted");
        status.setId("telemetry-status");
        status.setWrapText(true);
        f.row("Right now", status);
        TextArea preview = new TextArea();
        preview.setId("telemetry-preview");
        preview.setEditable(false);
        preview.setPrefRowCount(12);
        preview.setPromptText("Press the button to see exactly what the next upload would contain.");
        Button show = new Button("View what is collected");
        show.setId("telemetry-show");
        show.setOnAction(e -> {
            preview.setText(telemetry.preview());
            status.setText(telemetry.statusText());
        });
        Button reset = new Button("Reset the random installation ID");
        reset.setId("telemetry-reset-id");
        reset.setOnAction(e -> {
            telemetry.resetId();
            preview.setText(telemetry.preview());
            status.setText(telemetry.statusText());
        });
        refreshers.add(() -> Platform.runLater(() -> status.setText(telemetry.statusText())));
        f.extra(Ui.label("What is collected, and what is not", "card-title"),
                Ui.label("Only if the box above is ticked (it is off until you tick it). Collected: a random ID made on this "
                        + "computer (not tied to you or your hardware), the FileStudio version, your operating system "
                        + "family, your time zone name (a rough region), that FileStudio started, which module ids ran and "
                        + "whether they completed, failed or were cancelled, whether updates and marketplace installs "
                        + "worked, and the type name of a crash. Never: file names, folder paths, folder contents, file "
                        + "contents, passwords, job inputs or arguments, or error messages. Nothing in FileStudio needs "
                        + "this to work. Resetting the ID makes you a new anonymous installation.", "muted"),
                new HBox(8, show, reset), preview,
                Ui.label("Your data is stored in " + context.dataDir(), "muted"));
        return f.tab("Privacy", null);
    }

    private Tab about() {
        Form f = new Form(null);
        f.row("FileStudio", Ui.label(FileStudioApp.VERSION + " · Apache License 2.0", "muted"));
        Button licences = new Button("Open Source Licenses");
        licences.setId("licenses-button");
        licences.setOnAction(e -> openLicences());
        f.row("Third-party software", licences);
        if (onboarding != null) {
            Button changes = new Button("What's new");
            changes.setId("whats-new-button");
            changes.setOnAction(e -> onboarding.showWhatsNew(true));
            Button setup = new Button("Run the first-time setup again");
            setup.setId("setup-again-button");
            setup.setOnAction(e -> onboarding.showSetup());
            f.row("Versions", new HBox(8, changes, setup));
        }
        Button github = new Button("View this project on GitHub");
        github.setId("view-on-github-button");
        github.setOnAction(e -> openLink(ExternalLinks.PROJECT_URL));
        Button donate = new Button("Donate");
        donate.setId("donate-button");
        donate.setOnAction(e -> openLink(ExternalLinks.DONATE_URL));
        f.row("Project", new HBox(8, github, donate));
        return f.tab("About", null);
    }

    private void openLicences() {
        String url = ExternalLinks.OPEN_SOURCE_LICENSES_URL;
        if (ExternalLinks.isPlaceholder(url)) {
            toasts.show(Toasts.Severity.WARNING, "The licences page address has not been set yet. "
                    + "See THIRD_PARTY_LICENSES.md.");
            return;
        }
        openLink(url);
    }

    private void openLink(String url) {
        ExternalLinks.open(url, failed -> Platform.runLater(() -> {
            Alert alert = new Alert(Alert.AlertType.INFORMATION, failed,
                    new ButtonType("Copy link"), ButtonType.CLOSE);
            alert.setHeaderText("Could not open a browser");
            alert.showAndWait().filter(b -> b != ButtonType.CLOSE).ifPresent(b -> {
                ClipboardContent content = new ClipboardContent();
                content.putString(failed);
                Clipboard.getSystemClipboard().setContent(content);
            });
        }));
    }

    private static Map<String, String> options(String... pairs) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            map.put(pairs[i], pairs[i + 1]);
        }
        return map;
    }

    private static String validColour(String value) {
        return value.matches("#[0-9a-fA-F]{6}") ? value : "#2563eb";
    }

    private static String hex(Color c) {
        return String.format("#%02x%02x%02x", (int) Math.round(c.getRed() * 255),
                (int) Math.round(c.getGreen() * 255), (int) Math.round(c.getBlue() * 255));
    }

    /** A two-column form bound to settings keys. Control ids equal the keys. */
    private final class Form {
        private final GridPane grid = new GridPane();
        private final VBox body = new VBox(grid);
        private final List<String> keys = new ArrayList<>();
        private final String prefix;
        private int rows;

        Form(String prefix) {
            this.prefix = prefix;
            grid.getStyleClass().add("form");
            body.getStyleClass().add("form-body");
        }

        void row(String label, Node control) {
            grid.addRow(rows++, Ui.label(label, "form-label"), control);
        }

        void extra(Node... nodes) {
            body.getChildren().addAll(nodes);
        }

        void check(String label, String key) {
            CheckBox box = new CheckBox();
            box.setId(key);
            box.setAccessibleText(label);
            bind(key, () -> box.setSelected(settings.getBoolean(key)));
            box.setOnAction(e -> settings.set(key, box.isSelected()));
            row(label, box);
        }

        void choice(String label, String key, Map<String, String> options) {
            ComboBox<String> combo = new ComboBox<>();
            combo.setId(key);
            combo.getItems().addAll(options.keySet());
            combo.setConverter(new StringConverter<>() {
                @Override
                public String toString(String value) {
                    return value == null ? "" : options.getOrDefault(value, value);
                }

                @Override
                public String fromString(String text) {
                    return text;
                }
            });
            bind(key, () -> combo.setValue(settings.get(key)));
            combo.setOnAction(e -> {
                if (combo.getValue() != null) {
                    settings.set(key, combo.getValue());
                }
            });
            row(label, combo);
        }

        void number(String label, String key, int min, int max) {
            Spinner<Integer> spinner = new Spinner<>(min, max, settings.getInt(key, min, max));
            spinner.setId(key);
            bind(key, () -> spinner.getValueFactory().setValue(settings.getInt(key, min, max)));
            SpinnerValueFactory<Integer> factory = spinner.getValueFactory();
            factory.valueProperty().addListener((obs, old, now) -> settings.set(key, String.valueOf(now)));
            row(label, spinner);
        }

        void text(String label, String key) {
            TextField field = new TextField();
            field.setId(key);
            field.setPrefColumnCount(30);
            bind(key, () -> {
                if (!field.isFocused()) {
                    field.setText(settings.get(key));
                }
            });
            field.textProperty().addListener((obs, old, now) -> settings.set(key, now));
            row(label, field);
        }

        void folder(String label, String key) {
            TextField field = new TextField();
            field.setId(key);
            field.setEditable(false);
            field.setPromptText("Not set");
            field.setPrefColumnCount(30);
            bind(key, () -> field.setText(settings.get(key)));
            Button choose = new Button("Choose…");
            choose.setOnAction(e -> Pickers.folder(choose.getScene().getWindow(), label, settings.get(key), settings)
                    .ifPresent(path -> settings.set(key, path)));
            Button clear = new Button("Clear");
            clear.setOnAction(e -> settings.reset(key));
            HBox row = new HBox(field, choose, clear);
            row.getStyleClass().add("row");
            row.setAlignment(Pos.CENTER_LEFT);
            row(label, row);
        }

        private void bind(String key, Runnable refresh) {
            keys.add(key);
            refresh.run();
            refreshers.add(refresh);
        }

        Tab tab(String title, String note) {
            if (note != null) {
                body.getChildren().add(0, Ui.label(note, "note"));
            }
            if (prefix != null && !keys.isEmpty()) {
                Button reset = new Button("Reset " + title.toLowerCase(java.util.Locale.ROOT) + " to defaults");
                reset.setId("reset-" + prefix);
                reset.setOnAction(e -> List.copyOf(keys).forEach(settings::reset));
                body.getChildren().add(reset);
            }
            javafx.scene.control.ScrollPane scroll = new javafx.scene.control.ScrollPane(body);
            scroll.setFitToWidth(true);
            scroll.getStyleClass().add("page-scroll");
            return new Tab(title, scroll);
        }
    }
}
