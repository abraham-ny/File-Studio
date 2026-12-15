package com.vitalsoft.filestudio.application;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Keeps a writable copy of the modules that came with an installed FileStudio.
 *
 * <p>An installed application folder (Program Files, /opt, an app bundle) is read-only for the person using it, and on
 * macOS changing files inside the bundle would also break its signature. The updater, though, installs module updates
 * next to the shipped files. So a packaged build points {@code -Dfilestudio.bundledModules} at its read-only
 * {@code modules} folder and FileStudio works from a copy in the data folder instead:
 *
 * <ul>
 *   <li>a module that is not in the copy yet is copied;</li>
 *   <li>a module whose shipped version is newer than the copy's is replaced (the application was updated), keeping
 *       the {@code versions} folder and {@code current.json} that the updater wrote (the shell ignores a pointer that is
 *       not newer than the shipped files);</li>
 *   <li>a module with the same version is refreshed once per application version (a rebuilt binary must not be
 *       skipped just because nobody changed the number), recorded in {@code .seeded};</li>
 *   <li>a copy that is newer than the shipped module (the person updated it) is left alone.</li>
 * </ul>
 *
 * Nothing is ever deleted outside the module folder of the module being replaced, and a failure for one module is
 * reported but does not stop the others.
 */
public final class ModuleSeeder {
    private static final Pattern SEMVER = Pattern.compile("^(\\d+)\\.(\\d+)\\.(\\d+)$");
    private static final String STAMP = ".seeded";

    public record Result(List<String> copied, List<String> replaced, List<String> kept, List<String> problems) { }

    private ModuleSeeder() { }

    public static Result seed(Path bundled, Path target, String appVersion) {
        List<String> copied = new ArrayList<>(), replaced = new ArrayList<>(), kept = new ArrayList<>(), problems = new ArrayList<>();
        try {
            Files.createDirectories(target);
            recoverInterrupted(target);
        } catch (IOException e) {
            problems.add("modules folder: " + e.getMessage());
            return new Result(copied, replaced, kept, problems);
        }
        List<Path> sources = new ArrayList<>();
        if (Files.isDirectory(bundled)) {
            try (DirectoryStream<Path> s = Files.newDirectoryStream(bundled)) {
                for (Path p : s) {
                    if (Files.isRegularFile(p.resolve("module.json")) && validName(p.getFileName().toString())) {
                        sources.add(p);
                    }
                }
            } catch (IOException e) {
                problems.add("bundled modules: " + e.getMessage());
            }
        }
        sources.sort(Comparator.comparing(Path::toString));
        for (Path source : sources) {
            String name = source.getFileName().toString();
            Path dest = target.resolve(name);
            try {
                String shipped = version(source.resolve("module.json"));
                String have = Files.isRegularFile(dest.resolve("module.json")) ? version(dest.resolve("module.json")) : null;
                if (have == null) {
                    copyFresh(source, dest, null);
                    stamp(dest, appVersion);
                    copied.add(name);
                    continue;
                }
                int c = compare(shipped, have);
                boolean refresh = c == 0 && !appVersion.equals(readStamp(dest));
                if (c > 0 || refresh) {
                    copyFresh(source, dest, dest);
                    stamp(dest, appVersion);
                    replaced.add(name);
                } else {
                    kept.add(name);
                }
            } catch (IOException | RuntimeException e) {
                problems.add(name + ": " + e.getMessage());
            }
        }
        return new Result(copied, replaced, kept, problems);
    }

    /** Copies into a temporary folder, then swaps it in, carrying over what the updater wrote. */
    private static void copyFresh(Path source, Path dest, Path existing) throws IOException {
        Path parent = dest.getParent();
        Path tmp = parent.resolve(".tmp-" + dest.getFileName());
        Path old = parent.resolve(".old-" + dest.getFileName());
        deleteTree(tmp);
        deleteTree(old);
        copyTree(source, tmp);
        if (existing != null && Files.isDirectory(existing)) {
            Files.move(existing, old, StandardCopyOption.ATOMIC_MOVE);
            for (String keep : new String[] {"versions", "current.json"}) {
                Path from = old.resolve(keep);
                if (Files.exists(from)) {
                    Files.move(from, tmp.resolve(keep));
                }
            }
        }
        Files.move(tmp, dest, StandardCopyOption.ATOMIC_MOVE);
        deleteTree(old);
    }

    /** A crash between the two renames leaves ".old-x" and no "x": put it back. Anything else half-done is dropped. */
    private static void recoverInterrupted(Path target) throws IOException {
        try (DirectoryStream<Path> s = Files.newDirectoryStream(target, ".old-*")) {
            for (Path old : s) {
                Path back = target.resolve(old.getFileName().toString().substring(".old-".length()));
                if (!Files.exists(back)) {
                    Files.move(old, back);
                } else {
                    deleteTree(old);
                }
            }
        }
        try (DirectoryStream<Path> s = Files.newDirectoryStream(target, ".tmp-*")) {
            for (Path tmp : s) {
                deleteTree(tmp);
            }
        }
    }

    private static void copyTree(Path from, Path to) throws IOException {
        try (Stream<Path> walk = Files.walk(from)) {
            for (Path p : (Iterable<Path>) walk::iterator) {
                Path dest = to.resolve(from.relativize(p).toString());
                if (Files.isDirectory(p)) {
                    Files.createDirectories(dest);
                } else if (Files.isRegularFile(p)) {
                    Files.copy(p, dest, StandardCopyOption.REPLACE_EXISTING);
                    if (Files.isExecutable(p)) {
                        dest.toFile().setExecutable(true, false);
                    }
                }
            }
        }
    }

    private static void deleteTree(Path p) throws IOException {
        if (!Files.exists(p)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(p)) {
            for (Path x : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(x);
            }
        }
    }

    private static void stamp(Path dir, String appVersion) throws IOException {
        Files.writeString(dir.resolve(STAMP), appVersion, StandardCharsets.UTF_8);
    }

    private static String readStamp(Path dir) {
        try {
            return Files.readString(dir.resolve(STAMP), StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            return "";
        }
    }

    private static boolean validName(String n) {
        return n.matches("[a-z0-9]+(-[a-z0-9]+)*");
    }

    private static String version(Path moduleJson) throws IOException {
        JsonObject o = JsonParser.parseString(Files.readString(moduleJson, StandardCharsets.UTF_8)).getAsJsonObject();
        String v = o.get("version").getAsString();
        if (!SEMVER.matcher(v).matches()) {
            throw new IOException("version " + v + " is not x.y.z");
        }
        return v;
    }

    static int compare(String a, String b) {
        Matcher x = SEMVER.matcher(a), y = SEMVER.matcher(b);
        if (!x.matches() || !y.matches()) {
            throw new IllegalArgumentException("bad version");
        }
        for (int i = 1; i <= 3; i++) {
            int c = Integer.compare(Integer.parseInt(x.group(i)), Integer.parseInt(y.group(i)));
            if (c != 0) {
                return c;
            }
        }
        return 0;
    }
}
