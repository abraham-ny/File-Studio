package com.vitalsoft.filestudio.views;

import com.vitalsoft.filestudio.application.AppContext;
import com.vitalsoft.filestudio.application.FileStudioApp;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Label;
import javafx.scene.control.TextField;
import javafx.scene.control.RadioButton;
import javafx.stage.Stage;
import javafx.stage.Window;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static com.vitalsoft.filestudio.views.ShellUiTest.onUi;
import static com.vitalsoft.filestudio.views.ShellUiTest.ui;
import static com.vitalsoft.filestudio.views.ShellUiTest.window;
import static org.junit.jupiter.api.Assertions.*;

/** The first-time setup, the what's-new window and the settings tab, through the real window. */
@EnabledIf("com.vitalsoft.filestudio.views.ShellUiTest#hasDisplay")
class OnboardingUiTest {
    @TempDir Path dir;

    @BeforeAll
    static void startToolkit() throws Exception {
        ShellUiTest.startToolkit();
    }

    /** Finds a control in any open window, since the dialogs are windows of their own. */
    /** The main window of the running test; other tests may have left windows open and must not be touched. */
    private static volatile Stage main;

    private static boolean mine(Window w) {
        return w == main || (w instanceof Stage s && s.getOwner() == main);
    }

    private static Node any(String id) {
        for (Window w : Window.getWindows()) {
            if (mine(w) && w.isShowing() && w.getScene() != null) {
                Node n = find(w.getScene().getRoot(), id);
                if (n != null) {
                    return n;
                }
            }
        }
        return null;
    }

    /** By id, without CSS selector rules (ids such as reminders.enabled contain a dot). */
    private static Node find(Node node, String id) {
        if (id.equals(node.getId())) {
            return node;
        }
        java.util.List<Node> children = node instanceof javafx.scene.Parent p ? p.getChildrenUnmodifiable() : java.util.List.of();
        if (node instanceof javafx.scene.control.TabPane tabs) {
            // Content of tabs that were never opened is not part of the scene yet; look inside every tab.
            for (javafx.scene.control.Tab t : tabs.getTabs()) {
                if (t.getContent() != null) {
                    Node n = find(t.getContent(), id);
                    if (n != null) {
                        return n;
                    }
                }
            }
        }
        for (Node child : children) {
            Node n = find(child, id);
            if (n != null) {
                return n;
            }
        }
        return null;
    }

    private static void await(String what, java.util.concurrent.Callable<Boolean> done) throws Exception {
        long end = System.currentTimeMillis() + 30_000;
        while (!done.call()) {
            assertTrue(System.currentTimeMillis() < end, "timed out waiting for " + what);
            Thread.sleep(100);
        }
    }

    private static void awaitNode(String id) throws Exception {
        long end = System.currentTimeMillis() + 10_000;
        while (onUi(() -> any(id)) == null) {
            assertTrue(System.currentTimeMillis() < end, "timed out waiting for " + id);
            Thread.sleep(50);
        }
    }

    @org.junit.jupiter.api.AfterEach
    void closeDialogs() throws Exception {
        ui(() -> new java.util.ArrayList<>(Window.getWindows()).forEach(w -> {
            if (mine(w) && w instanceof Stage s && s.isShowing() && s.getOwner() != null) {
                s.close();
            }
        }));
    }

    private static Stage dialog(String title) {
        return Window.getWindows().stream().filter(w -> mine(w) && w instanceof Stage s && s.isShowing() && title.equals(s.getTitle()))
                .map(w -> (Stage) w).findFirst().orElse(null);
    }

    private static void shot(Stage stage, Path file) throws Exception {
        Thread.sleep(600);
        ShellUiTest.writePng(onUi(() -> stage.getScene().snapshot(null)), file);
    }

    @Test
    void firstRunWizardAppliesChoicesAsTheyAreMadeAndRecordsCompletion() throws Exception {
        String shots = System.getProperty("filestudio.screenshots");
        try (AppContext c = AppContext.open(dir.resolve("data"))) {
            MainWindow w = window(c, false);
            main = w.stage();
            ui(() -> w.onboarding().startupFlow());
            Stage wizard = onUi(() -> dialog("FileStudio setup"));
            assertNotNull(wizard, "a new install starts with the setup");
            ui(() -> {
                assertEquals("Welcome to FileStudio", ((Label) any("wizard-title")).getText());
                assertTrue(((Button) any("wizard-back")).isDisabled());
            });
            if (shots != null) {
                shot(wizard, Files.createDirectories(Path.of(shots)).resolve("wizard-1-welcome.png"));
            }
            ui(() -> ((Button) any("wizard-next")).fire());
            ui(() -> {
                assertEquals("Choose a look", ((Label) any("wizard-title")).getText());
                ((RadioButton) any("wizard-theme-dark")).fire();
                assertEquals("dark", c.settings().get("appearance.theme"));
                ((Button) any("wizard-next")).fire();
                assertEquals("Notifications and reminders", ((Label) any("wizard-title")).getText());
                ((RadioButton) any("wizard-reminders-quiet")).fire();
                assertEquals("1", c.settings().get("reminders.perWeek"));
                assertTrue(c.settings().getBoolean("reminders.enabled"));
                ((Button) any("wizard-next")).fire();
                assertEquals("Keep your disk tidy", ((Label) any("wizard-title")).getText());
                ((RadioButton) any("wizard-cleanup-auto")).fire();
                assertEquals("auto", c.settings().get("cleanup.mode"));
            });
            if (shots != null) {
                shot(wizard, Path.of(shots).resolve("wizard-4-cleanup.png"));
            }
            ui(() -> {
                ((Button) any("wizard-next")).fire();
                assertEquals("Watch your folders", ((Label) any("wizard-title")).getText());
                ((Button) any("wizard-next")).fire();
                assertEquals("Keep working in the background", ((Label) any("wizard-title")).getText());
                assertNotNull(any("wizard-background-keep"));
                assertNotNull(any("wizard-background-login"));
                ((Button) any("wizard-next")).fire();
                assertEquals("You are ready", ((Label) any("wizard-title")).getText());
                String summary = ((Label) any("wizard-summary")).getText();
                assertTrue(summary.contains("dark") && summary.contains("done by itself") && summary.contains("at most 1 a week"), summary);
                assertEquals("Finish", ((Button) any("wizard-next")).getText());
                assertFalse(c.settings().getBoolean("app.setupDone"), "not done until finished");
                ((Button) any("wizard-next")).fire();
            });
            assertTrue(c.settings().getBoolean("app.setupDone"));
            assertEquals(FileStudioApp.VERSION, c.settings().get("app.lastSeenVersion"));
            assertNull(onUi(() -> dialog("FileStudio setup")), "the window closes");
            ui(() -> w.onboarding().startupFlow());
            assertNull(onUi(() -> dialog("FileStudio setup")), "it does not come back");
            assertNull(onUi(() -> dialog("What's new")), "nothing new right after setup");
            ui(() -> w.stage().close());
        }
    }

    @Test
    void skippingKeepsTheDefaultsAndClosingCountsAsDone() throws Exception {
        try (AppContext c = AppContext.open(dir.resolve("data"))) {
            MainWindow w = window(c, false);
            main = w.stage();
            ui(() -> w.onboarding().showSetup());
            ui(() -> ((Button) any("wizard-skip")).fire());
            assertTrue(c.settings().getBoolean("app.setupDone"));
            assertEquals("monthly", c.settings().get("cleanup.schedule"));
            assertEquals("ask", c.settings().get("cleanup.mode"), "the safe choice is the default");
            ui(() -> w.stage().close());
        }
    }

    @Test
    void anUpdateShowsWhatIsNewOnceAndSettingsCanReopenIt() throws Exception {
        String shots = System.getProperty("filestudio.screenshots");
        try (AppContext c = AppContext.open(dir.resolve("data"))) {
            c.settings().set("app.setupDone", true);
            c.settings().set("app.lastSeenVersion", "3.0.0-phase5");
            MainWindow w = window(c, false);
            main = w.stage();
            ui(() -> w.onboarding().startupFlow());
            Stage news = onUi(() -> dialog("What's new"));
            assertNotNull(news, "an update shows the changes");
            ui(() -> assertTrue(((Button) any("whats-new-close")).getText().equals("Got it")));
            if (shots != null) {
                shot(news, Files.createDirectories(Path.of(shots)).resolve("whats-new.png"));
            }
            ui(() -> ((Button) any("whats-new-close")).fire());
            assertEquals(FileStudioApp.VERSION, c.settings().get("app.lastSeenVersion"));
            ui(() -> w.onboarding().startupFlow());
            assertNull(onUi(() -> dialog("What's new")), "shown only once per update");

            ui(() -> w.openPage(com.vitalsoft.filestudio.navigation.Page.SETTINGS));
            awaitNode("whats-new-button");
            ui(() -> ((Button) any("whats-new-button")).fire());
            assertNotNull(onUi(() -> dialog("What's new")), "the whole history on demand");
            ui(() -> ((Button) any("whats-new-close")).fire());
            ui(() -> ((Button) any("setup-again-button")).fire());
            assertNotNull(onUi(() -> dialog("FileStudio setup")));
            ui(() -> ((Button) any("wizard-skip")).fire());
            ui(() -> w.stage().close());
        }
    }

    @Test
    void privacyAndServicesTabsShowWhatIsCollectedAndLetThePersonControlIt() throws Exception {
        String shots = System.getProperty("filestudio.screenshots");
        Path data = dir.resolve("data");
        try (AppContext c = AppContext.open(data, java.util.List.of(Path.of(System.getProperty("filestudio.test.modules"))))) {
            c.settings().set("app.setupDone", true);
            c.settings().set("app.lastSeenVersion", FileStudioApp.VERSION);
            MainWindow w = window(c, false);
            main = w.stage();
            ui(() -> w.openPage(com.vitalsoft.filestudio.navigation.Page.SETTINGS));
            awaitNode("settings-tabs");
            ui(() -> {
                javafx.scene.control.TabPane tabs = (javafx.scene.control.TabPane) any("settings-tabs");
                tabs.getTabs().stream().filter(t -> t.getText().equals("Privacy")).findFirst().ifPresent(t -> tabs.getSelectionModel().select(t));
            });
            awaitNode("telemetry-status");
            ui(() -> {
                assertFalse(((CheckBox) any("privacy.telemetry")).isSelected(), "off by default");
                assertTrue(((Label) any("telemetry-status")).getText().startsWith("Off"));
            });
            ui(() -> ((Button) any("telemetry-show")).fire());
            ui(() -> {
                String shown = ((javafx.scene.control.TextArea) any("telemetry-preview")).getText();
                assertTrue(shown.contains("\"events\": []"), shown);
                assertTrue(shown.contains("\"client\""));
            });
            String id = c.settings().get("privacy.installId");
            assertFalse(id.isEmpty());
            ui(() -> ((Button) any("telemetry-reset-id")).fire());
            assertNotEquals(id, c.settings().get("privacy.installId"));
            ui(() -> ((CheckBox) any("privacy.telemetry")).fire());
            assertTrue(c.settings().getBoolean("privacy.telemetry"));
            c.settings().set("telemetry.endpoint", "http://127.0.0.1:9/x"); // never the real server from a test
            await("status shows it is on", () -> onUi(() -> ((Label) any("telemetry-status")).getText().contains("event(s) waiting")));
            if (shots != null) {
                ShellUiTest.shot(w, Files.createDirectories(Path.of(shots)).resolve("settings-privacy.png"));
            }
            ui(() -> {
                javafx.scene.control.TabPane tabs = (javafx.scene.control.TabPane) any("settings-tabs");
                tabs.getTabs().stream().filter(t -> t.getText().equals("Services")).findFirst().ifPresent(t -> tabs.getSelectionModel().select(t));
            });
            awaitNode("services-list");
            ui(() -> assertNotNull(any("service-start-directory-watcher"), "the watcher is a service"));
            ui(() -> assertNotNull(any("service-start-notification-host"), "so is the notification host"));
            ui(() -> {
                @SuppressWarnings("unchecked")
                javafx.scene.control.ComboBox<String> policy = (javafx.scene.control.ComboBox<String>) any("service-policy-notification-host");
                policy.getSelectionModel().select("With FileStudio");
            });
            assertEquals("auto", c.settings().get("services.notification-host.start"));
            if (shots != null) {
                ShellUiTest.shot(w, Files.createDirectories(Path.of(shots)).resolve("settings-services.png"));
            }
            ui(() -> w.stage().close());
        }
    }

    @Test
    void aboutTabHasTheProjectAndDonateButtons() throws Exception {
        String shots = System.getProperty("filestudio.screenshots");
        try (AppContext c = AppContext.open(dir.resolve("data"), java.util.List.of(Path.of(System.getProperty("filestudio.test.modules"))))) {
            c.settings().set("app.setupDone", true);
            c.settings().set("app.lastSeenVersion", FileStudioApp.VERSION);
            MainWindow w = window(c, false);
            main = w.stage();
            ui(() -> w.openPage(com.vitalsoft.filestudio.navigation.Page.SETTINGS));
            awaitNode("settings-tabs");
            ui(() -> {
                javafx.scene.control.TabPane tabs = (javafx.scene.control.TabPane) any("settings-tabs");
                tabs.getTabs().stream().filter(t -> t.getText().equals("About")).findFirst().ifPresent(t -> tabs.getSelectionModel().select(t));
            });
            awaitNode("view-on-github-button");
            ui(() -> {
                assertEquals("View this project on GitHub", ((Button) any("view-on-github-button")).getText());
                assertEquals("Donate", ((Button) any("donate-button")).getText());
            });
            assertEquals("https://github.com/abraham-ny/File-Studio", com.vitalsoft.filestudio.application.ExternalLinks.PROJECT_URL);
            assertEquals("https://ko-fi.com/abrahamny", com.vitalsoft.filestudio.application.ExternalLinks.DONATE_URL);
            if (shots != null) {
                ShellUiTest.shot(w, Files.createDirectories(Path.of(shots)).resolve("settings-about.png"));
            }
            ui(() -> w.stage().close());
        }
    }

    @Test
    void updatesTabChecksAndInstallsFromTheModuleList() throws Exception {
        String updater = System.getProperty("filestudio.test.updater");
        org.junit.jupiter.api.Assumptions.assumeTrue(updater != null, "the updater was not built");
        System.setProperty("filestudio.updater", updater);
        String shots = System.getProperty("filestudio.screenshots");
        try {
            Path data = dir.resolve("data");
            var fx = com.vitalsoft.filestudio.services.UpdateFixture.create(dir, "upd-demo", "1.0.0", "1.1.0", "99.0.0");
            try (AppContext c = AppContext.open(data, java.util.List.of(fx.modulesDir))) {
                c.settings().set("app.setupDone", true);
                c.settings().set("app.lastSeenVersion", FileStudioApp.VERSION);
                MainWindow w = window(c, false);
                main = w.stage();
                ui(() -> w.openPage(com.vitalsoft.filestudio.navigation.Page.SETTINGS));
                awaitNode("settings-tabs");
                ui(() -> {
                    javafx.scene.control.TabPane tabs = (javafx.scene.control.TabPane) any("settings-tabs");
                    tabs.getTabs().stream().filter(t -> t.getText().equals("Updates")).findFirst().ifPresent(t -> tabs.getSelectionModel().select(t));
                });
                awaitNode("update-status");
                for (String hidden : new String[] {"update-modules-repo", "update-app-repo", "update-marketplace-url", "telemetry-endpoint"}) {
                    assertNull(w.stage().getScene().getRoot().lookup("#" + hidden), "addresses are built in and not shown: " + hidden);
                }
                assertEquals("abraham-ny/Studio-Module-Updates", c.settings().get(com.vitalsoft.filestudio.services.UpdateService.MODULES_KEY));
                assertEquals("abraham-ny/File-Studio", c.settings().get(com.vitalsoft.filestudio.services.UpdateService.APP_KEY));
                assertTrue(c.settings().get(com.vitalsoft.filestudio.services.MarketplaceService.URL_KEY).startsWith("https://script.google.com/macros/s/"));
                c.settings().set(com.vitalsoft.filestudio.services.UpdateService.MODULES_KEY, fx.modulesJson.toString()); // tests point at a local file
                ui(() -> ((Button) any("update-check")).fire());
                await("update list", () -> onUi(() -> !((javafx.scene.layout.VBox) any("update-list")).getChildren().isEmpty()));
                ui(() -> {
                    assertTrue(((Label) any("update-status")).getText().contains("1 update"));
                    assertFalse(((Button) any("update-install")).isDisabled());
                });
                if (shots != null) {
                    ShellUiTest.shot(w, Files.createDirectories(Path.of(shots)).resolve("settings-updates.png"));
                }
                ui(() -> ((Button) any("update-install")).fire());
                await("installed", () -> onUi(() -> ((Label) any("update-status")).getText().contains("Restart FileStudio")));
                assertEquals("1.1.0", com.vitalsoft.filestudio.runtime.ModuleDescriptor.scan(java.util.List.of(fx.modulesDir)).modules().get(0).version());
                assertNull(w.stage().getScene().getRoot().lookup("#update-rollback"), "there is no rollback");
                c.settings().set(com.vitalsoft.filestudio.services.UpdateService.APP_KEY, fx.appJson.toString());
                ui(() -> ((Button) any("app-update-check")).fire());
                await("app update found", () -> onUi(() -> ((Label) any("app-update-status")).getText().contains("99.0.0")
                        && !((Button) any("app-update-download")).isDisabled()));
                ui(() -> ((Button) any("app-update-download")).fire());
                await("app downloaded", () -> onUi(() -> ((Label) any("app-update-status")).getText().contains("run that file")));
                ui(() -> w.stage().close());
            }
        } finally {
            System.clearProperty("filestudio.updater");
        }
    }

    private void forcedCheck(String appVersion, boolean expectUpdate) throws Exception {
        String updater = System.getProperty("filestudio.test.updater");
        org.junit.jupiter.api.Assumptions.assumeTrue(updater != null, "the updater was not built");
        System.setProperty("filestudio.updater", updater);
        try {
            Path data = dir.resolve("data");
            var fx = com.vitalsoft.filestudio.services.UpdateFixture.create(dir, "upd-demo", "1.0.0", "1.1.0", appVersion);
            try (AppContext c = AppContext.open(data, java.util.List.of(fx.modulesDir))) {
                c.settings().set("app.setupDone", true);
                c.settings().set("app.lastSeenVersion", FileStudioApp.VERSION);
                c.settings().set(com.vitalsoft.filestudio.services.UpdateService.APP_KEY, fx.appJson.toString());
                MainWindow w = window(c, false);
                main = w.stage();
                ui(() -> assertFalse(w.expiryGate().isShowing(), "a fresh install is not due"));
                c.settings().set(com.vitalsoft.filestudio.services.ExpiryPolicy.INSTALLED_AT, "2020-01-01T00:00:00Z");
                ui(() -> w.bringForward());
                if (expectUpdate) {
                    await("blocked on update", () -> onUi(() -> w.expiryGate().isShowing()
                            && ((Label) any("expiry-message")).getText().contains("99.0.0")));
                    ui(() -> {
                        assertEquals("Download update", ((Button) any("expiry-primary")).getText());
                        assertEquals("Quit FileStudio", ((Button) any("expiry-secondary")).getText());
                    });
                    String shots = System.getProperty("filestudio.screenshots");
                    if (shots != null) {
                        ShellUiTest.shot(w, Files.createDirectories(Path.of(shots)).resolve("forced-update-check.png"));
                    }
                    ui(() -> ((Button) any("expiry-primary")).fire());
                    await("downloaded", () -> onUi(() -> ((Label) any("expiry-message")).getText().contains("downloaded and verified")));
                    assertTrue(c.settings().get(com.vitalsoft.filestudio.services.ExpiryPolicy.LAST_CHECK).isEmpty(),
                            "an available update is not an answered check");
                } else {
                    await("closed when up to date", () -> onUi(() -> !w.expiryGate().isShowing()
                            && !c.settings().get(com.vitalsoft.filestudio.services.ExpiryPolicy.LAST_CHECK).isEmpty()));
                    ui(() -> w.bringForward());
                    ui(() -> assertFalse(w.expiryGate().isShowing(), "not due again after a successful check"));
                }
                ui(() -> w.stage().close());
            }
        } finally {
            System.clearProperty("filestudio.updater");
        }
    }

    @Test
    void forcedCheckBlocksUntilTheUpdateIsDownloaded() throws Exception {
        forcedCheck("99.0.0", true);
    }

    @Test
    void forcedCheckEndsByItselfWhenUpToDate() throws Exception {
        forcedCheck(FileStudioApp.VERSION, false);
    }

    @Test
    void marketplaceShowsSearchesAndSwitchesViews() throws Exception {
        String shots = System.getProperty("filestudio.screenshots");
        try (var fx = new com.vitalsoft.filestudio.services.MarketFixture(); AppContext c = AppContext.open(dir.resolve("data"), java.util.List.of(dir.resolve("modules")))) {
            c.settings().set("app.setupDone", true);
            c.settings().set("app.lastSeenVersion", FileStudioApp.VERSION);
            c.settings().set(com.vitalsoft.filestudio.services.MarketplaceService.URL_KEY, fx.address());
            MainWindow w = window(c, false);
            main = w.stage();
            ui(() -> w.openPage(com.vitalsoft.filestudio.navigation.Page.MARKETPLACE));
            awaitNode("market-flow");
            ui(() -> {
                assertNotNull(any("market-card-zip-tool"));
                assertNotNull(any("market-card-bad-tool"));
                assertTrue(((Label) any("market-blocked-bad-tool")).getText().contains("Contains malware"));
                assertTrue(((Button) any("market-action-bad-tool")).isDisabled(), "banned modules cannot be installed");
                assertTrue(((Button) any("market-action-risky-tool")).isDisabled());
                assertTrue(((Button) any("market-action-future-tool")).isDisabled());
            });
            if (shots != null) {
                ShellUiTest.shot(w, Files.createDirectories(Path.of(shots)).resolve("marketplace-grid.png"));
            }
            ui(() -> ((TextField) any("market-search")).setText("archives"));
            ui(() -> {
                var flow = (javafx.scene.layout.FlowPane) any("market-flow");
                assertEquals(1, flow.getChildren().size(), "search by category word");
                assertNotNull(flow.lookup("#market-card-zip-tool"));
            });
            ui(() -> ((TextField) any("market-search")).setText("dev studio risky"));
            ui(() -> assertEquals(1, ((javafx.scene.layout.FlowPane) any("market-flow")).getChildren().size(), "publisher plus name"));
            ui(() -> ((TextField) any("market-search")).setText(""));
            ui(() -> ((javafx.scene.control.ToggleButton) any("market-list")).setSelected(true));
            ui(() -> {
                assertNull(w.stage().getScene().getRoot().lookup("#market-flow"), "list view has no grid");
                assertNotNull(any("market-card-zip-tool"));
            });
            assertEquals("list", c.settings().get("marketplace.view"));
            if (shots != null) {
                ShellUiTest.shot(w, Files.createDirectories(Path.of(shots)).resolve("marketplace-list.png"));
            }
            ui(() -> w.stage().close());
        }
    }

    @Test
    void cleanupAndReminderSettingsAreEditable() throws Exception {
        String shots = System.getProperty("filestudio.screenshots");
        try (AppContext c = AppContext.open(dir.resolve("data"))) {
            c.settings().set("app.setupDone", true);
            c.settings().set("app.lastSeenVersion", FileStudioApp.VERSION);
            MainWindow w = window(c, false);
            main = w.stage();
            ui(() -> w.openPage(com.vitalsoft.filestudio.navigation.Page.SETTINGS));
            awaitNode("settings-tabs");
            ui(() -> {
                javafx.scene.control.TabPane tabs = (javafx.scene.control.TabPane) any("settings-tabs");
                tabs.getTabs().stream().filter(t -> t.getText().startsWith("Cleanup")).findFirst().ifPresent(t -> tabs.getSelectionModel().select(t));
            });
            ui(() -> {
                assertTrue(((CheckBox) any("cleanup-kind-temp")).isSelected());
                assertFalse(((CheckBox) any("cleanup-kind-trash")).isSelected());
                ((CheckBox) any("cleanup-kind-logs")).fire();
                ((CheckBox) any("cleanup-kind-thumbnails")).fire();
                assertEquals("temp,crash-dumps,logs", c.settings().get("cleanup.categories"));
                ((CheckBox) any("reminders.enabled")).fire();
                assertFalse(c.settings().getBoolean("reminders.enabled"));
            });
            if (shots != null) {
                ShellUiTest.shot(w, Files.createDirectories(Path.of(shots)).resolve("settings-cleanup.png"));
            }
            ui(() -> w.stage().close());
        }
    }
}
