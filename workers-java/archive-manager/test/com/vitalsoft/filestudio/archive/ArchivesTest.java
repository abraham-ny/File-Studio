package com.vitalsoft.filestudio.archive;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import java.util.zip.CRC32;

import static org.junit.jupiter.api.Assertions.*;

class ArchivesTest {
    @TempDir Path tmp;
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    long savedFloor;

    @BeforeEach void save() { savedFloor = Archives.ratioFloor; }
    @AfterEach void restore() { Archives.ratioFloor = savedFloor; }

    JsonObject params(String action, Path archive, Path folder, String... extra) {
        JsonObject p = new JsonObject();
        p.addProperty("archive", archive.toString());
        if (folder != null) p.addProperty("destination", folder.toString());
        p.addProperty("journal_dir", tmp.resolve("journals").toString());
        JsonObject o = new JsonObject();
        o.addProperty("action", action);
        for (int i = 0; i < extra.length; i += 2) o.addProperty(extra[i], extra[i + 1]);
        p.add("options", o);
        return p;
    }

    Map<String, Object> run(JsonObject p) throws Exception {
        out.reset();
        Worker.Reporter r = new Worker.Reporter(new PrintStream(out, true, StandardCharsets.UTF_8));
        return new Archives().handle(p, r, new AtomicBoolean());
    }

    String output() { return out.toString(StandardCharsets.UTF_8); }

    Path sample() throws Exception {
        Path src = tmp.resolve("src");
        Files.createDirectories(src.resolve("sub/deep"));
        Files.writeString(src.resolve("a.txt"), "alpha");
        Files.writeString(src.resolve("sub/b ünï.txt"), "bravo");
        Files.write(src.resolve("sub/deep/c.bin"), new byte[200_000]);
        Files.createDirectories(src.resolve("empty"));
        return src;
    }

    String tree(Path root) throws Exception {
        try (Stream<Path> s = Files.walk(root)) {
            List<String> l = new ArrayList<>();
            s.sorted().forEach(p -> l.add(root.relativize(p) + (Files.isDirectory(p) ? "/" : ":" + size(p))));
            return String.join(" ", l);
        }
    }

    long size(Path p) {
        try { return Files.size(p); } catch (Exception e) { throw new RuntimeException(e); }
    }

    @Test void everyFormatRoundTrips() throws Exception {
        Path src = sample();
        for (String format : List.of("zip", "tar", "tar.gz", "tar.bz2", "tar.xz", "7z")) {
            Path archive = tmp.resolve("out-" + format + "." + format);
            Map<String, Object> made = run(params("create", archive, src, "format", format));
            assertEquals(3L, made.get("files"), format);
            assertTrue(Files.isRegularFile(archive), format);
            Map<String, Object> tested = run(params("test", archive, null));
            assertEquals(0L, tested.get("damaged"), format);
            Path dest = tmp.resolve("x-" + format);
            Map<String, Object> got = run(params("extract", archive, dest));
            assertEquals(3L, got.get("extracted"), format);
            assertEquals(tree(src), tree(dest.resolve("src")), format);
            assertEquals("alpha", Files.readString(dest.resolve("src/a.txt")));
        }
    }

    @Test void listShowsNamesWithoutWriting() throws Exception {
        Path src = sample();
        Path archive = tmp.resolve("a.zip");
        run(params("create", archive, src, "format", "zip", "include_root", "false"));
        run(params("list", archive, null));
        assertTrue(output().contains("sub/deep/c.bin") && output().contains("a.txt"), output());
        assertFalse(Files.exists(tmp.resolve("sub")));
    }

    @Test void zipSlipAndAbsoluteNamesAreRefused() throws Exception {
        Path zip = tmp.resolve("evil.zip");
        try (ZipArchiveOutputStream z = new ZipArchiveOutputStream(zip.toFile())) {
            for (String name : List.of("../escaped.txt", "a/../../escaped2.txt", "/abs.txt", "C:/win.txt", "..\\back.txt", "fine.txt")) {
                z.putArchiveEntry(new ZipArchiveEntry(name));
                z.write("x".getBytes());
                z.closeArchiveEntry();
            }
        }
        Path dest = tmp.resolve("dest");
        Map<String, Object> s = run(params("extract", zip, dest));
        assertEquals(1L, s.get("extracted"));
        assertEquals(5L, s.get("failed"));
        assertTrue(Files.exists(dest.resolve("fine.txt")));
        try (Stream<Path> all = Files.walk(tmp)) {
            assertEquals(0, all.filter(p -> p.getFileName().toString().startsWith("escaped")
                    || p.getFileName().toString().equals("abs.txt") || p.getFileName().toString().equals("back.txt")).count());
        }
    }

    @Test void linksAreNotExtractedAndCannotRedirectLaterFiles() throws Exception {
        Path tar = tmp.resolve("links.tar");
        try (TarArchiveOutputStream t = new TarArchiveOutputStream(Files.newOutputStream(tar))) {
            TarArchiveEntry link = new TarArchiveEntry("link", TarArchiveEntry.LF_SYMLINK);
            link.setLinkName(tmp.resolve("outside").toString());
            t.putArchiveEntry(link);
            t.closeArchiveEntry();
            TarArchiveEntry file = new TarArchiveEntry("link/payload.txt");
            file.setSize(1);
            t.putArchiveEntry(file);
            t.write('x');
            t.closeArchiveEntry();
        }
        Files.createDirectories(tmp.resolve("outside"));
        Path dest = tmp.resolve("dest");
        run(params("extract", tar, dest));
        assertFalse(Files.isSymbolicLink(dest.resolve("link")));
        assertFalse(Files.exists(tmp.resolve("outside/payload.txt")));
    }

    @Test void existingFilesAreNeverOverwritten() throws Exception {
        Path src = sample();
        Path archive = tmp.resolve("a.zip");
        run(params("create", archive, src, "format", "zip", "include_root", "false"));
        Path dest = tmp.resolve("dest");
        Files.createDirectories(dest);
        Files.writeString(dest.resolve("a.txt"), "mine");
        Map<String, Object> s = run(params("extract", archive, dest));
        assertEquals("mine", Files.readString(dest.resolve("a.txt")));
        assertEquals("alpha", Files.readString(dest.resolve("a (2).txt")));
        assertEquals(3L, s.get("extracted"));
        Map<String, Object> skipped = run(params("extract", archive, dest, "conflict", "skip"));
        assertEquals(3L, skipped.get("skipped"));
        assertEquals(0L, skipped.get("extracted"));
        // Creating over an existing archive keeps both too.
        Map<String, Object> again = run(params("create", archive, src, "format", "zip"));
        assertNotEquals(archive.toString(), again.get("archive"));
        assertTrue(Files.exists(archive));
    }

    @Test void damagedEntryIsDetectedAndNotKept() throws Exception {
        Path zip = tmp.resolve("damaged.zip");
        byte[] content = "hello world hello world".getBytes();
        CRC32 crc = new CRC32();
        crc.update(content);
        try (ZipArchiveOutputStream z = new ZipArchiveOutputStream(zip.toFile())) {
            ZipArchiveEntry e = new ZipArchiveEntry("f.txt");
            e.setMethod(java.util.zip.ZipEntry.STORED);
            e.setSize(content.length);
            e.setCrc(crc.getValue());
            z.putArchiveEntry(e);
            z.write(content);
            z.closeArchiveEntry();
        }
        byte[] bytes = Files.readAllBytes(zip);
        int at = new String(bytes, StandardCharsets.ISO_8859_1).indexOf("hello world");
        bytes[at] = 'J';
        Files.write(zip, bytes);
        assertEquals(1L, run(params("test", zip, null)).get("damaged"));
        Path dest = tmp.resolve("dest");
        Map<String, Object> s = run(params("extract", zip, dest));
        assertEquals(1L, s.get("failed"));
        assertFalse(Files.exists(dest.resolve("f.txt")));
    }

    @Test void undoRemovesWhatExtractionCreatedAndKeepsChangedFiles() throws Exception {
        Path src = sample();
        Path archive = tmp.resolve("a.zip");
        run(params("create", archive, src, "format", "zip"));
        Path dest = tmp.resolve("new/dest");
        Map<String, Object> s = run(params("extract", archive, dest));
        String journal = (String) s.get("undo_journal");
        Files.writeString(dest.resolve("src/a.txt"), "edited later");
        JsonObject p = new JsonObject();
        p.addProperty("journal", journal);
        JsonObject o = new JsonObject();
        o.addProperty("action", "undo");
        p.add("options", o);
        Map<String, Object> u = run(p);
        assertTrue((Long) u.get("kept") >= 1, "the edited file and the folders holding it are kept");
        assertTrue(Files.exists(dest.resolve("src/a.txt")), "a changed file must stay");
        assertFalse(Files.exists(dest.resolve("src/sub/deep/c.bin")));
    }

    @Test void archiveBombIsStopped() throws Exception {
        Path zip = tmp.resolve("bomb.zip");
        try (ZipArchiveOutputStream z = new ZipArchiveOutputStream(zip.toFile())) {
            z.putArchiveEntry(new ZipArchiveEntry("zeros.bin"));
            z.write(new byte[8 * 1024 * 1024]);
            z.closeArchiveEntry();
        }
        Archives.ratioFloor = 1024 * 1024;
        Path dest = tmp.resolve("dest");
        Exception e = assertThrows(Exception.class, () -> run(params("extract", zip, dest)));
        assertTrue(e.getMessage().contains("expands"), e.getMessage());
        try (Stream<Path> s = Files.walk(dest)) {
            assertEquals(0, s.filter(Files::isRegularFile).count(), "partial file removed");
        }
    }

    @Test void badInputIsRejected() throws Exception {
        Files.writeString(tmp.resolve("x.rar"), "nope");
        assertThrows(IllegalArgumentException.class, () -> run(params("list", tmp.resolve("x.rar"), null)));
        assertThrows(IllegalArgumentException.class, () -> run(params("extract", tmp.resolve("missing.zip"), tmp.resolve("d"))));
        assertThrows(IllegalArgumentException.class, () -> run(params("explode", tmp.resolve("a.zip"), null)));
        assertNull(Archives.safeName(".."));
        assertEquals("a/b", Archives.safeName("./a//b/."));
    }

    @Test void createLeavesNoTemporaryFileAndSkipsLinks() throws Exception {
        Path src = sample();
        try {
            Files.createSymbolicLink(src.resolve("lnk"), tmp);
        } catch (Exception unsupported) {
            return;
        }
        Path archive = tmp.resolve("a.tar.gz");
        Map<String, Object> s = run(params("create", archive, src, "format", "tar.gz"));
        assertEquals(3L, s.get("files"));
        assertTrue(output().contains("links are not archived"));
        try (Stream<Path> l = Files.list(tmp)) {
            assertEquals(0, l.filter(p -> p.getFileName().toString().endsWith(".part")).count());
        }
    }

    /** Like a shell's pipe: the start line, then silence. End-of-input would mean "the shell is gone". */
    static java.io.InputStream openAfter(byte[] first) {
        return new java.io.InputStream() {
            int at;

            @Override public int read() throws java.io.IOException {
                if (at < first.length) return first[at++] & 0xff;
                try { Thread.sleep(60_000); } catch (InterruptedException e) { return -1; }
                return -1;
            }

            @Override public int read(byte[] b, int off, int len) throws java.io.IOException {
                if (at < first.length) {
                    int n = Math.min(len, first.length - at);
                    System.arraycopy(first, at, b, off, n);
                    at += n;
                    return n;
                }
                return read() < 0 ? -1 : 0;
            }
        };
    }

    @Test void wholeProtocolJob() throws Exception {
        Path src = sample();
        JsonObject start = new JsonObject();
        start.addProperty("protocol", 1);
        start.addProperty("type", "start");
        start.addProperty("job_id", "j1");
        start.add("params", params("create", tmp.resolve("p.zip"), src, "format", "zip"));
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        int code = Worker.run(openAfter((start + "\n").getBytes(StandardCharsets.UTF_8)),
                new PrintStream(bytes, true, StandardCharsets.UTF_8), new Archives()::handle);
        assertEquals(0, code);
        List<String> types = new ArrayList<>();
        for (String line : bytes.toString(StandardCharsets.UTF_8).split("\n")) {
            types.add(JsonParser.parseString(line).getAsJsonObject().get("type").getAsString());
        }
        assertEquals("ready", types.get(0));
        assertEquals("started", types.get(1));
        assertEquals("completed", types.get(types.size() - 1));
        assertTrue(Files.exists(tmp.resolve("p.zip")));
        // A bad start is rejected without a job.
        ByteArrayOutputStream bad = new ByteArrayOutputStream();
        assertEquals(2, Worker.run(new ByteArrayInputStream("{}\n".getBytes()), new PrintStream(bad, true), new Archives()::handle));
    }

    @Test void compoundExtensionsStayTogetherInNewNames(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("a.tar.gz"), "x");
        Files.writeString(dir.resolve("b.txt"), "x");
        assertEquals("a (2).tar.gz", Archives.uniqueName(dir, "a.tar.gz"));
        assertEquals("b (2).txt", Archives.uniqueName(dir, "b.txt"));
    }

    @Test void windowsNameRulesAreRecognised() {
        assertFalse(Archives.windowsSafe("CON"));
        assertFalse(Archives.windowsSafe("nul.txt"));
        assertFalse(Archives.windowsSafe("name."));
        assertFalse(Archives.windowsSafe("a:stream"));
        assertTrue(Archives.windowsSafe("console.txt"));
    }
}
