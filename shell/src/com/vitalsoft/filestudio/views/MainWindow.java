package com.vitalsoft.filestudio.views;

import com.vitalsoft.filestudio.application.AppContext;
import com.vitalsoft.filestudio.models.ModuleInfo;
import com.vitalsoft.filestudio.models.TabState;
import com.vitalsoft.filestudio.modules.ModuleTab;
import com.vitalsoft.filestudio.modules.ModuleView;
import com.vitalsoft.filestudio.navigation.Page;
import com.vitalsoft.filestudio.navigation.Sidebar;
import com.vitalsoft.filestudio.runtime.ModuleDescriptor;
import com.vitalsoft.filestudio.notifications.PopupPresenter;
import com.vitalsoft.filestudio.notifications.Toasts;
import com.vitalsoft.filestudio.settings.SettingsView;
import com.vitalsoft.filestudio.tabs.ShellTab;
import com.vitalsoft.filestudio.tabs.TabManager;
import com.vitalsoft.filestudio.onboarding.Onboarding;
import com.vitalsoft.filestudio.themes.ThemeManager;
import javafx.application.Platform;
import javafx.fxml.FXML;
import javafx.fxml.FXMLLoader;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.geometry.Rectangle2D;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressBar;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.ToolBar;
import javafx.scene.control.Tooltip;
import javafx.scene.input.KeyCombination;
import javafx.scene.input.TransferMode;
import javafx.scene.layout.StackPane;
import javafx.stage.Screen;
import javafx.stage.Stage;

import java.io.File;
import java.io.IOException;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/** The application window: wires the frame to navigation, tabs and services. */
public final class MainWindow {
    private static final Logger LOG = Logger.getLogger(MainWindow.class.getName());

    @FXML private StackPane root;
    @FXML private ToolBar toolbar;
    @FXML private Button sidebarButton;
    @FXML private Button openFolderButton;
    @FXML private Button themeButton;
    @FXML private Button settingsButton;
    @FXML private Button shareButton;
    @FXML private Button watchButton;
    @FXML private Button ignoreButton;
    @FXML private StackPane sidebarHolder;
    @FXML private TabPane workspace;
    @FXML private Label statusLabel;
    @FXML private Label folderLabel;
    @FXML private ProgressBar activityBar;
    @FXML private Label jobsLabel;

    private final AppContext context;
    private final Stage stage;
    private final ThemeManager themes;
    private final Toasts toasts;
    private final Pages pages;
    private PopupPresenter popups;
    private com.vitalsoft.filestudio.notifications.SystemNotifier systemNotifier;
    private Onboarding onboarding;
    private com.vitalsoft.filestudio.onboarding.ExpiryGate expiryGate;
    private final com.vitalsoft.filestudio.services.ExpiryPolicy expiryPolicy;
    private Sidebar sidebar;
    private TabManager tabs;
    private String currentFolder = "";

    public MainWindow(AppContext context, Stage stage) throws IOException {
        this(context, stage, new ThemeManager(context.settings()));
    }

    public MainWindow(AppContext context, Stage stage, ThemeManager themes) throws IOException {
        this.context = context;
        this.stage = stage;
        this.themes = themes;
        this.expiryPolicy = new com.vitalsoft.filestudio.services.ExpiryPolicy(context.settings(), java.time.Clock.systemDefaultZone());
        this.toasts = new Toasts(() -> context.settings().getBoolean("appearance.animations"));
        this.pages = new Pages(context, this::openModule, this::useFolder, this::busy, this::openPage);

        FXMLLoader loader = new FXMLLoader(getClass().getResource("/fxml/main.fxml"));
        loader.setController(this);
        loader.load();
        build();
    }

    private void build() {
        sidebar = new Sidebar(this::openPage);
        sidebarHolder.getChildren().add(sidebar);
        sidebar.setCollapsed(context.settings().getBoolean("appearance.sidebarCollapsed"));

        StackPane.setAlignment(toasts, Pos.BOTTOM_RIGHT);
        StackPane.setMargin(toasts, new Insets(0, 16, 40, 0));
        toasts.setMaxSize(StackPane.USE_PREF_SIZE, StackPane.USE_PREF_SIZE);
        root.getChildren().add(toasts);

        tabs = new TabManager(workspace, this::confirmAbandonJob);
        tabs.onSelectionChanged(this::tabSelected);

        iconButton(sidebarButton, "menu", "Toggle sidebar");
        iconButton(themeButton, "theme", "Switch light or dark theme");
        iconButton(settingsButton, "settings", "Settings (Ctrl+,)");
        watchButton.setGraphic(Icons.of("watch"));
        watchButton.setTooltip(new Tooltip("Watch folders and get alerts about large or sensitive changes"));
        ignoreButton.setGraphic(Icons.of("ignore"));
        ignoreButton.setTooltip(new Tooltip("Names and folders to skip"));
        shareButton.setGraphic(Icons.of("share"));
        shareButton.setTooltip(new Tooltip("Share folders with other devices on your network"));
        shareButton.setOnAction(e -> openPage(Page.FILE_SHARE));
        watchButton.setOnAction(e -> openPage(Page.WATCH_LIST));
        ignoreButton.setOnAction(e -> openPage(Page.IGNORE_LIST));
        openFolderButton.setGraphic(Icons.of("folder"));
        openFolderButton.setTooltip(new Tooltip("Open a folder (Ctrl+O)"));

        sidebarButton.setOnAction(e -> context.settings().set("appearance.sidebarCollapsed",
                !context.settings().getBoolean("appearance.sidebarCollapsed")));
        themeButton.setOnAction(e -> context.settings().set("appearance.theme", themes.isDark() ? "light" : "dark"));
        settingsButton.setOnAction(e -> openPage(Page.SETTINGS));
        openFolderButton.setOnAction(e -> chooseFolder());
        context.settings().addListener(key -> {
            if (key.equals("appearance.sidebarCollapsed")) {
                sidebar.setCollapsed(context.settings().getBoolean(key));
            }
        });

        Scene scene = new Scene(root, 1100, 720);
        themes.register(scene);
        shortcut(scene, "Shortcut+O", this::chooseFolder);
        shortcut(scene, "Shortcut+W", () -> tabs.closeSelected());
        shortcut(scene, "Shortcut+Comma", () -> openPage(Page.SETTINGS));
        scene.setOnDragOver(e -> {
            if (e.getDragboard().hasFiles() && e.getDragboard().getFiles().get(0).isDirectory()) {
                e.acceptTransferModes(TransferMode.COPY);
            }
            e.consume();
        });
        scene.setOnDragDropped(e -> {
            boolean ok = e.getDragboard().hasFiles() && e.getDragboard().getFiles().get(0).isDirectory();
            if (ok) {
                useFolder(e.getDragboard().getFiles().get(0).getAbsolutePath());
            }
            e.setDropCompleted(ok);
            e.consume();
        });

        popups = new PopupPresenter(context.settings(), themes::register, themes::unregister);
        systemNotifier = new com.vitalsoft.filestudio.notifications.SystemNotifier(context.services(), context.settings(), popups,
                () -> stage.isShowing() && !stage.isIconified(), javafx.application.Platform::runLater);
        context.notifications().setPresenter(systemNotifier);
        context.watcher().setOpener(() -> Platform.runLater(() -> openPage(Page.WATCH_LIST)));
        context.reminders().setOpener(target -> Platform.runLater(() -> {
            if (target.equals("watch-list")) {
                openPage(Page.WATCH_LIST);
                return;
            }
            ModuleInfo module = context.registry().module(target);
            if (module != null) {
                openModule(module);
            }
        }));
        context.cleanup().setOpener(() -> Platform.runLater(() -> {
            ModuleInfo cleanup = context.registry().module("cleanup");
            if (cleanup != null) {
                openModule(cleanup);
            }
        }));

        onboarding = new Onboarding(context, stage, themes::register, themes::unregister);
        expiryPolicy.recordRun(com.vitalsoft.filestudio.application.FileStudioApp.VERSION);
        expiryGate = new com.vitalsoft.filestudio.onboarding.ExpiryGate(context, expiryPolicy, stage, themes::register,
                themes::unregister, javafx.application.Platform::exit);
        stage.setTitle("FileStudio");
        try (java.io.InputStream icon = MainWindow.class.getResourceAsStream("/icon.png")) {
            if (icon != null) {
                stage.getIcons().add(new javafx.scene.image.Image(icon)); // Linux taskbars and alt-tab use this one
            }
        } catch (java.io.IOException ignored) {
            // no icon is not an error
        }
        stage.setScene(scene);
        stage.setMinWidth(760);
        stage.setMinHeight(500);
        stage.focusedProperty().addListener((obs, old, focused) -> {
            if (focused) {
                themes.refreshSystemTheme();
            }
        });
        stage.setOnHidden(e -> {
            if (background == null || !background.installed()) {
                popups.closeAll(); // With a tray icon, alerts must still appear while the window is hidden.
            }
            List.copyOf(moduleWindows.keySet()).forEach(Stage::close);
        });
        stage.setOnCloseRequest(e -> {
            if (background != null && background.hideOnClose()) {
                // Jobs, the watcher and the schedules keep running, so there is nothing to confirm.
                e.consume();
                saveState();
                stage.hide();
                background.hidden();
                return;
            }
            int running = context.jobs().activeCount();
            if (running > 0) {
                if (!confirm("Exit FileStudio?", "Running jobs (" + running + ") will be cancelled.")) {
                    e.consume();
                }
            } else if (context.settings().getBoolean("general.confirmExit") && !confirm("Exit FileStudio?", "")) {
                e.consume();
            }
            if (!e.isConsumed() && background != null && background.installed()) {
                // The tray icon keeps the process alive after the last window closes, so end it here.
                Platform.runLater(Platform::exit);
            }
        });
        context.jobs().addCountListener(count -> Platform.runLater(() -> {
            jobsLabel.setText(count == 0 ? "No active jobs" : count == 1 ? "1 active job" : count + " active jobs");
            runningJobs = count;
            updateActivityBar();
        }));
        restoreBounds();
        openInitialTabs();
        themes.refreshSystemTheme();
        status("Ready");
    }

    public void show() {
        stage.show();
    }

    private volatile com.vitalsoft.filestudio.application.BackgroundMode background;

    public void setBackground(com.vitalsoft.filestudio.application.BackgroundMode background) {
        this.background = background;
    }

    /** Brings the window back, whether it was hidden to the tray, minimised or behind others. */
    public void bringForward() {
        if (!stage.isShowing()) {
            stage.show();
        }
        stage.setIconified(false);
        stage.toFront();
        stage.requestFocus();
        expiryGate.showIfDue();
    }

    /** Shows the forced three-month update check if it is due. */
    public com.vitalsoft.filestudio.onboarding.ExpiryGate expiryGate() {
        return expiryGate;
    }

    private void openInitialTabs() {
        openPage(Page.HOME);
        if (!"restore".equals(context.settings().get("general.startup"))) {
            return;
        }
        List<TabState> saved;
        try {
            saved = context.session().load();
        } catch (SQLException e) {
            LOG.log(Level.WARNING, "Could not restore tabs", e);
            toasts.show(Toasts.Severity.WARNING, "Your previous tabs could not be restored.");
            return;
        }
        TabState selected = null;
        for (TabState state : saved) {
            if (state.selected()) {
                selected = state;
            }
            if ("page".equals(state.kind()) && Page.byId(state.target()) != null) {
                openPage(Page.byId(state.target()));
            } else if ("module".equals(state.kind())) {
                ModuleInfo module = context.registry().module(state.target());
                // Unknown ids (for example a removed module) are skipped.
                if (module != null && isAvailable(module)) {
                    addModuleTab(module, state.folder());
                }
            }
        }
        if (selected != null) {
            TabState want = selected;
            tabs.selectFirst(s -> s.kind().equals(want.kind()) && s.target().equals(want.target())
                    && s.folder().equals(want.folder()));
        }
    }

    public void openPage(Page page) {
        if (tabs.selectFirst(s -> s.kind().equals("page") && s.target().equals(page.id()))) {
            return;
        }
        Runnable onDispose = page == Page.HOME ? pages::disposeHome : () -> { };
        WatchListView watchView = page == Page.WATCH_LIST ? new WatchListView(context) : null;
        IgnoreListView ignoreView = page == Page.IGNORE_LIST ? new IgnoreListView(context) : null;
        FileShareView shareView = page == Page.FILE_SHARE ? new FileShareView(context) : null;
        if (shareView != null) {
            onDispose = shareView::dispose;
        }
        if (watchView != null) {
            onDispose = watchView::dispose;
        }
        if (ignoreView != null) {
            onDispose = ignoreView::dispose;
        }
        ActivityView activity = page == Page.ACTIVITY ? new ActivityView(context) : null;
        if (activity != null) {
            onDispose = activity::dispose;
        }
        MarketplaceView marketView = page == Page.MARKETPLACE ? new MarketplaceView(context, toasts) : null;
        if (marketView != null) {
            onDispose = marketView::dispose;
        }
        SettingsView settingsView = page == Page.SETTINGS ? new SettingsView(context, toasts, onboarding) : null;
        if (settingsView != null) {
            onDispose = settingsView::dispose;
        }
        Node content = switch (page) {
            case HOME -> pages.home();
            case FILE_TOOLS, ORGANIZE, SCAN, ARCHIVES -> pages.category(page);
            case INSTALLED -> pages.installed();
            case MARKETPLACE -> marketView.build();
            case ACTIVITY -> activity.build();
            case SETTINGS -> settingsView.build();
            case WATCH_LIST -> watchView.build();
            case IGNORE_LIST -> ignoreView.build();
            case FILE_SHARE -> shareView.build();
        };
        tabs.open(new PageTab(page, content, onDispose), page != Page.HOME);
        sidebar.select(page);
    }

    /** A disabled installed module may not be opened. Planned modules open as placeholders. */
    private boolean isAvailable(ModuleInfo module) {
        return context.registry().descriptor(module.id()) == null || context.registry().isEnabled(module.id());
    }

    /** The first-time setup and what's-new windows. */
    public Onboarding onboarding() {
        return onboarding;
    }

    public void openModule(ModuleInfo module) {
        var blocked = context.marketplace().blockedReason(module.id());
        if (blocked.isPresent()) {
            toasts.show(Toasts.Severity.WARNING, module.name() + " is blocked by the marketplace: " + blocked.get());
            return;
        }
        if (!isAvailable(module)) {
            toasts.show(Toasts.Severity.WARNING, module.name() + " is disabled. Enable it under Installed Modules.");
            return;
        }
        if (ModuleInfo.STANDALONE_WINDOW.equals(module.mode())) {
            openWindow(module);
            return;
        }
        if (!module.multipleTabs()
                && tabs.selectFirst(s -> s.kind().equals("module") && s.target().equals(module.id()))) {
            return;
        }
        addModuleTab(module, currentFolder);
        status("Opened " + module.name());
    }

    private ModuleTab createModuleTab(ModuleInfo module, String folder, Consumer<String> onFolder) {
        ModuleDescriptor descriptor = context.registry().descriptor(module.id());
        return descriptor == null
                ? new ModulePlaceholderTab(module, folder, context.settings(), onFolder)
                : new ModuleView(context, descriptor, module.icon(), folder, toasts, onFolder);
    }

    private final Map<Stage, String> moduleWindows = new LinkedHashMap<>();

    private void openWindow(ModuleInfo module) {
        if (!module.multipleTabs()) {
            for (Map.Entry<Stage, String> open : moduleWindows.entrySet()) {
                if (open.getValue().equals(module.id())) {
                    open.getKey().toFront();
                    return;
                }
            }
        }
        Stage window = new Stage();
        ModuleTab view = createModuleTab(module, currentFolder, context.recentFolders()::add);
        StackPane frame = new StackPane(view.content());
        frame.getStyleClass().add("app");
        Scene scene = new Scene(frame, 760, 520);
        themes.register(scene);
        window.setTitle(module.name() + " – FileStudio");
        window.setScene(scene);
        window.setOnCloseRequest(e -> {
            if (view.hasActiveJob() && !confirmAbandonJob(view)) {
                e.consume();
            }
        });
        window.setOnHidden(e -> {
            themes.unregister(scene);
            moduleWindows.remove(window);
            view.dispose();
        });
        moduleWindows.put(window, module.id());
        window.show();
    }

    public Set<Stage> moduleWindows() {
        return Set.copyOf(moduleWindows.keySet());
    }

    private void addModuleTab(ModuleInfo module, String folder) {
        ModuleTab[] holder = new ModuleTab[1];
        Tab[] tab = new Tab[1];
        Runnable retitle = () -> {
            if (tab[0] != null) {
                tab[0].setText(holder[0].title());
                if (tab[0].isSelected()) {
                    folderLabel.setText(holder[0].folder());
                }
            }
        };
        holder[0] = createModuleTab(module, folder, path -> {
            context.recentFolders().add(path);
            retitle.run();
        });
        tab[0] = tabs.open(holder[0], true);
        if (holder[0] instanceof ModuleView view) {
            view.onTitleChanged(retitle);
        }
    }

    /** Makes a folder the starting point for tools opened from now on. */
    public void useFolder(String path) {
        if (!new File(path).isDirectory()) {
            toasts.show(Toasts.Severity.ERROR, "That folder is no longer available: " + path);
            return;
        }
        currentFolder = path;
        context.recentFolders().add(path);
        folderLabel.setText(path);
        status("Folder selected");
        toasts.show(Toasts.Severity.INFO, "New tool tabs will start in " + path);
    }

    private void chooseFolder() {
        Pickers.folder(stage, "Open folder", currentFolder, context.settings()).ifPresent(this::useFolder);
    }

    private void tabSelected(ShellTab tab) {
        if (tab instanceof PageTab page) {
            sidebar.select(page.page());
            folderLabel.setText(currentFolder);
        } else if (tab instanceof ModuleTab module) {
            sidebar.select(null);
            folderLabel.setText(module.folder());
        }
    }

    public void saveState() {
        context.session().save(tabs.states());
        // A maximised or minimised window does not report its normal bounds.
        context.settings().set("window.maximized", stage.isMaximized());
        if (!stage.isMaximized() && !stage.isIconified() && !Double.isNaN(stage.getX())) {
            context.settings().set("window.bounds", String.format(java.util.Locale.ROOT, "%.0f,%.0f,%.0f,%.0f",
                    stage.getX(), stage.getY(), stage.getWidth(), stage.getHeight()));
        }
    }

    private void restoreBounds() {
        String[] parts = context.settings().get("window.bounds").split(",");
        if (parts.length == 4) {
            try {
                double x = Double.parseDouble(parts[0]);
                double y = Double.parseDouble(parts[1]);
                double w = Double.parseDouble(parts[2]);
                double h = Double.parseDouble(parts[3]);
                // Ignore positions on a monitor that is no longer connected.
                if (!Screen.getScreensForRectangle(new Rectangle2D(x, y, w, h)).isEmpty()) {
                    stage.setX(x);
                    stage.setY(y);
                    stage.setWidth(w);
                    stage.setHeight(h);
                }
            } catch (IllegalArgumentException e) {
                LOG.log(Level.WARNING, "Ignoring stored window bounds", e);
            }
        }
        stage.setMaximized(context.settings().getBoolean("window.maximized"));
    }

    private boolean confirmAbandonJob(ShellTab tab) {
        return confirm("Close " + tab.title() + "?", "Its running job will be cancelled.");
    }

    private boolean confirm(String header, String detail) {
        Alert alert = new Alert(Alert.AlertType.CONFIRMATION, detail, ButtonType.OK, ButtonType.CANCEL);
        alert.initOwner(stage);
        alert.setHeaderText(header);
        return alert.showAndWait().filter(b -> b == ButtonType.OK).isPresent();
    }

    private int busyCount;
    private int runningJobs;

    /** Shows the status-bar activity indicator while any background task runs. */
    public void busy(boolean started) {
        busyCount = Math.max(0, busyCount + (started ? 1 : -1));
        updateActivityBar();
    }

    private void updateActivityBar() {
        boolean active = busyCount > 0 || runningJobs > 0;
        activityBar.setVisible(active);
        activityBar.setManaged(active);
    }

    private void status(String text) {
        statusLabel.setText(text);
    }

    private static void iconButton(Button button, String icon, String tip) {
        button.setGraphic(Icons.of(icon));
        button.setTooltip(new Tooltip(tip));
        button.getStyleClass().add("icon-button");
    }

    private static void shortcut(Scene scene, String keys, Runnable action) {
        scene.getAccelerators().put(KeyCombination.keyCombination(keys), action);
    }

    public TabManager tabs() { return tabs; }
    public Sidebar sidebar() { return sidebar; }
    public Toasts toasts() { return toasts; }
    public PopupPresenter popups() { return popups; }
    public Stage stage() { return stage; }
}
