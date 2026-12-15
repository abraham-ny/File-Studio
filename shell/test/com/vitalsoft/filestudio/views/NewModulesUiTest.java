package com.vitalsoft.filestudio.views;

import com.vitalsoft.filestudio.application.AppContext;
import com.vitalsoft.filestudio.runtime.UiSchema;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.TableView;
import javafx.scene.control.TextField;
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
import static com.vitalsoft.filestudio.views.ShellUiTest.ui;
import static com.vitalsoft.filestudio.views.ShellUiTest.window;
import static org.junit.jupiter.api.Assertions.*;

/** The Phase 5 modules run through the shell, with the real Go and Java workers. */
@EnabledIf("com.vitalsoft.filestudio.views.ShellUiTest#hasDisplay")
class NewModulesUiTest {
    @TempDir Path dir;

    @BeforeAll
    static void startToolkit() throws Exception {
        ShellUiTest.startToolkit();
    }

    private static List<Path> roots() {
        return List.of(Path.of(System.getProperty("filestudio.test.modules")));
    }

    private static void await(String what, Callable<Boolean> condition) throws Exception {
        long end = System.currentTimeMillis() + 30_000;
        while (!onUi(condition)) {
            assertTrue(System.currentTimeMillis() < end, "timed out waiting for " + what);
            Thread.sleep(50);
        }
    }

    private static String text(MainWindow w, String id) {
        return ((Label) find(w, id)).getText();
    }

    private static void set(MainWindow w, String id, String value) {
        Node node = find(w, id);
        if (node instanceof javafx.scene.layout.HBox row) {
            node = row.getChildren().get(0);
        }
        ((TextField) node).setText(value);
    }

    @SuppressWarnings("unchecked")
    private static void choose(MainWindow w, String id, String value) {
        ComboBox<UiSchema.Option> box = find(w, id);
        box.setValue(box.getItems().stream().filter(o -> o.value().equals(value)).findFirst().orElseThrow());
    }

    @Test
    void organizerAppliesThenUndoRestoresEverything() throws Exception {
        Path source = Files.createDirectories(dir.resolve("source"));
        Path target = Files.createDirectories(dir.resolve("sorted"));
        Files.writeString(source.resolve("photo.jpg"), "p");
        Files.writeString(source.resolve("song.mp3"), "s");
        try (AppContext c = AppContext.open(dir.resolve("data"), roots())) {
            MainWindow w = window(c, false);
            ui(() -> {
                w.openModule(c.registry().module("file-organizer"));
                set(w, "module-folder", source.toString());
                set(w, "module-destination", target.toString());
                ((Button) find(w, "start-job")).fire(); // the default action is a preview
            });
            await("preview", () -> text(w, "job-status").equals("Completed"));
            assertTrue(Files.exists(source.resolve("photo.jpg")), "a preview moves nothing");
            ui(() -> {
                assertFalse(find(w, "undo-job").isVisible(), "nothing to undo after a preview");
                choose(w, "opt-action", "apply");
                ((Button) find(w, "start-job")).fire();
            });
            await("apply", () -> text(w, "job-status").equals("Completed") && find(w, "undo-job").isVisible());
            assertFalse(Files.exists(source.resolve("photo.jpg")));
            assertFalse(Files.exists(source.resolve("song.mp3")));
            ui(() -> ((Button) find(w, "undo-job")).fire());
            await("undo", () -> c.jobs().activeCount() == 0 && text(w, "job-status").equals("Completed"));
            assertTrue(Files.exists(source.resolve("photo.jpg")), "undo put the file back");
            assertTrue(Files.exists(source.resolve("song.mp3")));
            // Every job left a notification in the history.
            assertTrue(c.notifications().history(20).stream().anyMatch(r -> r.title().equals("File Organizer finished")));
            ui(() -> w.stage().close());
        }
    }

    @Test
    void archiveManagerCreatesListsAndExtractsWithTheJavaWorker() throws Exception {
        Path source = Files.createDirectories(dir.resolve("docs"));
        Files.writeString(source.resolve("a.txt"), "alpha");
        Files.createDirectories(source.resolve("sub"));
        Files.writeString(source.resolve("sub/b.txt"), "bravo");
        Path archive = dir.resolve("docs.zip");
        Path out = dir.resolve("out");
        try (AppContext c = AppContext.open(dir.resolve("data"), roots())) {
            assertNotNull(c.registry().descriptor("archive-manager"), c.registry().problems().toString());
            MainWindow w = window(c, false);
            ui(() -> {
                w.openModule(c.registry().module("archive-manager"));
                set(w, "module-folder", archive.toString());
                set(w, "module-destination", source.toString());
                choose(w, "opt-action", "create");
                ((Button) find(w, "start-job")).fire();
            });
            await("create", () -> text(w, "job-status").equals("Completed"));
            assertTrue(Files.isRegularFile(archive));
            ui(() -> {
                choose(w, "opt-action", "list");
                ((Button) find(w, "start-job")).fire();
            });
            await("list", () -> text(w, "job-status").equals("Completed"));
            ui(() -> assertEquals(3, ((TableView<?>) find(w, "job-table")).getItems().size(), "a.txt, sub, sub/b.txt"));
            ui(() -> {
                set(w, "module-destination", out.toString());
                choose(w, "opt-action", "extract");
                ((Button) find(w, "start-job")).fire();
            });
            await("extract", () -> text(w, "job-status").equals("Completed") && find(w, "undo-job").isVisible());
            assertEquals("bravo", Files.readString(out.resolve("docs/sub/b.txt")));
            ui(() -> ((Button) find(w, "undo-job")).fire());
            await("undo", () -> c.jobs().activeCount() == 0 && text(w, "job-status").equals("Completed"));
            assertFalse(Files.exists(out.resolve("docs/a.txt")));
            ui(() -> {
                // A bad path is refused before any worker starts.
                set(w, "module-folder", "relative.zip");
                ((Button) find(w, "start-job")).fire();
                assertTrue(text(w, "job-status").contains("full path"), text(w, "job-status"));
                w.stage().close();
            });
        }
    }

    @Test
    void duplicateFinderAndStorageAnalyzerReport() throws Exception {
        Path folder = Files.createDirectories(dir.resolve("f"));
        Files.writeString(folder.resolve("one.txt"), "same content here");
        Files.writeString(folder.resolve("two.txt"), "same content here");
        Files.writeString(folder.resolve("other.txt"), "different");
        try (AppContext c = AppContext.open(dir.resolve("data"), roots())) {
            MainWindow w = window(c, false);
            ui(() -> {
                w.openModule(c.registry().module("duplicate-finder"));
                set(w, "module-folder", folder.toString());
                set(w, "opt-min_kb", "0");
                ((Button) find(w, "start-job")).fire();
            });
            await("duplicates", () -> text(w, "job-status").equals("Completed"));
            snap(w, "duplicate-finder");
            ui(() -> {
                assertEquals(2, ((TableView<?>) find(w, "job-table")).getItems().size());
                assertTrue(text(w, "job-summary").contains("groups"), text(w, "job-summary"));
                w.openModule(c.registry().module("storage-analyzer"));
                set(w, "module-folder", folder.toString());
                ((Button) find(w, "start-job")).fire();
            });
            await("storage", () -> text(w, "job-status").equals("Completed"));
            snap(w, "storage-analyzer");
            ui(() -> {
                assertTrue(((TableView<?>) find(w, "job-table")).getItems().size() >= 4);
                try {
                    Path repo = Files.createDirectories(folder.resolve("proj").resolve(".git"));
                    Files.writeString(repo.resolve("HEAD"), "ref: refs/heads/main\n");
                    Files.writeString(repo.resolve("config"), "[remote \"origin\"]\n\turl = https://user:secret@example.com/me/proj.git\n");
                    Files.createDirectories(repo.resolve("logs"));
                    Files.writeString(repo.resolve("logs").resolve("HEAD"), "0 1 A <a@b.c> 1700086400 +0000\tcommit: two\n");
                    Path local = Files.createDirectories(folder.resolve("notes").resolve(".git"));
                    Files.writeString(local.resolve("HEAD"), "ref: refs/heads/draft\n");
                } catch (java.io.IOException e) {
                    throw new IllegalStateException(e);
                }
                w.openModule(c.registry().module("repo-finder"));
                set(w, "module-folder", folder.toString());
                ((Button) find(w, "start-job")).fire();
            });
            await("repos", () -> text(w, "job-status").equals("Completed"));
            snap(w, "repo-finder");
            ui(() -> {
                assertEquals(2, ((TableView<?>) find(w, "job-table")).getItems().size());
                assertTrue(text(w, "job-summary").contains("repositories"), text(w, "job-summary"));
                assertFalse(((TableView<?>) find(w, "job-table")).getItems().toString().contains("secret"));
                w.stage().close();
            });
        }
    }

    /** Saves a picture of the window when -Dfilestudio.screenshots=DIR is set. */
    private static void snap(MainWindow w, String name) throws Exception {
        String target = System.getProperty("filestudio.screenshots");
        if (target != null) {
            // Show the results table, which sits below the inputs.
            ui(() -> w.stage().getScene().getRoot().lookupAll(".scroll-pane").stream()
                    .filter(n -> n instanceof javafx.scene.control.ScrollPane && n.getParent() != null)
                    .forEach(n -> ((javafx.scene.control.ScrollPane) n).setVvalue(1.0)));
            Thread.sleep(300);
            ShellUiTest.shot(w, Files.createDirectories(Path.of(target)).resolve(name + ".png"));
        }
    }
}
