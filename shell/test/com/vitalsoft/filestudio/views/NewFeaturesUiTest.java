package com.vitalsoft.filestudio.views;

import com.vitalsoft.filestudio.application.AppContext;
import com.vitalsoft.filestudio.navigation.Page;
import com.vitalsoft.filestudio.notifications.Notice;
import com.vitalsoft.filestudio.notifications.NotificationPopup;
import com.vitalsoft.filestudio.services.WatchStore;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.TableView;
import javafx.scene.control.TextField;
import javafx.scene.image.WritableImage;
import javafx.scene.paint.Color;
import javafx.stage.StageStyle;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static com.vitalsoft.filestudio.views.ShellUiTest.find;
import static com.vitalsoft.filestudio.views.ShellUiTest.onUi;
import static com.vitalsoft.filestudio.views.ShellUiTest.targets;
import static com.vitalsoft.filestudio.views.ShellUiTest.ui;
import static com.vitalsoft.filestudio.views.ShellUiTest.window;
import static org.junit.jupiter.api.Assertions.*;

/** Popup notifications, Watch List, Ignore List and the dashboard, driven through the real window. */
@EnabledIf("com.vitalsoft.filestudio.views.ShellUiTest#hasDisplay")
class NewFeaturesUiTest {
    @TempDir Path dir;

    @BeforeAll
    static void startToolkit() throws Exception {
        ShellUiTest.startToolkit();
    }

    private static void await(String what, java.util.concurrent.Callable<Boolean> c) throws Exception {
        long end = System.currentTimeMillis() + 15_000;
        while (!onUi(c)) {
            assertTrue(System.currentTimeMillis() < end, "timed out waiting for " + what);
            Thread.sleep(50);
        }
    }

    @Test
    void toolbarOpensWatchAndIgnoreListsAndTheSidebarDoesNotHaveThem() throws Exception {
        try (AppContext c = AppContext.open(dir.resolve("data"))) {
            MainWindow w = window(c, false);
            ui(() -> {
                var scene = w.stage().getScene();
                assertEquals("Watch List", ((Button) scene.lookup("#watchButton")).getText());
                assertEquals("Ignore List", ((Button) scene.lookup("#ignoreButton")).getText());
                ((Button) scene.lookup("#watchButton")).fire();
                ((Button) scene.lookup("#ignoreButton")).fire();
                ((Button) scene.lookup("#watchButton")).fire();
                assertEquals(List.of("home", "watch-list", "ignore-list"), targets(w), "one tab each");
                assertNull(w.sidebar().button(Page.WATCH_LIST));
                w.stage().close();
            });
        }
    }

    @Test
    void watchListManagesFoldersSettingsAndLog() throws Exception {
        Path folder = Files.createDirectory(dir.resolve("watched"));
        try (AppContext c = AppContext.open(dir.resolve("data"))) {
            MainWindow w = window(c, false);
            ui(() -> w.openPage(Page.WATCH_LIST));
            ui(() -> {
                TableView<WatchStore.Entry> folders = find(w, "watch-folders");
                assertTrue(folders.getItems().isEmpty());
                c.watch().addEntry(folder.toString(), true);
            });
            await("folder row", () -> ((TableView<?>) find(w, "watch-folders")).getItems().size() == 1);
            ui(() -> {
                TableView<WatchStore.Entry> folders = find(w, "watch-folders");
                assertTrue(((Button) find(w, "watch-remove")).isDisabled(), "nothing selected");
                folders.getSelectionModel().select(0);
                assertFalse(((Button) find(w, "watch-remove")).isDisabled());
                ((Button) find(w, "watch-pause")).fire();
                assertFalse(c.watch().entries().get(0).enabled());
                ((Button) find(w, "watch-recursive")).fire();
                assertFalse(c.watch().entries().get(0).recursive());

                CheckBox all = find(w, "watch-notify-all");
                all.fire();
                assertTrue(c.settings().getBoolean("watch.notifyAll"));
                TextField large = ((javafx.scene.control.Spinner<?>) find(w, "watch-large-mb")).getEditor();
                assertEquals("500", large.getText());
                ((javafx.scene.control.TextArea) find(w, "watch-sensitive")).setText("a*\nb?");
                ((Button) find(w, "watch-save-sensitive")).fire();
                assertEquals("a*, b?", c.settings().get("watch.sensitive"));

                c.watch().addEvents(List.of(
                        new WatchStore.Event(0, System.currentTimeMillis(), "e", "/x/.env", "created", 3, "sensitive"),
                        new WatchStore.Event(0, System.currentTimeMillis(), "e", "/x/a.txt", "modified", 3, "")));
            });
            await("log rows", () -> ((TableView<?>) find(w, "watch-log")).getItems().size() == 2);
            ui(() -> {
                @SuppressWarnings("unchecked") ComboBox<String> filter = find(w, "watch-filter");
                filter.setValue("Sensitive files");
                filter.getOnAction().handle(null);
            });
            await("filtered log", () -> ((TableView<?>) find(w, "watch-log")).getItems().size() == 1);
            ui(() -> {
                ((Button) find(w, "watch-remove")).fire();
                assertTrue(c.watch().entries().isEmpty());
                w.stage().close();
            });
        }
    }

    @Test
    void ignoreListAddsValidatesAndTriesPaths() throws Exception {
        try (AppContext c = AppContext.open(dir.resolve("data"))) {
            MainWindow w = window(c, false);
            ui(() -> w.openPage(Page.IGNORE_LIST));
            ui(() -> {
                ((TextField) find(w, "ignore-pattern")).setText("*.tmp");
                ((TextField) find(w, "ignore-note")).setText("temp");
                ((Button) find(w, "ignore-add")).fire();
                assertEquals(List.of("*.tmp"), c.watch().activePatterns());
                assertEquals("", ((TextField) find(w, "ignore-pattern")).getText(), "form is cleared");
                ((TextField) find(w, "ignore-pattern")).setText("*");
                ((Button) find(w, "ignore-add")).fire();
                assertTrue(((Label) find(w, "ignore-message")).getText().contains("everything"));
                ((TextField) find(w, "ignore-pattern")).setText("*.TMP");
                ((Button) find(w, "ignore-add")).fire();
                assertTrue(((Label) find(w, "ignore-message")).getText().contains("already"));
                assertEquals(1, c.watch().rules().size());

                ((TextField) find(w, "ignore-try")).setText("/home/me/x.tmp");
                assertTrue(((Label) find(w, "ignore-try-result")).getText().startsWith("Ignored"));
                ((TextField) find(w, "ignore-try")).setText("/home/me/x.txt");
                assertEquals("Not ignored.", ((Label) find(w, "ignore-try-result")).getText());
            });
            await("rule row", () -> ((TableView<?>) find(w, "ignore-rules")).getItems().size() == 1);
            ui(() -> {
                TableView<WatchStore.Rule> table = find(w, "ignore-rules");
                table.getSelectionModel().select(0);
                ((Button) find(w, "ignore-toggle")).fire();
                assertTrue(c.watch().activePatterns().isEmpty());
                ((Button) find(w, "ignore-remove")).fire();
                assertTrue(c.watch().rules().isEmpty());
                w.stage().close();
            });
        }
    }

    @Test
    void storageChartShowsKindsAndItsQuickActionsOpenTheRightTools() throws Exception {
        try (AppContext c = AppContext.open(dir.resolve("data"))) {
            long gb = 1024L * 1024 * 1024;
            c.settings().set("storage.summary", "{\"time\":" + System.currentTimeMillis() + ",\"root\":\"" + dir + "\",\"total\":" + (50 * gb)
                    + ",\"files\":1234,\"bytes\":{\"VIDEOS\":" + (30 * gb) + ",\"IMAGES\":" + (8 * gb) + ",\"AUDIO\":" + (2 * gb)
                    + ",\"DOCUMENTS\":" + (3 * gb) + ",\"ARCHIVES\":" + (4 * gb) + ",\"CODE\":" + gb + ",\"OTHER\":" + (2 * gb) + "}}");
            MainWindow w = window(c, false);
            await("legend", () -> find(w, "legend-videos") != null);
            ui(() -> {
                assertNotNull(find(w, "storage-total"));
                assertEquals(com.vitalsoft.filestudio.services.Sizes.human(50 * gb), ((Label) find(w, "storage-total")).getText());
                assertEquals("Find large videos", ((Button) find(w, "chart-qa-large")).getText());
                assertNotNull(find(w, "chart-qa-cleanup"));
                assertNotNull(find(w, "chart-qa-organize"));
                assertNotNull(find(w, "chart-qa-duplicates"));
            });
            String shots = System.getProperty("filestudio.screenshots");
            if (shots != null) {
                ui(() -> w.stage().getScene().getRoot().lookupAll(".scroll-pane").stream()
                        .filter(n -> n instanceof javafx.scene.control.ScrollPane)
                        .forEach(n -> ((javafx.scene.control.ScrollPane) n).setVvalue(0.12)));
                Thread.sleep(400);
                ShellUiTest.shot(w, java.nio.file.Files.createDirectories(Path.of(shots)).resolve("dashboard-storage-chart.png"));
            }
            ui(() -> {
                ((Button) find(w, "chart-qa-cleanup")).fire();
                assertEquals("cleanup", w.tabs().selected().state(true).target());
                w.openPage(Page.HOME);
            });
            ui(() -> {
                ((Button) find(w, "chart-qa-large")).fire();
                assertEquals("storage-analyzer", w.tabs().selected().state(true).target());
                w.stage().close();
            });
        }
    }

    @Test
    void storageChartOffersAScanBeforeAnythingWasScanned() throws Exception {
        try (AppContext c = AppContext.open(dir.resolve("data"))) {
            MainWindow w = window(c, false);
            await("scan button", () -> find(w, "storage-scan") != null);
            ui(() -> {
                assertNotNull(find(w, "storage-empty"));
                assertNull(w.stage().getScene().getRoot().lookup("#legend-videos"));
                w.stage().close();
            });
        }
    }

    @Test
    void fileShareStartsStopsAndShowsAddressAndQr() throws Exception {
        java.nio.file.Path shared = java.nio.file.Files.createDirectories(dir.resolve("shared"));
        java.nio.file.Files.writeString(shared.resolve("song.mp3"), "la la");
        try (AppContext c = AppContext.open(dir.resolve("data"))) {
            c.settings().set("share.port", "0");
            c.settings().set("share.localName", "");
            c.share().setFolders(List.of(shared.toString()));
            MainWindow w = window(c, false);
            ui(() -> ((Button) find(w, "qa-share")).fire());
            await("page", () -> w.tabs().selected().state(true).target().equals("file-share"));
            ui(() -> {
                assertEquals("Start sharing", ((Button) find(w, "share-toggle")).getText());
                assertEquals(1, ((javafx.scene.control.ListView<?>) find(w, "share-folders")).getItems().size());
                ((Button) find(w, "share-toggle")).fire();
            });
            await("running", () -> c.share().status() == com.vitalsoft.filestudio.services.ShareManager.Status.RUNNING);
            await("key shown", () -> w.stage().getScene().getRoot().lookup("#share-key") != null);
            ui(() -> {
                assertEquals("Stop sharing", ((Button) find(w, "share-toggle")).getText());
                assertTrue(((Button) find(w, "share-add")).isDisable(), "folders cannot change while sharing");
            });
            // The layout with an address and QR code (the test machine may have no network address).
            List<String> qr = java.util.Arrays.asList(QR_SAMPLE.split("\n"));
            assertEquals(29, qr.size());
            String shotsDir = System.getProperty("filestudio.screenshots");
            if (shotsDir != null) {
                javafx.stage.Stage[] stage = new javafx.stage.Stage[1];
                FileShareView[] view = new FileShareView[1];
                ui(() -> {
                    view[0] = new FileShareView(c);
                    javafx.scene.Parent page = (javafx.scene.Parent) view[0].build();
                    page.getStyleClass().add("theme-light");
                    javafx.scene.Scene scene = new javafx.scene.Scene(new javafx.scene.layout.StackPane(page), 1000, 900);
                    scene.getRoot().getStyleClass().add("theme-light");
                    scene.getStylesheets().add(getClass().getResource("/css/app.css").toExternalForm());
                    stage[0] = new javafx.stage.Stage();
                    stage[0].setScene(scene);
                    stage[0].show();
                    view[0].show(new com.vitalsoft.filestudio.services.ShareManager.Running(8765, "Ab3dEf9hJkLm",
                            List.of("http://192.168.1.20:8765/?k=Ab3dEf9hJkLm"), "http://filestudio.local:8765/?k=Ab3dEf9hJkLm", qr, List.of("shared")));
                });
                Thread.sleep(700);
                ShellUiTest.writePng(onUi(() -> stage[0].getScene().snapshot(null)),
                        java.nio.file.Files.createDirectories(Path.of(shotsDir)).resolve("fileshare-running.png"));
                ui(() -> { view[0].dispose(); stage[0].close(); });
            }
            ui(() -> ((Button) find(w, "share-toggle")).fire());
            await("stopped", () -> c.share().status() == com.vitalsoft.filestudio.services.ShareManager.Status.OFF);
            ui(() -> w.stage().close());
        }
    }

    // A real QR matrix (version 3) for http://192.168.1.20:8765/?k=Ab3dEf9hJkLm, produced by the worker's encoder.
    private static final String QR_SAMPLE = QrSample.ROWS;

    @Test
    void dashboardShowsNumbersAndQuickActionsOpenTools() throws Exception {
        try (AppContext c = AppContext.open(dir.resolve("data"))) {
            MainWindow w = window(c, false);
            ui(() -> assertNotNull(find(w, "quick-actions")));
            ui(() -> c.watch().addEvents(List.of(
                    new WatchStore.Event(0, System.currentTimeMillis(), "e", "/x/.env", "created", 3, "sensitive"))));
            await("sensitive count on the dashboard", () -> {
                Label value = (Label) ((javafx.scene.layout.VBox) find(w, "stat-watch-sensitive")).getChildren().get(0);
                return value.getText().equals("1");
            });
            ui(() -> {
                assertNotNull(find(w, "stat-jobs-today"));
                assertNotNull(find(w, "stat-success-rate"));
                ((Button) find(w, "qa-duplicates")).fire();
                assertEquals("duplicate-finder", w.tabs().selected().state(true).target());
                w.openPage(Page.HOME);
                assertNotNull(find(w, "qa-cleanup"), "the cleanup quick action");
                assertTrue(((Label) find(w, "cleanup-line")).getText().startsWith("No cleanup has finished yet."));
                ((Button) find(w, "qa-watch")).fire();
                assertEquals("watch-list", w.tabs().selected().state(true).target());
                w.openPage(Page.HOME);
                ((Button) find(w, "qa-ignore")).fire();
                assertEquals("ignore-list", w.tabs().selected().state(true).target());
                w.stage().close();
            });
        }
    }

    @Test
    void popupIsABorderlessTransparentWindowThatStacksPausesAndCloses() throws Exception {
        try (AppContext c = AppContext.open(dir.resolve("data"))) {
            MainWindow w = window(c, false);
            ui(() -> {
                c.settings().set("notifications.maxVisible", "2");
                c.settings().set("notifications.durationSeconds", "3");
            });
            AtomicInteger clicked = new AtomicInteger();
            ui(() -> {
                c.notifications().post(Notice.of(Notice.SYSTEM, Notice.Severity.CRITICAL, "Sensitive file created", "id_rsa\n/home/me/.ssh/")
                        .with(new Notice.Action("Open Watch List", clicked::incrementAndGet)));
                c.notifications().post(Notice.of(Notice.SYSTEM, Notice.Severity.SUCCESS, "Bulk Renamer finished", "renamed 4"));
                c.notifications().post(Notice.of(Notice.SYSTEM, Notice.Severity.WARNING, "Third", "waits its turn"));
            });
            await("two popups", () -> w.popups().openCount() == 2);
            ui(() -> {
                var first = w.popups().popups().get(0);
                assertEquals(StageStyle.TRANSPARENT, styleOf(first), "no window decorations");
                assertTrue(first.stage().isAlwaysOnTop());
                assertEquals(Color.TRANSPARENT, first.stage().getScene().getFill());
                assertTrue(first.stage().isShowing());
                assertEquals(2, w.popups().openCount(), "the third waits");
            });
            // Positions are set after the layout pass, so on a slow machine both windows briefly share one position.
            await("stacked", () -> w.popups().popups().get(0).stage().getY() != w.popups().popups().get(1).stage().getY());
            Thread.sleep(600);
            shotPopups(w, "popups-light");
            // Pause on hover: while the pointer is inside, the popup survives past its time.
            ui(() -> {
                var first = w.popups().popups().get(0);
                javafx.event.Event.fireEvent(first.stage().getScene().getRoot().lookup(".popup-card"),
                        new javafx.scene.input.MouseEvent(javafx.scene.input.MouseEvent.MOUSE_ENTERED, 0, 0, 0, 0,
                                javafx.scene.input.MouseButton.NONE, 0, false, false, false, false, false, false, false, false,
                                false, false, null));
            });
            Thread.sleep(3800);
            ui(() -> assertTrue(w.popups().popups().stream().anyMatch(p -> p.notice().title().equals("Sensitive file created")),
                    "hovered popup stays"));
            // The un-hovered ones closed and let the waiting popup in.
            await("third popup shown after others closed", () -> w.popups().popups().stream().anyMatch(p -> p.notice().title().equals("Third")));
            ui(() -> {
                var hovered = w.popups().popups().stream().filter(p -> p.notice().title().equals("Sensitive file created")).findFirst().get();
                ((Button) hovered.stage().getScene().getRoot().lookup(".popup-action")).fire();
                assertEquals(1, clicked.get());
            });
            await("action closes the popup", () -> w.popups().popups().stream().noneMatch(p -> p.notice().title().equals("Sensitive file created")));
            await("everything closes by itself", () -> w.popups().openCount() == 0);

            // Do not disturb: history only.
            ui(() -> c.settings().set("notifications.dnd", true));
            ui(() -> c.notifications().post(Notice.of(Notice.SYSTEM, Notice.Severity.INFO, "quiet", "")));
            Thread.sleep(500);
            ui(() -> assertEquals(0, w.popups().openCount()));
            assertTrue(c.notifications().history(20).stream().anyMatch(r -> r.title().equals("quiet") && !r.shown()));
            ui(() -> w.stage().close());
        }
    }

    private static StageStyle styleOf(NotificationPopup popup) {
        // Stage.getStyle() does not exist; the popup was built with this style, which JavaFX cannot change later.
        return popup.stage().getStyle();
    }

    private void shotPopups(MainWindow w, String name) throws Exception {
        String target = System.getProperty("filestudio.screenshots");
        if (target == null) {
            return;
        }
        Path out = Files.createDirectories(Path.of(target));
        int i = 0;
        for (NotificationPopup p : onUi(() -> w.popups().popups())) {
            WritableImage image = onUi(() -> {
                javafx.scene.SnapshotParameters params = new javafx.scene.SnapshotParameters();
                params.setFill(Color.web("#808890"));
                return p.stage().getScene().getRoot().snapshot(params, null);
            });
            ShellUiTest.writePng(image, out.resolve(name + "-" + i++ + ".png"));
        }
    }

    @Test
    void screenshotsOfTheNewScreens() throws Exception {
        String target = System.getProperty("filestudio.screenshots");
        if (target == null) {
            return;
        }
        Path out = Files.createDirectories(Path.of(target));
        Path docs = Files.createDirectories(dir.resolve("Documents"));
        Path downloads = Files.createDirectories(dir.resolve("Downloads"));
        Files.writeString(docs.resolve("a.txt"), "x");
        try (AppContext c = AppContext.open(dir.resolve("data"), List.of(Path.of(System.getProperty("filestudio.test.modules"))))) {
            MainWindow w = window(c, false);
            ui(() -> {
                c.settings().set("appearance.theme", "dark");
                c.watch().addEntry(docs.toString(), true);
                c.watch().addEntry(downloads.toString(), false);
                c.watch().addRule("*.tmp", "Temporary files");
                c.watch().addRule("node_modules", "JavaScript packages");
                long now = System.currentTimeMillis();
                c.watch().addEvents(List.of(
                        new WatchStore.Event(0, now - 5000, "e", docs + "/.env", "created", 40, "sensitive"),
                        new WatchStore.Event(0, now - 4000, "e", downloads + "/movie.mkv", "created", 4_200_000_000L, "large"),
                        new WatchStore.Event(0, now - 3000, "e", downloads.toString(), "bulk", 212, "bulk"),
                        new WatchStore.Event(0, now - 2000, "e", docs + "/report.docx", "modified", 52_000, "")));
                w.openModule(c.registry().module("storage-analyzer"));
                ((TextField) find(w, "module-folder")).setText(docs.toString());
                ((Button) find(w, "start-job")).fire();
            });
            await("a job", () -> c.history().latest(1).size() == 1);
            ui(() -> w.openPage(Page.HOME));
            ShellUiTest.shot(w, out.resolve("dashboard-dark.png"));
            ui(() -> w.openPage(Page.WATCH_LIST));
            ShellUiTest.shot(w, out.resolve("watch-list-dark.png"));
            ui(() -> w.openPage(Page.IGNORE_LIST));
            ShellUiTest.shot(w, out.resolve("ignore-list-dark.png"));
            ui(() -> {
                c.settings().set("appearance.theme", "light");
                c.settings().set("notifications.maxVisible", "4");
                c.settings().set("notifications.durationSeconds", "60");
                w.openPage(Page.HOME);
                c.notifications().post(Notice.of(Notice.WATCH, Notice.Severity.CRITICAL, "Sensitive file created", ".env\n" + docs + "/")
                        .with(new Notice.Action("Open Watch List", () -> { })));
                c.notifications().post(Notice.of(Notice.WATCH, Notice.Severity.WARNING, "Large file created", "movie.mkv (4.2 GB)\n" + downloads + "/"));
                c.notifications().post(Notice.of(Notice.JOBS, Notice.Severity.SUCCESS, "File Organizer finished", "moved 128 files"));
                c.notifications().post(Notice.of(Notice.SYSTEM, Notice.Severity.INFO, "Update available", "Version 3.1 is ready."));
            });
            await("four popups", () -> w.popups().openCount() == 4);
            Thread.sleep(900);
            ShellUiTest.shot(w, out.resolve("home-with-popups-light.png"));
            shotPopups(w, "popup-light");
            // The whole screen, as an X server shows it (best effort: needs ImageMagick's import).
            try {
                new ProcessBuilder("import", "-window", "root", out.resolve("screen-with-popups.png").toString())
                        .redirectErrorStream(true).start().waitFor();
            } catch (java.io.IOException noImageMagick) {
                // The per-popup pictures above are still saved.
            }
            ui(() -> {
                w.popups().closeAll();
                w.stage().close();
            });
        }
    }
}
