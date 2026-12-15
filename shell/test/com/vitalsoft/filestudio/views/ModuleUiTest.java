package com.vitalsoft.filestudio.views;

import com.vitalsoft.filestudio.application.AppContext;
import com.vitalsoft.filestudio.modules.TreeSnapshot;
import com.vitalsoft.filestudio.navigation.Page;
import com.vitalsoft.filestudio.services.JobHistory;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.TabPane;
import javafx.scene.control.TableView;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.control.ToggleButton;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;

import static com.vitalsoft.filestudio.views.ShellUiTest.find;
import static com.vitalsoft.filestudio.views.ShellUiTest.onUi;
import static com.vitalsoft.filestudio.views.ShellUiTest.shot;
import static com.vitalsoft.filestudio.views.ShellUiTest.ui;
import static com.vitalsoft.filestudio.views.ShellUiTest.window;
import static org.junit.jupiter.api.Assertions.*;

/** The shell, the runtime and the real Go workers together. */
@EnabledIf("com.vitalsoft.filestudio.views.ShellUiTest#hasDisplay")
class ModuleUiTest {
    @TempDir Path dir;

    @BeforeAll
    static void startToolkit() throws Exception {
        ShellUiTest.startToolkit();
    }

    private static List<Path> roots() {
        return List.of(Path.of(System.getProperty("filestudio.test.modules")),
                Path.of(System.getProperty("filestudio.test.devModules")));
    }

    private static void await(String what, Callable<Boolean> condition) throws Exception {
        long end = System.currentTimeMillis() + 20_000;
        while (!onUi(condition)) {
            assertTrue(System.currentTimeMillis() < end, "timed out waiting for " + what);
            Thread.sleep(50);
        }
    }

    private static String text(MainWindow w, String id) {
        return ((Label) find(w, id)).getText();
    }

    private static void fire(MainWindow w, String id) {
        ((Button) find(w, id)).fire();
    }

    private static void set(MainWindow w, String id, String value) {
        Node node = find(w, id);
        // Directory controls wrap their text field in a row with a button.
        if (node instanceof javafx.scene.layout.HBox row) {
            node = row.getChildren().get(0);
        }
        ((TextField) node).setText(value);
    }

    @Test
    void demoWorkerWithDynamicControlsProgressCancelAndHistory() throws Exception {
        Path data = dir.resolve("data");
        try (AppContext context = AppContext.open(data, roots())) {
            assertNotNull(context.registry().descriptor("demo-worker"), context.registry().problems().toString());
            MainWindow w = window(context, false);
            ui(() -> {
                w.openModule(context.registry().module("demo-worker"));
                Node label = find(w, "opt-label");
                assertFalse(label.isVisible(), "conditional control starts hidden");
                ((ToggleButton) find(w, "opt-verbose")).setSelected(true);
                assertTrue(label.isVisible());
                set(w, "opt-label", "from the ui");
                set(w, "opt-steps", "0");
                fire(w, "start-job");
                assertTrue(text(w, "job-status").contains("Steps must be between"), text(w, "job-status"));
                assertEquals(0, context.jobs().activeCount());
                set(w, "opt-steps", "5");
                fire(w, "start-job");
                assertTrue(w.tabs().selected().hasActiveJob());
                assertTrue(((Button) find(w, "start-job")).isDisabled());
            });
            await("completion", () -> text(w, "job-status").equals("Completed"));
            ui(() -> {
                assertEquals(5, ((TableView<?>) find(w, "job-table")).getItems().size());
                assertTrue(text(w, "job-summary").contains("steps: 5"));
                set(w, "opt-steps", "100000");
                fire(w, "start-job");
            });
            await("progress", () -> text(w, "job-status").startsWith("step "));
            ui(() -> fire(w, "cancel-job"));
            await("cancellation", () -> text(w, "job-status").equals("Cancelled"));
            ui(() -> {
                @SuppressWarnings("unchecked")
                ComboBox<com.vitalsoft.filestudio.runtime.UiSchema.Option> mode = find(w, "opt-mode");
                mode.setValue(mode.getItems().get(1));
                Node steps = find(w, "opt-steps");
                assertFalse(steps.isVisible());
                fire(w, "start-job");
            });
            await("failure", () -> text(w, "job-status").startsWith("Failed: failure requested"));
            ui(() -> w.openPage(Page.ACTIVITY));
            await("history", () -> ((TableView<?>) find(w, "job-history")).getItems().size() == 3);
            ui(() -> {
                TableView<JobHistory.Entry> history = find(w, "job-history");
                assertEquals(List.of("failed", "cancelled", "completed"),
                        history.getItems().stream().map(JobHistory.Entry::status).toList());
                history.getSelectionModel().select(0);
                assertTrue(((TextArea) find(w, "job-details")).getText().contains("failure requested"));
                w.stage().close();
            });
        }
        // Option values persist per module, and closing the application stops a running worker.
        try (AppContext context = AppContext.open(data, roots())) {
            MainWindow w = window(context, false);
            ui(() -> {
                w.openModule(context.registry().module("demo-worker"));
                assertEquals("from the ui", ((TextField) find(w, "opt-label")).getText());
                @SuppressWarnings("unchecked")
                ComboBox<com.vitalsoft.filestudio.runtime.UiSchema.Option> mode = find(w, "opt-mode");
                assertEquals("fail", mode.getValue().value());
                mode.setValue(mode.getItems().get(0));
                fire(w, "start-job");
                w.stage().close();
            });
        }
        try (AppContext context = AppContext.open(data, roots())) {
            assertEquals("cancelled", context.history().latest(1).get(0).status());
        }
    }

    @Test
    void disabledModulesStayClosedAcrossRestarts() throws Exception {
        try (AppContext context = AppContext.open(dir, roots())) {
            context.registry().setEnabled("demo-worker", false);
        }
        try (AppContext context = AppContext.open(dir, roots())) {
            assertFalse(context.registry().isEnabled("demo-worker"));
            MainWindow w = window(context, false);
            ui(() -> {
                w.openModule(context.registry().module("demo-worker"));
                assertEquals(1, w.tabs().states().size());
                w.stage().close();
            });
        }
    }

    @Test
    void directoryTreeClonerEndToEnd() throws Exception {
        Path project = Files.createDirectories(dir.resolve("My Projects"));
        Files.createDirectories(project.resolve("AppOne/src"));
        Files.writeString(project.resolve("AppOne/src/Main.java"), "class Main {}");
        Files.writeString(project.resolve("AppOne/src/Utils.java"), "");
        Files.writeString(project.resolve("AppOne/README.md"), "# hi");
        Files.createDirectories(project.resolve("AppOne/resources"));
        Files.createDirectories(project.resolve("AppTwo"));
        Files.writeString(project.resolve("AppTwo/index.html"), "<p>");
        Files.writeString(project.resolve("zeta.txt"), "0123456789");
        Path out = Files.createDirectories(dir.resolve("out"));
        String shots = System.getProperty("filestudio.screenshots");

        try (AppContext context = AppContext.open(dir.resolve("data"), roots())) {
            MainWindow w = window(context, false);
            ui(() -> {
                context.settings().set("appearance.theme", "light");
                w.useFolder(project.toString());
                w.openModule(context.registry().module("directory-tree-cloner"));
                assertEquals(project.toString(), ((TextField) find(w, "module-folder")).getText());
                set(w, "opt-output_dir", out.toString());
                set(w, "opt-file_name", "snapshot");
                ((javafx.scene.control.CheckBox) find(w, "opt-include_size")).setSelected(true);
                fire(w, "start-job");
            });
            await("clone", () -> text(w, "job-status").equals("Completed"));
            assertTrue(Files.isRegularFile(out.resolve("snapshot.json")));
            if (shots != null) {
                ui(() -> w.toasts().getChildren().clear());
                shot(w, Files.createDirectories(Path.of(shots)).resolve("cloner-result.png"));
            }
            ui(() -> fire(w, "browse-result"));
            await("tree", () -> text(w, "tree-location").equals("My Projects"));
            ui(() -> {
                ListView<TreeSnapshot.Node> list = find(w, "tree-list");
                assertEquals(List.of("AppOne", "AppTwo", "zeta.txt"), names(list));
                assertTrue(((Button) find(w, "tree-up")).isDisabled());
                list.getSelectionModel().select(0);
                list.fireEvent(key(javafx.scene.input.KeyCode.ENTER));
                assertEquals("My Projects/AppOne", text(w, "tree-location"));
                assertEquals(List.of("resources", "src", "README.md"), names(list));
                list.fireEvent(key(javafx.scene.input.KeyCode.BACK_SPACE));
                assertEquals("My Projects", text(w, "tree-location"));
                set(w, "tree-search", "java");
                assertEquals(List.of("Main.java", "Utils.java"), names(list));
                @SuppressWarnings("unchecked")
                ComboBox<String> sort = find(w, "tree-sort");
                sort.setValue("Size");
                assertEquals(List.of("Main.java", "Utils.java"), names(list));
                set(w, "tree-search", "");
                assertEquals("zeta.txt", list.getItems().get(2).name());
                assertTrue(text(w, "tree-counts").contains("Whole tree: 4 folders, 5 files."),
                        text(w, "tree-counts"));
            });
            if (shots != null) {
                shot(w, Path.of(shots).resolve("cloner-browse.png"));
                ui(() -> {
                    context.settings().set("appearance.theme", "dark");
                    ((TabPane) find(w, "module-modes")).getSelectionModel().select(0);
                    w.openModule(context.registry().module("demo-worker"));
                });
                shot(w, Path.of(shots).resolve("demo-dark.png"));
            }
            ui(() -> w.stage().close());
        }
    }

    private static List<String> names(ListView<TreeSnapshot.Node> list) {
        return list.getItems().stream().map(TreeSnapshot.Node::name).toList();
    }

    private static javafx.scene.input.KeyEvent key(javafx.scene.input.KeyCode code) {
        return new javafx.scene.input.KeyEvent(javafx.scene.input.KeyEvent.KEY_PRESSED, "", "", code,
                false, false, false, false);
    }
}
