import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.stream.Stream;

/**
 * Build script. Needs a JDK 21+ that includes JavaFX (Liberica "Full") and Go 1.24+.
 *
 *   java Build.java deps      download libraries into lib/
 *   java Build.java build     compile and create out/dist/
 *   java Build.java test      run the tests (UI tests need a display)
 *   java Build.java run       build and start the app
 *   java Build.java run-dev   the same, with development modules (demo worker)
 *   java Build.java package   self-contained app image with a bundled runtime (jpackage)
 *   java Build.java installer package + the installer for this system (Windows: Inno Setup; macOS: .dmg; Linux: .deb, .rpm, .tar.gz)
 *   java Build.java components   module files and metadata fragments for the release (see workers/releasetool)
 *
 * -Dfilestudio.release=3.0.0 makes a release build (the number is written into the jar and must have an entry in
 * presets/changelog.json); without it the build reports the development version.
 *
 * -Djavafx.path=DIR uses JavaFX jars from DIR when the JDK has none.
 */
public class Build {
    static final String CENTRAL = "https://repo1.maven.org/maven2/";
    static final String[] RUNTIME = {
        "com/google/code/gson/gson/2.10.1/gson-2.10.1.jar",
        "org/xerial/sqlite-jdbc/3.44.1.0/sqlite-jdbc-3.44.1.0.jar",
        "org/slf4j/slf4j-api/1.7.36/slf4j-api-1.7.36.jar",
        "org/slf4j/slf4j-nop/1.7.36/slf4j-nop-1.7.36.jar"};
    /** Libraries of the Java workers. Newer than the ones the local setup used; see THIRD_PARTY_LICENSES.md. */
    static final String[] WORKER = {
        "com/google/code/gson/gson/2.10.1/gson-2.10.1.jar",
        "org/apache/commons/commons-compress/1.27.1/commons-compress-1.27.1.jar",
        "org/apache/commons/commons-lang3/3.14.0/commons-lang3-3.14.0.jar",
        "commons-io/commons-io/2.16.1/commons-io-2.16.1.jar",
        "commons-codec/commons-codec/1.17.1/commons-codec-1.17.1.jar",
        "org/tukaani/xz/1.10/xz-1.10.jar"};
    static final String[] TEST = {
        "org/junit/platform/junit-platform-console-standalone/1.9.1/junit-platform-console-standalone-1.9.1.jar"};
    static final String MAIN = "com.vitalsoft.filestudio.application.Launcher";
    static final String MODULES = "javafx.controls,javafx.fxml";

    static final Path OUT = Path.of("out"), LIB = Path.of("lib"), DIST = OUT.resolve("dist"), DEV_MODULES = OUT.resolve("dev-modules");

    public static void main(String[] args) throws Exception {
        if (!Files.isDirectory(Path.of("shell"))) fail("Run this from the project folder.");
        switch (args.length == 0 ? "build" : args[0]) {
            case "deps" -> {
                fetch(LIB.resolve("runtime"), RUNTIME);
                fetch(LIB.resolve("test"), TEST);
                // Older copies of the worker libraries are removed so that two versions never share a class path.
                for (Path old : jars(LIB.resolve("worker"))) {
                    if (Stream.of(WORKER).noneMatch(a -> a.endsWith("/" + old.getFileName()))) Files.delete(old);
                }
                fetch(LIB.resolve("worker"), WORKER);
            }
            case "build" -> build();
            case "test" -> test();
            case "run", "run-dev" -> {
                build();
                List<String> app = new ArrayList<>(List.of("--enable-native-access=ALL-UNNAMED"));
                if (args[0].equals("run-dev")) {
                    app.add("-Dfilestudio.modules=" + DIST.resolve("modules") + java.io.File.pathSeparator + DEV_MODULES);
                }
                app.addAll(List.of("-cp", DIST.resolve("*").toString(), MAIN));
                run(command("java", fxFlags(), app));
            }
            case "package" -> packageApp();
            case "installer" -> installer();
            case "components" -> components();
            case "pin-deb-dependencies" -> pinDebDependencies(Path.of(args[1]));
            case "list-jmod-bin" -> System.out.println(String.join("\n", jmodBinEntries(Path.of(args[1]), args[2])));
            default -> fail("Unknown task: " + args[0]);
        }
    }

    static void build() throws Exception {
        List<Path> libs = jars(LIB.resolve("runtime"));
        if (libs.isEmpty()) fail("No libraries. Run: java Build.java deps");
        // Only what this task produces is cleaned: out/package, out/installers and out/components must survive a later
        // task (the release workflow runs "installer" and then "components").
        Path classes = OUT.resolve("classes");
        delete(classes);
        delete(DIST);
        delete(DEV_MODULES);
        // The runtime is compiled alone so that it cannot come to depend on the shell.
        javac(classes, libs, Path.of("runtime", "src"));
        List<Path> withRuntime = new ArrayList<>(libs);
        withRuntime.add(classes);
        javac(classes, withRuntime, Path.of("shell", "src"));
        copy(Path.of("shell", "resources"), classes);
        copy(Path.of("presets"), classes.resolve("presets"));
        String release = System.getProperty("filestudio.release");
        if (release != null) {
            if (!release.matches("\\d+\\.\\d+\\.\\d+(-[0-9A-Za-z.]+)?")) fail("filestudio.release must look like 3.0.0");
            if (!Files.readString(Path.of("presets", "changelog.json")).contains("\"version\": \"" + release + "\""))
                fail("presets/changelog.json has no entry for " + release + ". Add one before releasing.");
            Files.writeString(classes.resolve("build-version.txt"), release + "\n");
        }
        Files.createDirectories(DIST);
        run(command("jar", List.of(), List.of("--create", "--file", DIST.resolve("filestudio-shell.jar").toString(),
                "--main-class", MAIN, "-C", classes.toString(), ".")));
        for (Path lib : libs) Files.copy(lib, DIST.resolve(lib.getFileName()));
        buildWorkers();
        buildUpdater();
        buildJavaWorkers();
        System.out.println("Built " + DIST);
    }

    /** The updater is a separate program beside the shell, not a module. */
    static void buildUpdater() throws Exception {
        boolean windows = System.getProperty("os.name").startsWith("Windows");
        Path target = DIST.resolve("updater");
        Files.createDirectories(target);
        ProcessBuilder go = new ProcessBuilder("go", "build", "-trimpath", "-ldflags=-s -w", "-o",
                target.resolve(windows ? "updater.exe" : "updater").toAbsolutePath().toString(), "./updater");
        int code;
        try {
            code = go.directory(Path.of("workers").toFile()).inheritIO().start().waitFor();
        } catch (IOException e) {
            fail("Go is needed to build the updater: " + e.getMessage());
            return;
        }
        if (code != 0) fail("go build failed for the updater");
    }

    /** One directory per worker; those marked as development tools stay out of the app. */
    static void buildWorkers() throws Exception {
        boolean windows = System.getProperty("os.name").startsWith("Windows");
        List<Path> workers;
        try (Stream<Path> s = Files.list(Path.of("workers"))) {
            workers = s.filter(p -> Files.exists(p.resolve("module.json"))).sorted().toList();
        }
        for (Path worker : workers) {
            String name = worker.getFileName().toString();
            Path target = (name.startsWith("demo-") ? DEV_MODULES : DIST.resolve("modules")).resolve(name);
            Files.createDirectories(target);
            for (String file : new String[] {"module.json", "ui.json"}) {
                if (Files.exists(worker.resolve(file))) Files.copy(worker.resolve(file), target.resolve(file));
            }
            ProcessBuilder go = new ProcessBuilder("go", "build", "-trimpath", "-ldflags=-s -w", "-o",
                    target.resolve(windows ? name + ".exe" : name).toAbsolutePath().toString(), "./" + name);
            int code;
            try {
                code = go.directory(Path.of("workers").toFile()).inheritIO().start().waitFor();
            } catch (IOException e) {
                fail("Go is needed to build the workers: " + e.getMessage());
                return;
            }
            if (code != 0) fail("go build failed for " + name);
        }
    }

    /** Java workers: one jar per worker, with the libraries beside it in lib/ and named in the jar's Class-Path. */
    static List<Path> javaWorkers() throws IOException {
        if (!Files.isDirectory(Path.of("workers-java"))) return List.of();
        try (Stream<Path> s = Files.list(Path.of("workers-java"))) {
            return s.filter(p -> Files.exists(p.resolve("module.json"))).sorted().toList();
        }
    }

    static void buildJavaWorkers() throws Exception {
        List<Path> libs = jars(LIB.resolve("worker"));
        for (Path worker : javaWorkers()) {
            if (libs.isEmpty()) fail("No worker libraries. Run: java Build.java deps");
            String name = worker.getFileName().toString();
            Path target = DIST.resolve("modules").resolve(name);
            Path classes = OUT.resolve("worker-classes").resolve(name);
            javac(classes, libs, worker.resolve("src"));
            Files.createDirectories(target.resolve("lib"));
            for (Path lib : libs) Files.copy(lib, target.resolve("lib").resolve(lib.getFileName()));
            Path manifest = OUT.resolve("worker-classes").resolve(name + ".mf");
            Files.writeString(manifest, "Class-Path: " + String.join(" ", libs.stream().map(l -> "lib/" + l.getFileName()).toList()) + "\n");
            for (String file : new String[] {"module.json", "ui.json"}) {
                if (Files.exists(worker.resolve(file))) Files.copy(worker.resolve(file), target.resolve(file));
            }
            run(command("jar", List.of(), List.of("--create", "--file", target.resolve(name + ".jar").toString(),
                    "--main-class", "com.vitalsoft.filestudio.archive.Worker", "--manifest", manifest.toString(),
                    "-C", classes.toString(), ".")));
        }
    }

    static void testJavaWorkers() throws Exception {
        List<Path> junit = jars(LIB.resolve("test"));
        for (Path worker : javaWorkers()) {
            String name = worker.getFileName().toString();
            List<Path> cp = new ArrayList<>(jars(LIB.resolve("worker")));
            cp.addAll(junit);
            cp.add(OUT.resolve("worker-classes").resolve(name));
            Path testClasses = OUT.resolve("worker-test-classes").resolve(name);
            javac(testClasses, cp, worker.resolve("test"));
            cp.add(testClasses);
            ProcessBuilder pb = new ProcessBuilder(command("java", List.of(), List.of("-cp", join(cp),
                    "org.junit.platform.console.ConsoleLauncher", "--disable-banner", "--fail-if-no-tests",
                    "--scan-classpath", testClasses.toString()))).inheritIO();
            // File names with accents need a UTF-8 file system encoding.
            pb.environment().putIfAbsent("LC_ALL", "C.UTF-8");
            if (pb.start().waitFor() != 0) fail("Tests failed for " + name);
        }
    }

    static void test() throws Exception {
        build();
        List<Path> junit = jars(LIB.resolve("test"));
        if (junit.isEmpty()) fail("No test library. Run: java Build.java deps");
        List<Path> cp = new ArrayList<>(jars(DIST));
        cp.addAll(junit);
        Path testClasses = OUT.resolve("test-classes");
        javac(testClasses, cp, Path.of("shell", "test"), Path.of("runtime", "test"));
        cp.add(testClasses);
        List<String> args = new ArrayList<>(List.of("--enable-native-access=ALL-UNNAMED",
                "-Dfilestudio.test.modules=" + DIST.resolve("modules").toAbsolutePath(),
                "-Dfilestudio.test.updater=" + DIST.resolve("updater").toAbsolutePath(),
                "-Dfilestudio.test.devModules=" + DEV_MODULES.toAbsolutePath()));
        System.getProperties().stringPropertyNames().stream().filter(n -> n.startsWith("filestudio."))
                .forEach(n -> args.add("-D" + n + "=" + System.getProperty(n)));
        args.addAll(List.of("-cp", join(cp), "org.junit.platform.console.ConsoleLauncher",
                "--disable-banner", "--fail-if-no-tests", "--scan-classpath", testClasses.toString()));
        run(command("java", fxFlags(), args));
        int vet = new ProcessBuilder("go", "test", "./...").directory(Path.of("workers").toFile())
                .inheritIO().start().waitFor();
        if (vet != 0) fail("Go tests failed");
        testJavaWorkers();
    }

    // ---- packaging ------------------------------------------------------------------------------------------

    static String platform() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        return os.startsWith("windows") ? "windows" : os.contains("mac") ? "macos" : "linux";
    }

    /** amd64 or arm64: the names used in release file names and in the update metadata. */
    static String arch() {
        String a = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        return a.equals("aarch64") || a.equals("arm64") ? "arm64" : "amd64";
    }

    /** The release number, or the development version of this source tree. */
    static String fullVersion() throws IOException {
        String release = System.getProperty("filestudio.release");
        if (release != null) return release;
        String src = Files.readString(Path.of("shell", "src", "com", "vitalsoft", "filestudio", "application", "BuildInfo.java"));
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("DEVELOPMENT = \"([^\"]+)\"").matcher(src);
        if (!m.find()) fail("cannot find the development version");
        return m.group(1);
    }

    /** jpackage accepts only digits and dots (and macOS needs a first number of at least 1). */
    static String numericVersion() throws IOException {
        return fullVersion().replaceFirst("-.*$", "");
    }

    /**
     * Modules for the bundled runtime. JavaFX, then what the shell, the Java workers and HTTPS need. The list is
     * filtered by what the JDK has, because some are merged into other modules in newer JDKs (jdk.crypto.ec in JDK 22+).
     * Without jdk.crypto.ec on JDK 21 a bundled runtime cannot talk to GitHub over TLS, so do not drop it.
     */
    static String runtimeModules() throws Exception {
        Process p = new ProcessBuilder(command("java", List.of(), List.of("--list-modules"))).redirectErrorStream(true).start();
        String listed = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        p.waitFor();
        List<String> wanted = List.of("java.sql", "java.desktop", "java.logging", "java.naming", "java.net.http", "java.xml",
                "java.prefs", "java.management", "jdk.unsupported", "jdk.zipfs", "jdk.crypto.ec", "jdk.crypto.cryptoki");
        List<String> modules = new ArrayList<>(List.of("javafx.controls", "javafx.fxml"));
        for (String m : wanted) {
            if (listed.lines().anyMatch(l -> l.equals(m) || l.startsWith(m + "@"))) modules.add(m);
        }
        return String.join(",", modules);
    }

    static Path packageDir() { return OUT.resolve("package"); }

    /** The folder or bundle jpackage produced: out/package/FileStudio or out/package/FileStudio.app. */
    static Path appImage() {
        return packageDir().resolve(platform().equals("macos") ? "FileStudio.app" : "FileStudio");
    }

    /** Where jpackage puts the jars (and where $APPDIR points). */
    static Path appDir() {
        return switch (platform()) {
            case "windows" -> appImage().resolve("app");
            case "macos" -> appImage().resolve("Contents").resolve("app");
            default -> appImage().resolve("lib").resolve("app");
        };
    }

    static void packageApp() throws Exception {
        build();
        boolean jmods = Files.exists(Path.of(System.getProperty("java.home"), "jmods", "javafx.controls.jmod"));
        String fxPath = System.getProperty("javafx.path");
        if (!jmods && fxPath == null) {
            fail("Packaging needs a JDK that contains the JavaFX jmods, such as Liberica Full (or -Djavafx.path=DIR for a development check).");
        }
        delete(packageDir());
        Files.createDirectories(packageDir());
        String platform = platform();
        // Only the shell's own jars go on the application class path. The modules (some are Java programs with their own
        // libraries) and the updater are copied beside them afterwards; jpackage would otherwise add every jar it finds.
        Path input = OUT.resolve("app-input");
        delete(input);
        Files.createDirectories(input);
        try (Stream<Path> jars = Files.list(DIST)) {
            for (Path jar : jars.filter(p -> p.toString().endsWith(".jar")).toList()) Files.copy(jar, input.resolve(jar.getFileName()));
        }
        String icon = platform.equals("windows") ? "launcher/windows/filestudio.ico"
                : platform.equals("macos") ? makeMacIcon() : "launcher/linux/filestudio.png";
        List<String> args = new ArrayList<>(List.of("--type", "app-image", "--name", "FileStudio",
                "--app-version", numericVersion(), "--vendor", "Vitalsoft",
                "--description", "FileStudio, a modular file toolbox", "--copyright", "Copyright (C) Vitalsoft",
                "--icon", icon, "--input", input.toString(), "--main-jar", "filestudio-shell.jar", "--main-class", MAIN,
                "--add-modules", runtimeModules(),
                // $APPDIR is expanded by the native launcher; the shell keeps a writable copy of these modules in its data folder.
                "--java-options", "-Dfilestudio.bundledModules=$APPDIR/modules",
                "--java-options", "--enable-native-access=ALL-UNNAMED",
                // jpackage strips bin/java by default; the Java workers are started with the runtime's own java.
                "--jlink-options", "--strip-debug --no-man-pages --no-header-files",
                "--dest", packageDir().toString()));
        if (!jmods) {
            System.out.println("WARNING: no JavaFX jmods in this JDK; using " + fxPath + ". This image is for a development check only.");
            // Only the four JavaFX jars: a folder such as /usr/share/java holds unrelated modules that make jlink fail.
            Path only = OUT.resolve("fx-modules");
            delete(only);
            Files.createDirectories(only);
            for (String n : new String[] {"base", "graphics", "controls", "fxml"}) {
                Files.copy(Path.of(fxPath, "javafx-" + n + ".jar"), only.resolve("javafx-" + n + ".jar"));
            }
            args.addAll(List.of("--module-path", only.toString()));
        }
        if (platform.equals("macos")) {
            args.addAll(List.of("--mac-package-identifier", "com.vitalsoft.filestudio", "--mac-package-name", "FileStudio"));
        }
        if (platform.equals("windows")) {
            // JavaFX loads glass.dll and prism_*.dll through java.library.path, which on Windows ends with the user's PATH. A
            // developer machine with another JavaFX first on PATH (Liberica 11 Full, say) made the JVM load that glass.dll and
            // crash inside jvm.dll. Looking only in the app's own runtime makes the result independent of PATH.
            args.addAll(List.of("--java-options", "-Djava.library.path=$ROOTDIR/runtime/bin"));
        }
        run(command("jpackage", List.of(), args));
        if (platform.equals("windows") && jmods) ensureWindowsJavaFxNatives();
        Path app = appDir();
        copy(DIST.resolve("modules"), app.resolve("modules"));
        copy(DIST.resolve("updater"), app.resolve("updater"));
        for (String notice : new String[] {"LICENSE", "THIRD_PARTY_LICENSES.md"}) Files.copy(Path.of(notice), app.resolve(notice));
        // copy() does not keep the executable bit.
        try (Stream<Path> walk = Files.walk(DIST)) {
            for (Path p : walk.filter(Files::isRegularFile).filter(Files::isExecutable).toList()) {
                Path rel = DIST.relativize(p);
                if (rel.startsWith("modules") || rel.startsWith("updater")) app.resolve(rel).toFile().setExecutable(true, false);
            }
        }
        System.out.println("App image: " + appImage());
    }

    /** Names of the files that a JMOD keeps under bin/ and that end with the suffix ("jmod list" prints one entry per line). */
    static List<String> jmodBinEntries(Path jmod, String suffix) throws Exception {
        Path tool = Path.of(System.getProperty("java.home"), "bin", System.getProperty("os.name").startsWith("Windows") ? "jmod.exe" : "jmod");
        Process process = new ProcessBuilder(tool.toString(), "list", jmod.toString()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        if (process.waitFor() != 0) throw new IOException("jmod list failed for " + jmod + ":\n" + output);
        List<String> names = new ArrayList<>();
        for (String line : output.split("\\R")) {
            String entry = line.trim().replace('\\', '/');
            if (entry.startsWith("bin/") && entry.endsWith(suffix)) names.add(entry.substring("bin/".length()));
        }
        return names;
    }

    /**
     * The JavaFX libraries (glass.dll, prism_*.dll, ...) must sit in the image's runtime\bin: that is where the launcher now
     * looks for them. They normally come from the JavaFX jmods; if jlink left any out, they are copied from the JDK that is
     * building (same version) and the build stops if one still cannot be found.
     */
    static void ensureWindowsJavaFxNatives() throws Exception {
        Path home = Path.of(System.getProperty("java.home"));
        Path runtimeBin = appImage().resolve("runtime").resolve("bin");
        java.util.TreeSet<String> wanted = new java.util.TreeSet<>();
        for (String module : new String[] {"javafx.base", "javafx.graphics", "javafx.controls", "javafx.fxml"}) {
            Path jmod = home.resolve("jmods").resolve(module + ".jmod");
            if (Files.exists(jmod)) wanted.addAll(jmodBinEntries(jmod, ".dll"));
        }
        if (wanted.isEmpty()) {
            for (String n : new String[] {"glass.dll", "prism_common.dll", "prism_d3d.dll", "prism_sw.dll", "javafx_font.dll", "javafx_iio.dll", "decora_sse.dll"}) {
                if (Files.exists(home.resolve("bin").resolve(n))) wanted.add(n);
            }
        }
        System.out.println("JavaFX libraries the build expects in runtime/bin: " + wanted);
        List<String> missing = new ArrayList<>();
        for (String name : wanted) {
            Path target = runtimeBin.resolve(name);
            if (Files.exists(target)) continue;
            Path source = home.resolve("bin").resolve(name);
            if (Files.exists(source)) {
                Files.copy(source, target);
                System.out.println("Copied " + name + " from the JDK into the runtime (jlink had not).");
            } else {
                missing.add(name);
            }
        }
        if (!Files.exists(runtimeBin.resolve("glass.dll"))) missing.add("glass.dll");
        if (!missing.isEmpty()) fail("The Windows runtime lacks JavaFX libraries: " + missing);
        try (Stream<Path> s = Files.list(runtimeBin)) {
            System.out.println("DLLs in runtime/bin: " + s.map(p -> p.getFileName().toString()).filter(n -> n.endsWith(".dll")).sorted().toList());
        }
    }

    /** macOS only: builds the .icns from the master PNG with iconutil. */
    static String makeMacIcon() throws Exception {
        Path icns = OUT.resolve("filestudio.icns");
        run(List.of("sh", "launcher/macos/make-icns.sh", icns.toString()));
        return icns.toString();
    }

    static Path installers() { return OUT.resolve("installers"); }

    static void installer() throws Exception {
        packageApp();
        String version = fullVersion();
        String arch = arch();
        delete(installers());
        Files.createDirectories(installers());
        switch (platform()) {
            case "windows" -> windowsInstaller(version, arch);
            case "macos" -> macInstaller(version, arch);
            default -> linuxPackages(version, arch);
        }
        try (Stream<Path> s = Files.list(installers())) {
            s.sorted().forEach(p -> System.out.println("Installer: " + p));
        }
    }

    /** Inno Setup compiles launcher/windows/filestudio.iss. Per-user install, so module updates can be written. */
    static void windowsInstaller(String version, String arch) throws Exception {
        String iscc = System.getenv("ISCC");
        if (iscc == null) {
            for (String candidate : new String[] {"C:\\Program Files (x86)\\Inno Setup 6\\ISCC.exe", "C:\\Program Files\\Inno Setup 6\\ISCC.exe"}) {
                if (Files.exists(Path.of(candidate))) iscc = candidate;
            }
        }
        if (iscc == null) iscc = "iscc";
        String name = "FileStudio-" + version + "-windows-" + (arch.equals("amd64") ? "x64" : arch) + "-setup";
        run(List.of(iscc, "/Q", "/DAppVersion=" + numericVersion(), "/DDisplayVersion=" + version,
                "/DSourceDir=" + appImage().toAbsolutePath(), "/DOutputDir=" + installers().toAbsolutePath(),
                "/DOutputName=" + name, "/DArch=" + (arch.equals("arm64") ? "arm64" : "x64compatible"),
                Path.of("launcher", "windows", "filestudio.iss").toAbsolutePath().toString()));
    }

    /**
     * An ad-hoc signature (no certificate, so it proves nothing about the publisher) is needed for the native code in
     * the bundle to run on Apple Silicon; then a disk image with a link to Applications.
     */
    static void macInstaller(String version, String arch) throws Exception {
        run(List.of("codesign", "--force", "--deep", "--sign", "-", appImage().toString()));
        Path stage = OUT.resolve("dmg-stage");
        delete(stage);
        Files.createDirectories(stage);
        run(List.of("ditto", appImage().toString(), stage.resolve("FileStudio.app").toString()));
        run(List.of("ln", "-s", "/Applications", stage.resolve("Applications").toString()));
        run(List.of("hdiutil", "create", "-volname", "FileStudio", "-srcfolder", stage.toString(), "-ov", "-format", "UDZO",
                installers().resolve("FileStudio-" + version + "-macos-" + arch + ".dmg").toString()));
    }

    static void linuxPackages(String version, String arch) throws Exception {
        String base = "FileStudio-" + version + "-linux-" + arch;
        // A portable archive that needs no root: unpack anywhere and run bin/FileStudio.
        run(List.of("tar", "-czf", installers().resolve(base + ".tar.gz").toString(), "-C", packageDir().toString(), "FileStudio"));
        List<String> common = List.of("--app-image", appImage().toString(), "--name", "filestudio", "--app-version", numericVersion(),
                "--vendor", "Vitalsoft", "--description", "FileStudio, a modular file toolbox", "--license-file", "LICENSE",
                "--linux-shortcut", "--linux-menu-group", "Utility;", "--linux-app-category", "utils");
        Path tmp = OUT.resolve("linux-pkg");
        delete(tmp);
        Files.createDirectories(tmp);
        List<String> deb = new ArrayList<>(List.of("--type", "deb", "--linux-deb-maintainer", "abraham@users.noreply.github.com", "--dest", tmp.toString()));
        deb.addAll(common);
        run(command("jpackage", List.of(), deb));
        try (Stream<Path> s = Files.list(tmp)) {
            for (Path p : s.filter(f -> f.getFileName().toString().endsWith(".deb")).toList()) pinDebDependencies(p);
        }
        if (onPath("rpmbuild")) {
            List<String> rpm = new ArrayList<>(List.of("--type", "rpm", "--dest", tmp.toString()));
            rpm.addAll(common);
            run(command("jpackage", List.of(), rpm));
        } else {
            System.out.println("rpmbuild is not installed: skipping the .rpm");
        }
        try (Stream<Path> s = Files.list(tmp)) {
            for (Path p : s.toList()) {
                String n = p.getFileName().toString();
                String ext = n.endsWith(".deb") ? ".deb" : n.endsWith(".rpm") ? ".rpm" : null;
                if (ext != null) Files.move(p, installers().resolve(base + ext));
            }
        }
    }

    /**
     * jpackage fills "Depends:" from the libraries of the machine that builds the package, so a package built on a newer
     * Ubuntu asked for packages that Debian 13 does not have (libglycin-2-0) and could not be installed there. The list
     * below names only the libraries that JavaFX and the Java runtime really load, with the older and the "t64" names as
     * alternatives; everything else they need comes in through these.
     */
    static final String DEB_DEPENDS = String.join(", ", "libc6", "zlib1g", "libatomic1", "libx11-6", "libxext6", "libxi6",
            "libxrender1", "libxtst6", "libxxf86vm1", "libgl1", "libfreetype6", "libfontconfig1",
            "libasound2t64 | libasound2", "libgtk-3-0t64 | libgtk-3-0", "libglib2.0-0t64 | libglib2.0-0",
            "libgdk-pixbuf-2.0-0 | libgdk-pixbuf2.0-0", "libcairo2", "libpango-1.0-0", "libpangocairo-1.0-0", "xdg-utils");

    static void pinDebDependencies(Path deb) throws Exception {
        Path dir = OUT.resolve("deb-edit");
        delete(dir);
        run(List.of("dpkg-deb", "-R", deb.toString(), dir.toString()));
        Path control = dir.resolve("DEBIAN").resolve("control");
        List<String> lines = new ArrayList<>(Files.readAllLines(control));
        boolean replaced = false;
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).startsWith("Depends:")) {
                lines.set(i, "Depends: " + DEB_DEPENDS);
                replaced = true;
            }
        }
        if (!replaced) lines.add("Depends: " + DEB_DEPENDS);
        Files.write(control, lines);
        Path fixed = deb.resolveSibling(deb.getFileName() + ".fixed");
        run(List.of("dpkg-deb", "--root-owner-group", "-Zxz", "-b", dir.toString(), fixed.toString()));
        Files.move(fixed, deb, StandardCopyOption.REPLACE_EXISTING);
        delete(dir);
        System.out.println("Pinned the dependencies of " + deb.getFileName());
    }

    static boolean onPath(String tool) {
        String path = System.getenv("PATH");
        if (path == null) return false;
        for (String dir : path.split(File.pathSeparator)) {
            if (Files.isExecutable(Path.of(dir, tool))) return true;
        }
        return false;
    }

    /** Release assets for every module of this system plus a metadata fragment; Java modules only on Linux x64. */
    static void components() throws Exception {
        build();
        Path out = OUT.resolve("components");
        delete(out);
        String go = "go";
        List<String> base = List.of(go, "run", "./releasetool", "components", "--dir", DIST.resolve("modules").toAbsolutePath().toString(),
                "--os", platform(), "--arch", arch(), "--out", out.toAbsolutePath().toString());
        runIn(Path.of("workers"), base);
        if (platform().equals("linux") && arch().equals("amd64")) {
            List<String> java = new ArrayList<>(base);
            java.addAll(List.of("--java", "true"));
            runIn(Path.of("workers"), java);
        }
        System.out.println("Components: " + out);
    }

    static void runIn(Path dir, List<String> command) throws Exception {
        int code = new ProcessBuilder(command).directory(dir.toFile()).inheritIO().start().waitFor();
        if (code != 0) fail(command.get(0) + " exited with " + code);
    }

    static List<String> fxFlags() {
        List<String> flags = new ArrayList<>();
        String path = System.getProperty("javafx.path");
        if (path != null) {
            flags.add("--module-path");
            flags.add(join(Stream.of("base", "graphics", "controls", "fxml")
                    .map(n -> Path.of(path, "javafx-" + n + ".jar")).toList()));
        }
        // Without javafx.path the JDK itself must contain JavaFX (Liberica Full): its modules are then system modules and need
        // no module path. (A jmods folder cannot be used here: the java launcher refuses JMOD files at run time.)
        flags.add("--add-modules");
        flags.add(MODULES);
        return flags;
    }

    static void javac(Path target, List<Path> classpath, Path... sources) throws Exception {
        // "--release" hides modules that are not part of the standard JDK, and a JDK that bundles JavaFX (Liberica Full) has it
        // as a system module, so there javac would report "module not found: javafx.controls". Without a javafx.path folder
        // the same language and class-file level is requested with --source/--target instead.
        List<String> level = System.getProperty("javafx.path") != null
                ? List.of("--release", "21") : List.of("--source", "21", "--target", "21");
        List<String> args = new ArrayList<>(level);
        args.addAll(List.of("-encoding", "UTF-8", "-Xlint:all,-module,-path,-processing,-options",
                "-d", target.toString(), "-cp", join(classpath)));
        for (Path source : sources) {
            try (Stream<Path> walk = Files.walk(source)) {
                walk.filter(p -> p.toString().endsWith(".java")).map(Path::toString).sorted().forEach(args::add);
            }
        }
        run(command("javac", fxFlags(), args));
    }

    static List<String> command(String tool, List<String> first, List<String> rest) {
        Path bin = Path.of(System.getProperty("java.home"), "bin");
        Path exe = bin.resolve(System.getProperty("os.name").startsWith("Windows") ? tool + ".exe" : tool);
        List<String> command = new ArrayList<>();
        command.add(exe.toString());
        command.addAll(first);
        command.addAll(rest);
        return command;
    }

    static void run(List<String> command) throws Exception {
        int code = new ProcessBuilder(command).inheritIO().start().waitFor();
        if (code != 0) fail(Path.of(command.get(0)).getFileName() + " exited with " + code);
    }

    /** Downloads over HTTPS and checks each file against the repository's SHA-1 sidecar. */
    static void fetch(Path dir, String[] artifacts) throws Exception {
        Files.createDirectories(dir);
        for (String artifact : artifacts) {
            Path target = dir.resolve(artifact.substring(artifact.lastIndexOf('/') + 1));
            if (Files.exists(target)) continue;
            System.out.println("Downloading " + target.getFileName());
            byte[] data = download(CENTRAL + artifact);
            String expected = new String(download(CENTRAL + artifact + ".sha1"), StandardCharsets.US_ASCII).trim().split("\\s+")[0];
            String actual = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(data));
            if (!actual.equalsIgnoreCase(expected)) fail("Checksum mismatch for " + target.getFileName());
            Files.write(target, data);
        }
    }

    /** Maven Central answers shared CI runners with HTTP 429 now and then, so a failed download is retried a few times. */
    static byte[] download(String url) throws IOException {
        IOException last = null;
        for (int attempt = 1; attempt <= 5; attempt++) {
            try (InputStream in = URI.create(url).toURL().openStream()) {
                return in.readAllBytes();
            } catch (IOException e) {
                last = e;
                System.out.println("Download failed (attempt " + attempt + " of 5): " + e.getMessage());
                try {
                    Thread.sleep(attempt * 5000L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
        throw last;
    }

    static List<Path> jars(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) return List.of();
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> p.toString().endsWith(".jar")).sorted().toList();
        }
    }

    static String join(List<Path> paths) {
        return String.join(java.io.File.pathSeparator, paths.stream().map(Path::toString).toList());
    }

    static void copy(Path from, Path to) throws IOException {
        try (Stream<Path> walk = Files.walk(from)) {
            for (Path p : walk.toList()) {
                Path target = to.resolve(from.relativize(p).toString());
                if (Files.isDirectory(p)) Files.createDirectories(target);
                else Files.copy(p, target, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    static void delete(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
        }
    }

    static void fail(String message) {
        System.err.println(message);
        System.exit(1);
    }
}
