package com.vitalsoft.filestudio.runtime;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** Runs the real Go demo worker. */
class RuntimeTest {
    @TempDir Path dir;

    private static ModuleDescriptor demo() throws IOException {
        return ModuleDescriptor.load(Path.of(System.getProperty("filestudio.test.devModules"), "demo-worker"));
    }

    private static JsonObject options(String json) {
        JsonObject p = new JsonObject();
        p.add("options", JsonParser.parseString(json));
        return p;
    }

    private static final class Recorder implements JobListener, JobStore {
        final List<String> types = Collections.synchronizedList(new ArrayList<>());
        final List<String> stored = Collections.synchronizedList(new ArrayList<>());

        @Override
        public void message(Job job, String type, JsonObject message) {
            types.add(type);
        }

        @Override
        public void started(Job job) {
            stored.add("started");
        }

        @Override
        public void event(Job job, int sequence, String type, String message) {
            stored.add(type);
        }

        @Override
        public void finished(Job job) {
            stored.add(job.state().name());
        }
    }

    private static Job finish(Job job) throws Exception {
        return job.done().get(20, TimeUnit.SECONDS);
    }

    @Test
    void completesWithProgressItemsAndSummary() throws Exception {
        Recorder r = new Recorder();
        try (JobManager jobs = new JobManager(r, Duration.ofSeconds(5))) {
            Job job = finish(jobs.start(demo(), options(
                    "{\"mode\":\"count\",\"steps\":3,\"delay_ms\":1,\"verbose\":true,\"label\":\"é \\\"x\\\"\"}"), r));
            assertEquals(JobState.COMPLETED, job.state(), job.error());
            assertEquals(3, job.summary().get("steps").getAsInt());
            assertEquals(3, Collections.frequency(r.types, "progress"));
            assertEquals(3, Collections.frequency(r.types, "item"));
            assertEquals(List.of("started", "COMPLETED"), r.stored);
        }
    }

    @Test
    void failureAndCrashAreReportedAsFailed() throws Exception {
        Recorder r = new Recorder();
        try (JobManager jobs = new JobManager(r, Duration.ofSeconds(5))) {
            Job failed = finish(jobs.start(demo(), options("{\"mode\":\"fail\",\"steps\":1}"), r));
            assertEquals(JobState.FAILED, failed.state());
            assertEquals("failure requested", failed.error());
            assertTrue(r.stored.contains("error"));
            Job crashed = finish(jobs.start(demo(), options("{\"mode\":\"crash\",\"steps\":1}"), r));
            assertEquals(JobState.FAILED, crashed.state());
            assertTrue(crashed.error().contains("exit code 7"), crashed.error());
            assertTrue(crashed.error().contains("crashing on request"), crashed.error());
        }
    }

    @Test
    void cooperativeAndForcedCancellation() throws Exception {
        Recorder r = new Recorder();
        try (JobManager jobs = new JobManager(r, Duration.ofSeconds(1))) {
            Job polite = jobs.start(demo(), options("{\"mode\":\"count\",\"steps\":1000,\"delay_ms\":50}"), r);
            Thread.sleep(200);
            polite.cancel();
            finish(polite);
            assertEquals(JobState.CANCELLED, polite.state());
            assertFalse(polite.forced());

            Job stubborn = jobs.start(demo(), options("{\"mode\":\"ignore-cancel\",\"steps\":1}"), r);
            Thread.sleep(200);
            stubborn.cancel();
            assertEquals(JobState.CANCEL_REQUESTED, stubborn.state());
            finish(stubborn);
            assertEquals(JobState.CANCELLED, stubborn.state());
            assertTrue(stubborn.forced());
            assertEquals(0, jobs.activeCount());
        }
    }

    @Test
    void closingTheManagerStopsRunningWorkers() throws Exception {
        JobManager jobs = new JobManager(JobStore.NONE, Duration.ofSeconds(1));
        Job a = jobs.start(demo(), options("{\"mode\":\"count\",\"steps\":1000,\"delay_ms\":100}"), new JobListener() { });
        Job b = jobs.start(demo(), options("{\"mode\":\"ignore-cancel\",\"steps\":1}"), new JobListener() { });
        jobs.close();
        assertEquals(JobState.CANCELLED, finish(a).state());
        assertEquals(JobState.CANCELLED, finish(b).state());
        assertThrows(IOException.class, () -> jobs.start(demo(), options("{}"), new JobListener() { }));
    }

    @Test
    void badInputIsRejectedByTheWorkerToo() throws Exception {
        try (JobManager jobs = new JobManager(JobStore.NONE, Duration.ofSeconds(5))) {
            Job job = finish(jobs.start(demo(), options("{\"mode\":\"count\",\"steps\":-4}"), new JobListener() { }));
            assertEquals(JobState.FAILED, job.state());
        }
    }

    @Test
    void protocolParsingIsStrictAndBounded() throws Exception {
        assertNull(Protocol.parse("not json", "j"));
        assertNull(Protocol.parse("{\"protocol\":2,\"type\":\"started\",\"job_id\":\"j\"}", "j"));
        assertNull(Protocol.parse("{\"protocol\":1,\"type\":\"completed\",\"job_id\":\"other\"}", "j"));
        assertNull(Protocol.parse("{\"protocol\":1,\"type\":\"completed\"}", "j"));
        assertNotNull(Protocol.parse("{\"protocol\":1,\"type\":\"ready\"}", "j"));
        byte[] data = ("a".repeat(Protocol.MAX_LINE_BYTES + 10) + "\nnext\n").getBytes();
        var in = new ByteArrayInputStream(data);
        assertEquals("", Protocol.readLine(in));
        assertEquals("next", Protocol.readLine(in));
        assertNull(Protocol.readLine(in));
    }

    @Test
    void descriptorsAreValidated() throws Exception {
        ModuleDescriptor good = demo();
        assertEquals("utility", good.template());
        String valid = Files.readString(good.directory().resolve("module.json"));
        Files.copy(good.directory().resolve("ui.json"), dir.resolve("ui.json"));
        for (String[] change : new String[][] {
                {"\"executable\":\"demo-worker\"", "\"executable\":\"../sh\""},
                {"\"executable\":\"demo-worker\"", "\"executable\":\"/bin/sh\""},
                {"\"protocol\":1", "\"protocol\":9"},
                {"\"minimum_shell_version\":\"3.0.0\"", "\"minimum_shell_version\":\"3.1.0\""},
                {"\"ui\":\"ui.json\"", "\"ui\":\"../ui.json\""},
                {"\"template\":\"utility\"", "\"template\":\"custom.fxml\""},
                {"\"id\":\"demo-worker\"", "\"id\":\"Demo Worker\""}}) {
            Files.writeString(dir.resolve("module.json"), valid.replace(change[0], change[1]));
            assertThrows(IllegalArgumentException.class, () -> ModuleDescriptor.load(dir), change[1]);
        }
        ModuleDescriptor.Scan scan = ModuleDescriptor.scan(List.of(dir.getParent(), dir.resolve("missing")));
        assertTrue(scan.modules().isEmpty());
    }

    @Test
    void uiSchemaValidatesAndHidesControls() throws Exception {
        UiSchema ui = demo().ui();
        Map<String, com.google.gson.JsonElement> values = new java.util.HashMap<>();
        JsonObject defaults = ui.collect(values);
        assertTrue(defaults.has("steps"));
        assertFalse(defaults.has("label"), "hidden until verbose");
        values.put("verbose", new JsonPrimitive(true));
        values.put("mode", new JsonPrimitive("fail"));
        JsonObject changed = ui.collect(values);
        assertTrue(changed.has("label"));
        assertFalse(changed.has("steps"));
        values.put("delay_ms", new JsonPrimitive(5000));
        assertThrows(IllegalArgumentException.class, () -> ui.collect(values));
        values.put("delay_ms", new JsonPrimitive(1));
        values.put("mode", new JsonPrimitive("rm -rf"));
        assertThrows(IllegalArgumentException.class, () -> ui.collect(values));
        for (String bad : new String[] {
                "{\"schema_version\":2,\"controls\":[]}",
                "{\"schema_version\":1,\"controls\":[{\"id\":\"a\",\"type\":\"fxml\"}]}",
                "{\"schema_version\":1,\"controls\":[{\"id\":\"a\",\"type\":\"text\"},{\"id\":\"a\",\"type\":\"text\"}]}",
                "{\"schema_version\":1,\"controls\":[{\"id\":\"a\",\"type\":\"dropdown\",\"options\":[]}]}",
                "{\"schema_version\":1,\"controls\":[{\"id\":\"a\",\"type\":\"text\",\"visible_when\":{\"control\":\"z\",\"equals\":1}}]}",
                "{\"schema_version\":1,\"controls\":[{\"id\":\"a\",\"type\":\"text\",\"default_from\":\"general.language\"}]}"}) {
            assertThrows(IllegalArgumentException.class,
                    () -> UiSchema.parse(JsonParser.parseString(bad).getAsJsonObject()), bad);
        }
    }

    @Test
    void runtimeDoesNotDependOnTheShellOrJavaFx() throws IOException {
        try (Stream<Path> files = Files.walk(Path.of("runtime", "src"))) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                String source = Files.readString(file);
                assertFalse(source.contains("import javafx") || source.contains("filestudio.application")
                        || source.contains("filestudio.services"), file.toString());
            }
        }
    }

    @Test
    void modulesForAnotherSystemAreSkippedWithoutAnError() throws Exception {
        String other = ModuleDescriptor.currentPlatform().equals("windows") ? "linux" : "windows";
        for (String platform : new String[] {other, ModuleDescriptor.currentPlatform()}) {
            Path m = Files.createDirectories(dir.resolve("m-" + platform));
            Files.writeString(m.resolve("module.json"), "{\"schema_version\":1,\"id\":\"only-" + platform + "\",\"family\":\"x\","
                    + "\"name\":\"X\",\"version\":\"1.0.0\",\"description\":\"d\",\"publisher\":\"p\",\"type\":\"module\","
                    + "\"edition\":\"free\",\"executable\":\"x\",\"protocol\":1,\"platforms\":[\"" + platform + "\"],"
                    + "\"presentation\":{\"mode\":\"shell-tab\",\"template\":\"utility\",\"category\":\"scan\"},"
                    + "\"capabilities\":[],\"minimum_shell_version\":\"3.0.0\"}");
        }
        Files.writeString(dir.resolve("m-" + ModuleDescriptor.currentPlatform()).resolve(
                System.getProperty("os.name").startsWith("Windows") ? "x.exe" : "x"), "");
        ModuleDescriptor.Scan scan = ModuleDescriptor.scan(List.of(dir));
        assertTrue(scan.problems().isEmpty(), scan.problems().toString());
        assertEquals(List.of("only-" + ModuleDescriptor.currentPlatform()), scan.modules().stream().map(ModuleDescriptor::id).toList());
    }

    private static String moduleJson(String version) {
        return "{\"schema_version\":1,\"id\":\"upd\",\"family\":\"x\",\"name\":\"X\",\"version\":\"" + version
                + "\",\"description\":\"d\",\"publisher\":\"p\",\"type\":\"module\",\"edition\":\"free\",\"executable\":\"x\","
                + "\"protocol\":1,\"presentation\":{\"mode\":\"shell-tab\",\"template\":\"utility\",\"category\":\"scan\"},"
                + "\"capabilities\":[],\"minimum_shell_version\":\"3.0.0\"}";
    }

    private static void install(Path folder, String version) throws Exception {
        Files.createDirectories(folder);
        Files.writeString(folder.resolve("module.json"), moduleJson(version));
        Files.writeString(folder.resolve(System.getProperty("os.name").startsWith("Windows") ? "x.exe" : "x"), "");
    }

    @Test
    void updatedModulesLoadFromTheirVersionFolderAndFallBackToTheOriginal() throws Exception {
        Path m = dir.resolve("upd");
        install(m, "1.0.0");
        assertEquals("1.0.0", ModuleDescriptor.scan(List.of(dir)).modules().get(0).version());
        install(m.resolve("versions").resolve("1.1.0"), "1.1.0");
        Files.writeString(m.resolve("current.json"), "{\"version\":\"1.1.0\"}");
        var scan = ModuleDescriptor.scan(List.of(dir));
        assertTrue(scan.problems().isEmpty(), scan.problems().toString());
        assertEquals("1.1.0", scan.modules().get(0).version());
        assertEquals(m.resolve("versions").resolve("1.1.0"), scan.modules().get(0).directory());
        // A full application update ships newer files than the module update: the shipped files win.
        install(m, "1.2.0");
        assertEquals("1.2.0", ModuleDescriptor.scan(List.of(dir)).modules().get(0).version());
        assertEquals(m, ModuleDescriptor.scan(List.of(dir)).modules().get(0).directory());
        install(m, "1.0.0");
        // A damaged pointer, a missing version folder, or a path trick all fall back to the original files.
        for (String bad : new String[] {"not json", "{\"version\":\"9.9.9\"}", "{\"version\":\"../../etc\"}", "{}"}) {
            Files.writeString(m.resolve("current.json"), bad);
            var s = ModuleDescriptor.scan(List.of(dir));
            assertTrue(s.problems().isEmpty(), bad + " " + s.problems());
            assertEquals("1.0.0", s.modules().get(0).version(), bad);
        }
    }

    @Test
    void aModuleThatExistsOnlyAsAnUpdateIsFound() throws Exception {
        Path m = dir.resolve("upd");
        install(m.resolve("versions").resolve("2.0.0"), "2.0.0");
        Files.writeString(m.resolve("current.json"), "{\"version\":\"2.0.0\"}");
        assertEquals("2.0.0", ModuleDescriptor.scan(List.of(dir)).modules().get(0).version());
    }
}
