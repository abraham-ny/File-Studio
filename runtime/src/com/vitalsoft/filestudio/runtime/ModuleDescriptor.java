package com.vitalsoft.filestudio.runtime;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** A validated module.json plus the directory it came from. */
public record ModuleDescriptor(String id, String family, String name, String version, String description,
                               String publisher, String edition, String executable, String launcher, String mode, String template,
                               String category, List<String> capabilities, List<String> platforms, String icon, UiSchema ui, Path directory) {

    public static final String SHELL_VERSION = "3.0.0";
    public static final Set<String> TEMPLATES =
            Set.of("file-processor", "organizer", "scanner", "archive-manager", "utility");

    private static final Pattern ID = Pattern.compile("[a-z0-9]+(-[a-z0-9]+)*");
    private static final Pattern SEMVER = Pattern.compile("(0|[1-9]\\d{0,5})\\.(0|[1-9]\\d{0,5})\\.(0|[1-9]\\d{0,5})");
    private static final Pattern FILE_NAME = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9._-]*");
    private static final long MAX_BYTES = 256 * 1024;

    /** @throws IllegalArgumentException with a readable reason when the descriptor is unusable */
    public static ModuleDescriptor load(Path directory) throws IOException {
        JsonObject o = readObject(directory.resolve("module.json"));
        require(integer(o, "schema_version") == 1, "unsupported schema_version");
        require(integer(o, "protocol") == Protocol.VERSION, "unsupported protocol version");
        String id = text(o, "id");
        require(ID.matcher(id).matches(), "invalid id");
        require(ID.matcher(text(o, "family")).matches(), "invalid family");
        require(SEMVER.matcher(text(o, "version")).matches(), "version must be x.y.z");
        String type = text(o, "type");
        require(type.equals("module") || type.equals("service"), "type must be module or service");
        String minimum = text(o, "minimum_shell_version");
        require(SEMVER.matcher(minimum).matches(), "minimum_shell_version must be x.y.z");
        require(compare(minimum, SHELL_VERSION) <= 0, "needs FileStudio " + minimum + " or newer");
        String executable = text(o, "executable");
        require(FILE_NAME.matcher(executable).matches(), "executable must be a plain file name");
        require(o.has("presentation") && o.get("presentation").isJsonObject(), "missing presentation");
        JsonObject presentation = o.getAsJsonObject("presentation");
        String mode = text(presentation, "mode");
        require(mode.equals("shell-tab") || mode.equals("standalone-window") || mode.equals("background"),
                "unknown presentation mode");
        require(!type.equals("service") || mode.equals("background"), "a service must have presentation mode background");
        String launcher = o.has("launcher") ? text(o, "launcher") : "native";
        require(launcher.equals("native") || launcher.equals("java-jar"), "unknown launcher");
        require(!launcher.equals("java-jar") || executable.endsWith(".jar"), "a java-jar module needs a .jar file");
        String template = text(presentation, "template");
        require(TEMPLATES.contains(template), "unknown template " + template);
        List<String> capabilities = new ArrayList<>();
        require(o.has("capabilities") && o.get("capabilities").isJsonArray(), "missing capabilities");
        o.getAsJsonArray("capabilities").forEach(c -> capabilities.add(c.getAsString()));

        List<String> platforms = new ArrayList<>();
        if (o.has("platforms")) {
            require(o.get("platforms").isJsonArray(), "platforms must be a list");
            for (JsonElement p : o.getAsJsonArray("platforms")) {
                String name = p.getAsString();
                require(Set.of("windows", "linux", "macos").contains(name), "unknown platform " + name);
                platforms.add(name);
            }
        }
        UiSchema ui = UiSchema.EMPTY;
        if (o.has("ui")) {
            String file = text(o, "ui");
            require(FILE_NAME.matcher(file).matches(), "ui must be a plain file name");
            ui = UiSchema.parse(readObject(directory.resolve(file)));
        }
        return new ModuleDescriptor(id, text(o, "family"), text(o, "name"), text(o, "version"),
                text(o, "description"), text(o, "publisher"), text(o, "edition"), executable, launcher, mode, template,
                text(presentation, "category"), List.copyOf(capabilities), List.copyOf(platforms), presentation.has("icon") ? text(presentation, "icon") : "modules", ui, directory.toAbsolutePath());
    }

    /** The system name used in module.json "platforms": windows, macos or linux. */
    public static String currentPlatform() {
        String os = System.getProperty("os.name", "").toLowerCase();
        return os.startsWith("windows") ? "windows" : os.contains("mac") || os.contains("darwin") ? "macos" : "linux";
    }

    /** An empty "platforms" list means every system. */
    public boolean supportsThisSystem() {
        return platforms.isEmpty() || platforms.contains(currentPlatform());
    }

    /** True for modules that have no tab of their own and run behind the shell. */
    public boolean isBackground() {
        return mode.equals("background");
    }

    /** The command that starts the worker. Java workers run on the same Java as the shell; no shell is involved. */
    public List<String> command() {
        if (launcher.equals("java-jar")) {
            boolean windows = System.getProperty("os.name").startsWith("Windows");
            Path java = Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java");
            return List.of(java.toString(), "-Xmx512m", "-Dfile.encoding=UTF-8", "-jar", executablePath().toString());
        }
        return List.of(executablePath().toString());
    }

    /** The worker binary (adds .exe on Windows) or, for Java workers, the jar. */
    public Path executablePath() {
        if (launcher.equals("java-jar")) {
            return directory.resolve(executable);
        }
        boolean windows = System.getProperty("os.name").startsWith("Windows");
        return directory.resolve(windows ? executable + ".exe" : executable);
    }

    public record Problem(Path directory, String reason) { }

    public record Scan(List<ModuleDescriptor> modules, List<Problem> problems) { }

    /** Reads every immediate sub-directory that has a module.json. */
    public static Scan scan(List<Path> roots) {
        List<ModuleDescriptor> modules = new ArrayList<>();
        List<Problem> problems = new ArrayList<>();
        for (Path root : roots) {
            if (!Files.isDirectory(root)) {
                continue;
            }
            List<Path> children;
            try (Stream<Path> stream = Files.list(root)) {
                children = stream.filter(p -> Files.isRegularFile(p.resolve("module.json")) || Files.isRegularFile(p.resolve("current.json")))
                        .sorted().toList();
            } catch (IOException e) {
                problems.add(new Problem(root, e.toString()));
                continue;
            }
            for (Path child : children) {
                try {
                    ModuleDescriptor d = load(effectiveDirectory(child));
                    if (!d.supportsThisSystem()) {
                        continue; // Made for another system: not an error, just not offered here.
                    }
                    require(modules.stream().noneMatch(m -> m.id().equals(d.id())), "duplicate module id " + d.id());
                    require(Files.isRegularFile(d.executablePath()), "executable is missing");
                    modules.add(d);
                } catch (IOException | RuntimeException e) {
                    problems.add(new Problem(child, e.getMessage()));
                }
            }
        }
        return new Scan(List.copyOf(modules), List.copyOf(problems));
    }

    /**
     * The folder a module is really loaded from. An update installs into versions/x.y.z and writes current.json
     * beside the files the application shipped with. The pointer is used only when it names a version that is
     * present and newer than the shipped files, so a full application update (which ships newer files) wins over
     * an older module update. A missing or damaged pointer means the shipped files are used.
     */
    static Path effectiveDirectory(Path child) {
        Path pointer = child.resolve("current.json");
        if (Files.isRegularFile(pointer)) {
            try {
                String version = readObject(pointer).get("version").getAsString();
                if (SEMVER.matcher(version).matches() && Files.isRegularFile(child.resolve("versions").resolve(version).resolve("module.json"))) {
                    String shipped = shippedVersion(child);
                    if (shipped == null || compare(version, shipped) > 0) {
                        return child.resolve("versions").resolve(version);
                    }
                }
            } catch (IOException | RuntimeException e) {
                // Fall back to the files that were installed with the application.
            }
        }
        return child;
    }

    private static String shippedVersion(Path child) {
        try {
            Path file = child.resolve("module.json");
            if (Files.isRegularFile(file)) {
                String v = readObject(file).get("version").getAsString();
                return SEMVER.matcher(v).matches() ? v : null;
            }
        } catch (IOException | RuntimeException e) {
            // Unreadable shipped files: the pointer decides.
        }
        return null;
    }

    static int compare(String a, String b) {
        String[] x = a.split("\\.");
        String[] y = b.split("\\.");
        for (int i = 0; i < 3; i++) {
            int c = Integer.compare(Integer.parseInt(x[i]), Integer.parseInt(y[i]));
            if (c != 0) {
                return c;
            }
        }
        return 0;
    }

    private static JsonObject readObject(Path file) throws IOException {
        require(Files.size(file) <= MAX_BYTES, file.getFileName() + " is too large");
        return JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
    }

    private static String text(JsonObject o, String name) {
        JsonElement v = o.get(name);
        require(v != null && v.isJsonPrimitive() && v.getAsJsonPrimitive().isString()
                && !v.getAsString().isBlank(), "missing " + name);
        return v.getAsString();
    }

    private static int integer(JsonObject o, String name) {
        JsonElement v = o.get(name);
        require(v != null && v.isJsonPrimitive() && v.getAsJsonPrimitive().isNumber(), "missing " + name);
        return v.getAsInt();
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalArgumentException(message);
        }
    }
}
