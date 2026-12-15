package com.vitalsoft.filestudio.views;

import com.vitalsoft.filestudio.application.AppContext;
import com.vitalsoft.filestudio.models.TabState;
import com.vitalsoft.filestudio.navigation.Page;
import com.vitalsoft.filestudio.tabs.ShellTab;
import com.vitalsoft.filestudio.tabs.TabManager;
import com.vitalsoft.filestudio.themes.ThemeManager;
import javafx.application.Platform;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Spinner;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.TextField;
import javafx.scene.image.PixelReader;
import javafx.scene.image.WritableImage;
import javafx.scene.layout.Region;
import javafx.stage.Stage;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.zip.CRC32;
import java.util.zip.DeflaterOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/** Drives the real window. Set -Dfilestudio.screenshots=DIR to save pictures. */
@EnabledIf("hasDisplay")
class ShellUiTest {
    @TempDir Path dir;

    static boolean hasDisplay() {
        String os = System.getProperty("os.name");
        return !os.startsWith("Linux") || System.getenv("DISPLAY") != null || System.getenv("WAYLAND_DISPLAY") != null;
    }

    @BeforeAll
    static void startToolkit() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        try {
            Platform.startup(started::countDown);
        } catch (IllegalStateException alreadyRunning) {
            started.countDown();
        }
        assertTrue(started.await(20, TimeUnit.SECONDS));
        Platform.setImplicitExit(false);
    }

    static <T> T onUi(java.util.concurrent.Callable<T> work) throws Exception {
        FutureTask<T> task = new FutureTask<>(work);
        Platform.runLater(task);
        return task.get(20, TimeUnit.SECONDS);
    }

    interface Step {
        void run() throws Exception;
    }

    static void ui(Step step) throws Exception {
        onUi(() -> {
            step.run();
            return null;
        });
    }

    static MainWindow window(AppContext context, boolean systemDark) throws Exception {
        return onUi(() -> {
            MainWindow w = new MainWindow(context, new Stage(),
                    new ThemeManager(context.settings(), () -> systemDark));
            w.show();
            return w;
        });
    }

    @SuppressWarnings("unchecked")
    static <T extends Node> T find(MainWindow w, String id) {
        TabPane workspace = (TabPane) w.stage().getScene().lookup("#workspace");
        Node content = workspace.getSelectionModel().getSelectedItem().getContent();
        content.applyCss();
        Node node = search(content, id);
        assertNotNull(node, id);
        return (T) node;
    }

    /** Looks through unselected inner tabs and scroll panes, which lookup() misses before layout. */
    private static Node search(Node node, String id) {
        if (id.equals(node.getId())) {
            return node;
        }
        List<Node> children = new java.util.ArrayList<>();
        if (node instanceof TabPane tabs) {
            tabs.getTabs().forEach(t -> children.add(t.getContent()));
        } else if (node instanceof javafx.scene.control.ScrollPane scroll) {
            children.add(scroll.getContent());
        } else if (node instanceof javafx.scene.Parent parent) {
            children.addAll(parent.getChildrenUnmodifiable());
        }
        for (Node child : children) {
            Node found = search(child, id);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    static List<String> targets(MainWindow w) {
        return w.tabs().states().stream().map(TabState::target).toList();
    }

    private static boolean hasClass(MainWindow w, String name) {
        return w.stage().getScene().getRoot().getStyleClass().contains(name);
    }

    @Test
    void navigationAndTabs() throws Exception {
        try (AppContext context = AppContext.open(dir)) {
            context.settings().set(com.vitalsoft.filestudio.services.MarketplaceService.URL_KEY, ""); // the tests never reach the network
            MainWindow w = window(context, false);
            ui(() -> {
                assertEquals(List.of("home"), targets(w));
                for (Page page : Page.values()) {
                    if (page.inSidebar()) {
                        w.sidebar().button(page).fire();
                    } else {
                        ((Button) w.stage().getScene().lookup(page == Page.WATCH_LIST ? "#watchButton" : page == Page.FILE_SHARE ? "#shareButton" : "#ignoreButton")).fire();
                    }
                    assertEquals(page.id(), w.tabs().selected().state(true).target());
                }
                assertEquals(Page.values().length, targets(w).size());
                w.sidebar().button(Page.SETTINGS).fire();
                assertEquals(Page.values().length, targets(w).size(), "pages are not duplicated");
                w.openPage(Page.HOME);
                w.tabs().closeSelected();
                assertTrue(targets(w).contains("home"), "Home cannot be closed");
                Button open = find(w, "open-bulk-renamer");
                open.fire();
                w.openPage(Page.HOME);
                open.fire();
                assertEquals(2, targets(w).stream().filter("bulk-renamer"::equals).count());
                int before = targets(w).size();
                w.tabs().closeSelected();
                assertEquals(before - 1, targets(w).size());
                w.stage().close();
            });
        }
    }

    @Test
    void tabsKeepSeparateFoldersAndRestore() throws Exception {
        Path one = Files.createDirectory(dir.resolve("one"));
        Path two = Files.createDirectory(dir.resolve("two words"));
        Path data = dir.resolve("data");
        try (AppContext context = AppContext.open(data)) {
            MainWindow w = window(context, false);
            ui(() -> {
                context.settings().set("general.startup", "restore");
                w.useFolder(one.toString());
                w.openModule(context.presets().module("storage-analyzer"));
                w.useFolder(two.toString());
                w.openModule(context.presets().module("duplicate-finder"));
                w.openPage(Page.HOME);
                assertNotNull(find(w, "recent-folders"));
                w.tabs().selectFirst(s -> s.target().equals("storage-analyzer"));
                assertEquals(one.toString(), ((TextField) find(w, "module-folder")).getText());
                w.saveState();
                w.stage().close();
            });
        }
        try (AppContext context = AppContext.open(data)) {
            MainWindow w = window(context, false);
            ui(() -> {
                assertEquals(List.of("home", "storage-analyzer", "duplicate-finder"), targets(w));
                assertEquals("storage-analyzer", w.tabs().selected().state(true).target());
                assertEquals(List.of(one.toString(), two.toString()),
                        w.tabs().states().stream().skip(1).map(TabState::folder).toList());
                assertEquals(List.of(two.toString(), one.toString()), context.recentFolders().list());
                w.stage().close();
            });
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void themesAndSettingsApplyLive() throws Exception {
        try (AppContext context = AppContext.open(dir)) {
            MainWindow w = window(context, true);
            Thread.sleep(500); // system theme is probed off the UI thread
            ui(() -> {
                assertTrue(hasClass(w, "theme-dark"), "system theme follows the OS probe");
                w.openPage(Page.SETTINGS);
                ComboBox<String> theme = find(w, "appearance.theme");
                theme.setValue("light");
                theme.getOnAction().handle(null);
                assertTrue(hasClass(w, "theme-light"));
                assertFalse(hasClass(w, "theme-dark"));
                ((Button) w.stage().getScene().lookup("#themeButton")).fire();
                assertTrue(hasClass(w, "theme-dark"));
                assertEquals("dark", theme.getValue(), "settings page follows the toolbar");

                CheckBox collapse = find(w, "appearance.sidebarCollapsed");
                collapse.fire();
                assertTrue(w.sidebar().getStyleClass().contains("collapsed"));
                Spinner<Integer> font = find(w, "appearance.fontSize");
                font.getValueFactory().setValue(16);
                assertTrue(w.stage().getScene().getRoot().getStyle().contains("16px"));

                ((Button) find(w, "reset-appearance")).fire();
                assertEquals("system", context.settings().get("appearance.theme"));
                assertFalse(collapse.isSelected());
                assertEquals(13, font.getValue());

                ((Button) find(w, "save-categories")).fire();
                assertFalse(context.settings().isOverridden("organizer.categories"),
                        "saving unchanged categories must not pin them");
                w.stage().close();
            });
        }
    }

    @Test
    void standaloneModulesOpenTheirOwnWindow() throws Exception {
        try (AppContext context = AppContext.open(dir)) {
            MainWindow w = window(context, false);
            ui(() -> {
                var base = context.presets().module("archive-manager");
                var standalone = new com.vitalsoft.filestudio.models.ModuleInfo(base.id(), base.family(), base.name(),
                        base.description(), base.category(), base.template(), base.icon(), base.edition(), true,
                        false, base.plannedPhase(), com.vitalsoft.filestudio.models.ModuleInfo.STANDALONE_WINDOW);
                w.openModule(standalone);
                w.openModule(standalone);
                assertEquals(1, w.moduleWindows().size(), "single-instance module reuses its window");
                assertEquals(List.of("home"), targets(w));
                Stage child = w.moduleWindows().iterator().next();
                context.settings().set("appearance.theme", "dark");
                assertTrue(child.getScene().getRoot().getStyleClass().contains("theme-dark"));
                w.stage().close();
                assertTrue(w.moduleWindows().isEmpty(), "closing the shell closes module windows");
            });
        }
    }

    @Test
    void closingATabWithARunningJobNeedsConfirmation() throws Exception {
        ui(() -> {
            boolean[] answer = {false};
            boolean[] disposed = {false};
            TabPane pane = new TabPane();
            TabManager manager = new TabManager(pane, t -> answer[0]);
            ShellTab busy = new ShellTab() {
                public String title() { return "busy"; }
                public String icon() { return "home"; }
                public Node content() { return new Region(); }
                public TabState state(boolean s) { return new TabState("module", "busy", "", s); }
                @Override public boolean hasActiveJob() { return true; }
                @Override public void dispose() { disposed[0] = true; }
            };
            Tab tab = manager.open(busy, true);
            manager.close(tab);
            assertEquals(1, pane.getTabs().size());
            assertFalse(disposed[0]);
            answer[0] = true;
            manager.close(tab);
            assertTrue(pane.getTabs().isEmpty());
            assertTrue(disposed[0]);
        });
    }

    @Test
    void screenshots() throws Exception {
        String target = System.getProperty("filestudio.screenshots");
        if (target == null) {
            return;
        }
        Path out = Files.createDirectories(Path.of(target));
        Path folder = Files.createDirectory(dir.resolve("Downloads"));
        try (AppContext context = AppContext.open(dir.resolve("data"))) {
            MainWindow w = window(context, false);
            ui(() -> {
                context.settings().set("appearance.theme", "light");
                w.useFolder(folder.toString());
                w.toasts().getChildren().clear();
            });
            shot(w, out.resolve("home-light.png"));
            ui(() -> {
                context.settings().set("appearance.theme", "dark");
                w.openPage(Page.SETTINGS);
            });
            shot(w, out.resolve("settings-dark.png"));
            ui(() -> ((TabPane) find(w, "settings-tabs")).getSelectionModel().select(3));
            shot(w, out.resolve("organizer-dark.png"));
            ui(() -> w.openModule(context.presets().module("duplicate-finder")));
            shot(w, out.resolve("module-dark.png"));
            ui(() -> {
                context.settings().set("appearance.theme", "light");
                context.settings().set("appearance.sidebarCollapsed", true);
                context.settings().set("appearance.density", "compact");
                w.openPage(Page.INSTALLED);
                w.stage().setWidth(760);
                w.stage().setHeight(500);
            });
            shot(w, out.resolve("small-compact.png"));
            ui(() -> w.stage().close());
        }
    }

    static void shot(MainWindow w, Path file) throws Exception {
        Thread.sleep(700);
        WritableImage image = onUi(() -> w.stage().getScene().snapshot(null));
        writePng(image, file);
    }

    /** Minimal PNG writer, so tests need no javafx.swing. */
    static void writePng(WritableImage image, Path file) throws IOException {
        int width = (int) image.getWidth();
        int height = (int) image.getHeight();
        PixelReader pixels = image.getPixelReader();
        var raw = new java.io.ByteArrayOutputStream();
        try (var deflate = new DeflaterOutputStream(raw)) {
            for (int y = 0; y < height; y++) {
                deflate.write(0);
                for (int x = 0; x < width; x++) {
                    int argb = pixels.getArgb(x, y);
                    deflate.write(argb >> 16);
                    deflate.write(argb >> 8);
                    deflate.write(argb);
                }
            }
        }
        try (OutputStream out = Files.newOutputStream(file)) {
            out.write(new byte[] {(byte) 137, 80, 78, 71, 13, 10, 26, 10});
            chunk(out, "IHDR", ByteBuffer.allocate(13).putInt(width).putInt(height)
                    .put(new byte[] {8, 2, 0, 0, 0}).array());
            chunk(out, "IDAT", raw.toByteArray());
            chunk(out, "IEND", new byte[0]);
        }
    }

    private static void chunk(OutputStream out, String type, byte[] data) throws IOException {
        CRC32 crc = new CRC32();
        crc.update(type.getBytes());
        crc.update(data);
        out.write(ByteBuffer.allocate(4).putInt(data.length).array());
        out.write(type.getBytes());
        out.write(data);
        out.write(ByteBuffer.allocate(4).putInt((int) crc.getValue()).array());
    }
}
