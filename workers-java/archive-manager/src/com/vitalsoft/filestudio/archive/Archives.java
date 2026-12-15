package com.vitalsoft.filestudio.archive;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.apache.commons.compress.archivers.ArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.archivers.zip.Zip64Mode;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.apache.commons.compress.archivers.zip.ZipFile;
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry;
import org.apache.commons.compress.archivers.sevenz.SevenZFile;
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile;
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream;
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream;
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream;
import org.apache.commons.compress.compressors.xz.XZCompressorOutputStream;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import java.util.zip.CRC32;

/**
 * Lists, tests, extracts and creates archives.
 *
 * <p>Only formats chosen by file extension are opened (zip, tar, tar.gz, tar.bz2, tar.xz, 7z); content is never
 * sniffed, so formats that were not asked for (DUMP, Pack200, ...) are never reached. Nothing is overwritten,
 * entry names cannot leave the destination, links are not created and size limits stop archive bombs.
 */
public final class Archives {
    /** Thrown when the shell asked the job to stop. */
    public static final class Cancelled extends Exception {
        private static final long serialVersionUID = 1L;
    }

    static final long MAX_ENTRIES = 500_000;
    static long ratioFloor = 1L << 30; // not final so that tests can use small archives
    static final long RATIO = 200;
    private static final Gson GSON = new Gson();
    private static final Pattern DRIVE = Pattern.compile("^[A-Za-z]:.*");

    /** What a reader knows about one entry. */
    record Info(String name, boolean dir, boolean link, boolean special, long size, long modified, long crc,
                boolean unreadable) { }

    interface Visitor {
        void visit(Info info, InputStream data) throws Exception;
    }

    private record Request(Path archive, Path folder, String action, String conflict, String format,
                           boolean includeRoot, long maxBytes, Path journalDir, List<String> ignore, Path journal) { }

    private Worker.Reporter report;
    private AtomicBoolean cancelled;

    public Map<String, Object> handle(JsonObject params, Worker.Reporter reporter, AtomicBoolean cancel) throws Exception {
        this.report = reporter;
        this.cancelled = cancel;
        JsonObject o = params.has("options") ? params.getAsJsonObject("options") : new JsonObject();
        String action = str(o, "action", "list");
        if (action.equals("undo")) {
            return undo(path(params, "journal", true));
        }
        if (!List.of("list", "test", "extract", "create").contains(action)) {
            throw new IllegalArgumentException("Unknown action.");
        }
        String conflict = str(o, "conflict", "rename");
        if (!conflict.equals("rename") && !conflict.equals("skip")) {
            throw new IllegalArgumentException("Unknown conflict policy.");
        }
        double gb = o.has("max_gb") ? o.get("max_gb").getAsDouble() : 20;
        if (gb < 1 || gb > 1000) {
            throw new IllegalArgumentException("The size limit must be between 1 and 1000 GB.");
        }
        List<String> ignore = new ArrayList<>();
        if (params.has("ignore") && params.get("ignore").isJsonArray()) {
            for (JsonElement e : params.getAsJsonArray("ignore")) {
                ignore.add(e.getAsString());
            }
        }
        Request r = new Request(path(params, "archive", true), path(params, "destination", false), action, conflict,
                str(o, "format", "zip"), !o.has("include_root") || o.get("include_root").getAsBoolean(),
                (long) (gb * (1L << 30)), path(params, "journal_dir", false), ignore, null);
        return switch (action) {
            case "create" -> create(r);
            case "extract" -> extract(r);
            default -> scan(r, action.equals("test"));
        };
    }

    // ---- reading ----

    static String kindOf(String fileName) {
        String n = fileName.toLowerCase(Locale.ROOT);
        if (n.endsWith(".zip")) return "zip";
        if (n.endsWith(".tar.gz") || n.endsWith(".tgz")) return "tar.gz";
        if (n.endsWith(".tar.bz2") || n.endsWith(".tbz2") || n.endsWith(".tbz")) return "tar.bz2";
        if (n.endsWith(".tar.xz") || n.endsWith(".txz")) return "tar.xz";
        if (n.endsWith(".tar")) return "tar";
        if (n.endsWith(".7z")) return "7z";
        throw new IllegalArgumentException("This file type is not supported. Supported: zip, tar, tar.gz, tar.bz2, tar.xz, 7z.");
    }

    /** Counts the compressed bytes read so that progress can be shown. */
    private static final class Counting extends FilterInputStream {
        long count;

        Counting(InputStream in) {
            super(in);
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b >= 0) count++;
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            if (n > 0) count += n;
            return n;
        }
    }

    private void read(Path archive, Visitor visitor) throws Exception {
        long fileSize = Files.size(archive);
        switch (kindOf(archive.getFileName().toString())) {
            case "zip" -> readZip(archive, visitor);
            case "7z" -> read7z(archive, visitor);
            default -> {
                String kind = kindOf(archive.getFileName().toString());
                Counting counting = new Counting(new BufferedInputStream(Files.newInputStream(archive)));
                try (counting) {
                    InputStream decoded = switch (kind) {
                        case "tar.gz" -> new GzipCompressorInputStream(counting);
                        case "tar.bz2" -> new BZip2CompressorInputStream(counting);
                        case "tar.xz" -> new XZCompressorInputStream(counting, false, 256 * 1024);
                        default -> counting;
                    };
                    try (TarArchiveInputStream tar = new TarArchiveInputStream(decoded, "UTF-8")) {
                        TarArchiveEntry e;
                        long seen = 0;
                        while ((e = tar.getNextEntry()) != null) {
                            check();
                            if (++seen > MAX_ENTRIES) throw new IOException("The archive has too many entries.");
                            boolean special = !e.isFile() && !e.isDirectory() && !e.isSymbolicLink() && !e.isLink();
                            report.progress(fileSize == 0 ? null : Math.min(99.0, counting.count * 100.0 / fileSize), seen + " entries");
                            visitor.visit(new Info(e.getName(), e.isDirectory(), e.isSymbolicLink() || e.isLink(), special,
                                    e.getSize(), e.getModTime() == null ? -1 : e.getModTime().getTime(), -1, false), tar);
                        }
                    }
                }
            }
        }
    }

    private void readZip(Path archive, Visitor visitor) throws Exception {
        try (ZipFile zip = new ZipFile(archive.toFile())) {
            var entries = zip.getEntries();
            long total = 0;
            for (var it = zip.getEntries(); it.hasMoreElements(); it.nextElement()) total++;
            long seen = 0;
            while (entries.hasMoreElements()) {
                check();
                ZipArchiveEntry e = entries.nextElement();
                if (++seen > MAX_ENTRIES) throw new IOException("The archive has too many entries.");
                report.progress(total == 0 ? null : Math.min(99.0, seen * 100.0 / total), seen + " of " + total + " entries");
                boolean readable = zip.canReadEntryData(e);
                Info info = new Info(e.getName(), e.isDirectory(), e.isUnixSymlink(), false, e.getSize(), e.getTime(),
                        e.getCrc(), !readable && !e.isDirectory());
                if (info.unreadable() || e.isDirectory() || e.isUnixSymlink()) {
                    visitor.visit(info, InputStream.nullInputStream());
                } else {
                    try (InputStream in = zip.getInputStream(e)) {
                        visitor.visit(info, in);
                    }
                }
            }
        }
    }

    private void read7z(Path archive, Visitor visitor) throws Exception {
        try (SevenZFile z = new SevenZFile(archive.toFile())) {
            long seen = 0;
            SevenZArchiveEntry e;
            while ((e = z.getNextEntry()) != null) {
                check();
                if (++seen > MAX_ENTRIES) throw new IOException("The archive has too many entries.");
                report.progress(null, seen + " entries");
                boolean link = e.getHasWindowsAttributes() && ((e.getWindowsAttributes() >>> 16) & 0170000) == 0120000;
                long crc = e.getHasCrc() ? e.getCrcValue() : -1;
                long time = e.getHasLastModifiedDate() ? e.getLastModifiedTime().toMillis() : -1;
                SevenZFile file = z;
                InputStream data = new InputStream() {
                    @Override
                    public int read() throws IOException {
                        return file.read();
                    }

                    @Override
                    public int read(byte[] b, int off, int len) throws IOException {
                        return file.read(b, off, len);
                    }
                };
                visitor.visit(new Info(e.getName(), e.isDirectory(), link, false, e.getSize(), time, crc, e.isAntiItem()), data);
            }
        }
    }

    private void check() throws Cancelled {
        if (cancelled.get()) throw new Cancelled();
    }

    private Map<String, Object> scan(Request r, boolean test) throws Exception {
        requireFile(r.archive());
        long archiveSize = Files.size(r.archive());
        long[] n = new long[3]; // entries, damaged, bytes
        read(r.archive(), (info, data) -> {
            n[0]++;
            String status = "ok";
            if (info.unreadable()) {
                status = "cannot be read (encrypted or unsupported)";
                n[1]++;
            } else if (test && !info.dir() && !info.link() && !info.special()) {
                // Testing reads everything, so it obeys the same limits as extracting.
                long room = Math.min(r.maxBytes(), Math.max(ratioFloor, RATIO * archiveSize)) - n[2];
                long[] counted = drain(data, room);
                n[2] += counted[0];
                if (info.crc() >= 0 && info.crc() != counted[1]) {
                    status = "damaged (checksum does not match)";
                    n[1]++;
                }
            }
            String kind = info.dir() ? "folder" : info.link() ? "link" : info.special() ? "special" : "file";
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("path", info.name());
            item.put("kind", kind);
            item.put("size", Math.max(info.size(), 0));
            item.put("modified", info.modified() < 0 ? "" : Instant.ofEpochMilli(info.modified()).toString());
            item.put("status", status);
            report.item(item);
        });
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("entries", n[0]);
        if (test) {
            s.put("damaged", n[1]);
            s.put("checked_bytes", n[2]);
        }
        return s;
    }

    private long[] drain(InputStream in, long room) throws Exception {
        CRC32 crc = new CRC32();
        byte[] buf = new byte[64 * 1024];
        long total = 0;
        int n;
        while ((n = in.read(buf)) > 0) {
            check();
            crc.update(buf, 0, n);
            total += n;
            if (total > room) throw new IOException("Stopped: the archive expands beyond the size limit.");
        }
        return new long[] {total, crc.getValue()};
    }

    // ---- names ----

    /** A relative path made only of safe segments, or null when the name could escape the destination. */
    static String safeName(String raw) {
        if (raw == null || raw.indexOf('\0') >= 0) return null;
        String name = raw.replace('\\', '/');
        if (name.startsWith("/") || DRIVE.matcher(name).matches()) return null;
        List<String> parts = new ArrayList<>();
        for (String p : name.split("/")) {
            if (p.isEmpty() || p.equals(".")) continue;
            if (p.equals("..")) return null;
            if (WINDOWS && !windowsSafe(p)) return null;
            parts.add(p);
        }
        return parts.isEmpty() ? null : String.join("/", parts);
    }

    static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase().contains("win");
    private static final Pattern RESERVED = Pattern.compile("(?i)(con|prn|aux|nul|com[1-9]|lpt[1-9])(\\..*)?");

    /** Names Windows cannot store or treats specially (devices, streams, trailing dot or space). */
    static boolean windowsSafe(String part) {
        return part.indexOf(':') < 0 && !part.endsWith(".") && !part.endsWith(" ") && !RESERVED.matcher(part).matches();
    }

    /** True when any existing part of the path from root down is a link. */
    private static boolean throughLink(Path root, Path target) {
        Path p = root;
        for (Path part : root.relativize(target)) {
            p = p.resolve(part);
            if (Files.isSymbolicLink(p)) return true;
        }
        return false;
    }

    static String uniqueName(Path dir, String name) {
        int dot = name.lastIndexOf('.');
        String lower = name.toLowerCase();
        for (String compound : new String[] {".tar.gz", ".tar.bz2", ".tar.xz"}) {
            if (lower.endsWith(compound) && name.length() > compound.length()) {
                dot = name.length() - compound.length();
            }
        }
        String stem = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 2; i < 10_000; i++) {
            String candidate = stem + " (" + i + ")" + ext;
            if (!Files.exists(dir.resolve(candidate), LinkOption.NOFOLLOW_LINKS)) return candidate;
        }
        throw new IllegalStateException("No free name for " + name);
    }

    // ---- extract ----

    private Map<String, Object> extract(Request r) throws Exception {
        requireFile(r.archive());
        if (r.folder() == null || !r.folder().isAbsolute()) throw new IllegalArgumentException("Choose a folder to extract to.");
        Path dest = r.folder().normalize();
        List<Map<String, Object>> journal = new ArrayList<>();
        List<Path> madeDirs = new ArrayList<>();
        if (!Files.exists(dest)) {
            Files.createDirectories(dest);
            madeDirs.add(dest);
        }
        if (!Files.isDirectory(dest)) throw new IllegalArgumentException("The destination is not a folder.");
        long archiveSize = Files.size(r.archive());
        long[] c = new long[4]; // extracted, skipped, failed, bytes
        try {
            read(r.archive(), (info, data) -> extractOne(r, dest, archiveSize, info, data, c, journal, madeDirs));
        } catch (Cancelled | IOException | RuntimeException e) {
            // Keep the undo record for what was already written, then let the failure through.
            writeJournal(r, dest, journal, madeDirs);
            throw e;
        }
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("extracted", c[0]);
        s.put("skipped", c[1]);
        s.put("failed", c[2]);
        s.put("bytes", c[3]);
        String j = writeJournal(r, dest, journal, madeDirs);
        if (j != null) s.put("undo_journal", j);
        return s;
    }

    private void extractOne(Request r, Path dest, long archiveSize, Info info, InputStream data, long[] c,
                            List<Map<String, Object>> journal, List<Path> madeDirs) throws Exception {
        String rel = safeName(info.name());
        if (rel == null) {
            report.fileError(info.name(), "unsafe-name", "Skipped: the name would leave the destination folder.");
            c[2]++;
            item(info.name(), 0, "skipped (unsafe name)");
            return;
        }
        Path target;
        try {
            target = dest.resolve(rel).normalize();
        } catch (InvalidPathException e) {
            report.fileError(info.name(), "bad-name", "Skipped: the name is not valid on this system.");
            c[2]++;
            return;
        }
        if (!target.startsWith(dest) || target.equals(dest) || throughLink(dest, target)) {
            report.fileError(info.name(), "unsafe-name", "Skipped: the path goes through a link or outside the destination.");
            c[2]++;
            return;
        }
        if (info.link() || info.special()) {
            report.warning("Skipped " + info.name() + ": links and special files are not extracted.");
            c[1]++;
            item(rel, 0, "skipped (link)");
            return;
        }
        if (info.unreadable()) {
            report.fileError(info.name(), "unreadable", "Skipped: encrypted or unsupported entry.");
            c[2]++;
            return;
        }
        if (info.dir()) {
            makeDirs(dest, target, madeDirs);
            return;
        }
        makeDirs(dest, target.getParent(), madeDirs);
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            if (r.conflict().equals("skip")) {
                c[1]++;
                item(rel, info.size(), "skipped (exists)");
                return;
            }
            target = target.resolveSibling(uniqueName(target.getParent(), target.getFileName().toString()));
        }
        CRC32 crc = new CRC32();
        long written = 0;
        boolean ok = false;
        // Only a file this run created may be deleted again; CREATE_NEW fails if someone else made it first.
        OutputStream opened = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        try (OutputStream out = new BufferedOutputStream(opened)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = data.read(buf)) > 0) {
                check();
                written += n;
                c[3] += n;
                if (c[3] > r.maxBytes()) throw new IOException("Stopped: the archive expands beyond the size limit.");
                if (c[3] > ratioFloor && c[3] > RATIO * archiveSize) {
                    throw new IOException("Stopped: the archive expands far more than a normal archive does.");
                }
                crc.update(buf, 0, n);
                out.write(buf, 0, n);
            }
            ok = true;
        } finally {
            if (!ok) Files.deleteIfExists(target); // never leave a half-written file behind
        }
        if (info.crc() >= 0 && info.crc() != crc.getValue()) {
            Files.deleteIfExists(target);
            report.fileError(info.name(), "damaged", "The checksum does not match; the file was not kept.");
            c[2]++;
            item(rel, written, "failed (damaged)");
            return;
        }
        if (info.modified() > 0) {
            try {
                Files.setLastModifiedTime(target, FileTime.fromMillis(info.modified()));
            } catch (IOException ignored) {
                // The time is a courtesy.
            }
        }
        Map<String, Object> op = new LinkedHashMap<>();
        op.put("kind", "copy");
        op.put("from", "");
        op.put("to", target.toString());
        op.put("size", written);
        journal.add(op);
        c[0]++;
        item(rel, written, "extracted");
    }

    private void makeDirs(Path root, Path dir, List<Path> made) throws IOException {
        Path p = root;
        for (Path part : root.relativize(dir)) {
            p = p.resolve(part);
            if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectory(p);
                made.add(p);
            } else if (!Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException(p.getFileName() + " exists and is not a folder.");
            }
        }
    }

    private void item(String path, long size, String status) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("path", path);
        m.put("kind", "file");
        m.put("size", size);
        m.put("modified", "");
        m.put("status", status);
        report.item(m);
    }

    // ---- journal / undo ----

    private String writeJournal(Request r, Path dest, List<Map<String, Object>> ops, List<Path> dirs) {
        if (r.journalDir() == null || (ops.isEmpty() && dirs.isEmpty())) return null;
        try {
            List<Map<String, Object>> all = new ArrayList<>(ops);
            for (int i = dirs.size() - 1; i >= 0; i--) {
                Map<String, Object> op = new LinkedHashMap<>();
                op.put("kind", "dir");
                op.put("from", "");
                op.put("to", dirs.get(i).toString());
                op.put("size", 0);
                all.add(op);
            }
            Map<String, Object> j = new LinkedHashMap<>();
            j.put("version", 1);
            j.put("module", Worker.ID);
            j.put("created", Instant.now().toString());
            j.put("ops", all);
            Files.createDirectories(r.journalDir());
            Path file = r.journalDir().resolve(Worker.ID + "-" + System.currentTimeMillis() + ".json");
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, GSON.toJson(j));
            Files.move(tmp, file);
            return file.toString();
        } catch (IOException e) {
            report.warning("The undo record could not be saved: " + e.getMessage());
            return null;
        }
    }

    private Map<String, Object> undo(Path journal) throws Exception {
        JsonObject j = GSON.fromJson(Files.readString(journal), JsonObject.class);
        if (j == null || !j.has("version") || j.get("version").getAsInt() != 1 || !j.has("ops")) {
            throw new IllegalArgumentException("This undo record is not valid.");
        }
        long removed = 0, kept = 0;
        for (JsonElement e : j.getAsJsonArray("ops")) {
            check();
            JsonObject op = e.getAsJsonObject();
            Path to = Path.of(op.get("to").getAsString());
            String kind = op.get("kind").getAsString();
            if (!Files.exists(to, LinkOption.NOFOLLOW_LINKS)) continue;
            if (kind.equals("copy") && Files.isRegularFile(to, LinkOption.NOFOLLOW_LINKS)
                    && Files.size(to) == op.get("size").getAsLong()) {
                Files.delete(to);
                removed++;
            } else if (kind.equals("dir") && Files.isDirectory(to, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    Files.delete(to);
                    removed++;
                } catch (IOException notEmpty) {
                    kept++;
                    report.warning(to + " was kept because it is not empty.");
                }
            } else {
                kept++;
                report.warning(to + " was kept because it has changed since.");
            }
        }
        if (kept == 0) {
            Files.move(journal, journal.resolveSibling(journal.getFileName() + ".undone"));
        }
        return new LinkedHashMap<>(Map.of("restored", removed, "kept", kept));
    }

    // ---- create ----

    private Map<String, Object> create(Request r) throws Exception {
        if (r.archive() == null || !r.archive().isAbsolute()) throw new IllegalArgumentException("Choose where to save the archive.");
        Path source = r.folder();
        if (source == null || !Files.isDirectory(source)) throw new IllegalArgumentException("Choose an existing folder to archive.");
        source = source.toAbsolutePath().normalize();
        String format = r.format();
        if (!List.of("zip", "tar", "tar.gz", "tar.bz2", "tar.xz", "7z").contains(format)) throw new IllegalArgumentException("Unknown format.");
        Path target = r.archive().normalize();
        String name = target.getFileName().toString();
        if (!name.toLowerCase(Locale.ROOT).endsWith("." + format)) {
            name = name + "." + format;
            target = target.resolveSibling(name);
        }
        Path parent = target.getParent();
        if (parent == null || !Files.isDirectory(parent)) throw new IllegalArgumentException("The folder for the archive does not exist.");
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            if (r.conflict().equals("skip")) throw new IllegalStateException("The archive already exists and nothing was changed.");
            target = target.resolveSibling(uniqueName(parent, name));
        }
        if (target.startsWith(source)) {
            report.warning("The archive is inside the folder being archived; it is left out of itself.");
        }
        Path temp = target.resolveSibling(".filestudio-" + target.getFileName() + ".part");
        Files.deleteIfExists(temp);
        List<PathMatcher> ignore = new ArrayList<>();
        for (String g : r.ignore()) {
            try {
                ignore.add(java.nio.file.FileSystems.getDefault().getPathMatcher("glob:" + g));
            } catch (RuntimeException ignored) {
                // A bad pattern ignores nothing.
            }
        }
        String top = r.includeRoot() && source.getFileName() != null ? source.getFileName().toString() + "/" : "";
        List<Path[]> files = new ArrayList<>(); // {absolute, relative}
        List<Path> dirs = new ArrayList<>();
        collect(source, source, target, temp, ignore, files, dirs);
        long[] c = new long[3]; // files, folders, bytes
        boolean ok = false;
        try {
            switch (format) {
                case "7z" -> write7z(temp, top, files, dirs, c);
                case "zip" -> {
                    try (ZipArchiveOutputStream z = new ZipArchiveOutputStream(Files.newByteChannel(temp,
                            StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
                        z.setUseZip64(Zip64Mode.AsNeeded);
                        z.setEncoding("UTF-8");
                        for (Path d : dirs) {
                            ZipArchiveEntry e = new ZipArchiveEntry(top + unix(source.relativize(d)) + "/");
                            e.setTime(Files.getLastModifiedTime(d).toMillis());
                            z.putArchiveEntry(e);
                            z.closeArchiveEntry();
                            c[1]++;
                        }
                        for (Path[] f : files) {
                            ZipArchiveEntry e = new ZipArchiveEntry(top + unix(f[1]));
                            e.setTime(Files.getLastModifiedTime(f[0]).toMillis());
                            z.putArchiveEntry(e);
                            c[2] += copyIn(f[0], z);
                            z.closeArchiveEntry();
                            c[0]++;
                            item(top + unix(f[1]), Files.size(f[0]), "added");
                        }
                    }
                }
                default -> {
                    try (OutputStream raw = new BufferedOutputStream(Files.newOutputStream(temp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
                        OutputStream packed = switch (format) {
                            case "tar.gz" -> new GzipCompressorOutputStream(raw);
                            case "tar.bz2" -> new BZip2CompressorOutputStream(raw);
                            case "tar.xz" -> new XZCompressorOutputStream(raw);
                            default -> raw;
                        };
                        try (TarArchiveOutputStream t = new TarArchiveOutputStream(packed, "UTF-8")) {
                            t.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
                            t.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX);
                            for (Path d : dirs) {
                                TarArchiveEntry e = new TarArchiveEntry(top + unix(source.relativize(d)) + "/");
                                e.setModTime(Files.getLastModifiedTime(d).toMillis());
                                t.putArchiveEntry(e);
                                t.closeArchiveEntry();
                                c[1]++;
                            }
                            for (Path[] f : files) {
                                TarArchiveEntry e = new TarArchiveEntry(top + unix(f[1]));
                                long size = Files.size(f[0]);
                                e.setSize(size);
                                e.setModTime(Files.getLastModifiedTime(f[0]).toMillis());
                                t.putArchiveEntry(e);
                                long copied = copyIn(f[0], t);
                                if (copied != size) throw new IOException(f[1] + " changed while it was being archived.");
                                t.closeArchiveEntry();
                                c[2] += copied;
                                c[0]++;
                                item(top + unix(f[1]), size, "added");
                            }
                        }
                    }
                }
            }
            check();
            Files.move(temp, target); // no REPLACE_EXISTING: an archive that appeared meanwhile is never overwritten
            ok = true;
        } catch (FileAlreadyExistsException e) {
            throw new IOException("An archive with that name appeared while this one was being written.");
        } finally {
            if (!ok) Files.deleteIfExists(temp);
        }
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("files", c[0]);
        s.put("folders", c[1]);
        s.put("bytes", c[2]);
        s.put("archive", target.toString());
        s.put("archive_bytes", Files.size(target));
        List<Map<String, Object>> ops = new ArrayList<>();
        Map<String, Object> op = new LinkedHashMap<>();
        op.put("kind", "copy");
        op.put("from", "");
        op.put("to", target.toString());
        op.put("size", Files.size(target));
        ops.add(op);
        String j = writeJournal(r, source, ops, List.of());
        if (j != null) s.put("undo_journal", j);
        return s;
    }

    private void write7z(Path temp, String top, List<Path[]> files, List<Path> dirs, long[] c) throws Exception {
        try (SevenZOutputFile z = new SevenZOutputFile(temp.toFile())) {
            for (Path d : dirs) {
                SevenZArchiveEntry e = z.createArchiveEntry(d.toFile(), top + dirNames.get(d) + "/");
                z.putArchiveEntry(e);
                z.closeArchiveEntry();
                c[1]++;
            }
            for (Path[] f : files) {
                String n = top + unix(f[1]);
                SevenZArchiveEntry e = z.createArchiveEntry(f[0].toFile(), n);
                z.putArchiveEntry(e);
                try (InputStream in = new BufferedInputStream(Files.newInputStream(f[0]))) {
                    byte[] buf = new byte[64 * 1024];
                    int k;
                    long total = 0;
                    while ((k = in.read(buf)) > 0) {
                        check();
                        z.write(buf, 0, k);
                        total += k;
                    }
                    c[2] += total;
                }
                z.closeArchiveEntry();
                c[0]++;
                item(n, Files.size(f[0]), "added");
            }
            z.finish();
        }
    }

    // Relative names of the folders found by collect().
    private final Map<Path, String> dirNames = new HashMap<>();

    private long copyIn(Path file, OutputStream out) throws Exception {
        long total = 0;
        try (InputStream in = new BufferedInputStream(Files.newInputStream(file))) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                check();
                out.write(buf, 0, n);
                total += n;
            }
        }
        return total;
    }

    /** Lists files and folders in a stable order. Links are never followed or stored. */
    private void collect(Path root, Path dir, Path target, Path temp, List<PathMatcher> ignore,
                         List<Path[]> files, List<Path> dirs) throws Exception {
        List<Path> children = new ArrayList<>();
        try (DirectoryStream<Path> s = Files.newDirectoryStream(dir)) {
            s.forEach(children::add);
        }
        children.sort(null);
        for (Path child : children) {
            check();
            Path name = child.getFileName();
            if (child.equals(target) || child.equals(temp) || ignore.stream().anyMatch(m -> m.matches(name))) continue;
            if (Files.isSymbolicLink(child)) {
                report.warning("Skipped " + root.relativize(child) + ": links are not archived.");
                continue;
            }
            if (Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) {
                dirs.add(child);
                dirNames.put(child, unix(root.relativize(child)));
                collect(root, child, target, temp, ignore, files, dirs);
            } else if (Files.isRegularFile(child, LinkOption.NOFOLLOW_LINKS)) {
                files.add(new Path[] {child, root.relativize(child)});
                if (files.size() > MAX_ENTRIES) throw new IOException("The folder has too many files.");
            }
        }
    }

    private static String unix(Path p) {
        List<String> parts = new ArrayList<>();
        p.forEach(x -> parts.add(x.toString()));
        return String.join("/", parts);
    }

    // ---- small helpers ----

    private static void requireFile(Path p) {
        if (p == null || !Files.isRegularFile(p)) throw new IllegalArgumentException("Choose an archive file.");
    }

    private static String str(JsonObject o, String name, String fallback) {
        return o.has(name) && o.get(name).isJsonPrimitive() ? o.get(name).getAsString() : fallback;
    }

    private static Path path(JsonObject o, String name, boolean required) {
        String s = str(o, name, "");
        if (s.isBlank()) {
            if (required) throw new IllegalArgumentException("Missing " + name + ".");
            return null;
        }
        Path p = Path.of(s);
        if (!p.isAbsolute()) throw new IllegalArgumentException(name + " must be an absolute path.");
        return p;
    }
}
