package com.vitalsoft.filestudio.services;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.vitalsoft.filestudio.notifications.Notice;
import com.vitalsoft.filestudio.notifications.NotificationCenter;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Talks to the updater, a separate program that does the downloading, verifying and installing (see
 * specifications/UPDATE_SPECIFICATION.md). The shell never installs anything itself, so updating a module
 * works the same with the window closed or open. Commands are started with an argument list, never a shell.
 */
public final class UpdateService implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(UpdateService.class.getName());
    public static final String MODULES_KEY = "updates.modulesRepo";
    public static final String APP_KEY = "updates.appRepo";

    public record Item(String id, String installed, String available, String action, long size, String changelog) { }

    public record Check(List<Item> items, int upToDate) { }

    /** The full application as published in the app repository's latest release. */
    public record AppCheck(String installed, String available, boolean update, String changelog, long size) { }

    public record Result(String id, String from, String to, String status, String detail, String path) { }

    public record History(String time, String action, String id, String from, String to, String detail) { }

    private final Path updater;
    private final Path root;
    private final Path modulesDir;
    private final SettingsService settings;
    private final String shellVersion;
    private final NotificationCenter notices;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "update-check");
        t.setDaemon(true);
        return t;
    });

    /** @param updater the updater program, or null when this install has none */
    public UpdateService(Path updater, Path root, Path modulesDir, SettingsService settings, String shellVersion,
                         NotificationCenter notices) {
        this.updater = updater;
        this.root = root;
        this.modulesDir = modulesDir;
        this.settings = settings;
        this.shellVersion = shellVersion;
        this.notices = notices;
    }

    private volatile java.util.function.Consumer<Result> observer = r -> { };

    /** Told about each module or app update result (used for optional statistics; must not block). */
    public void setObserver(java.util.function.Consumer<Result> observer) {
        this.observer = observer == null ? r -> { } : observer;
    }

    private List<Result> seen(List<Result> r) {
        r.forEach(x -> {
            if (!x.status().equals("unchanged") && !x.status().equals("skipped")) {
                observer.accept(x);
            }
        });
        return r;
    }

    public boolean available() {
        return updater != null && Files.isExecutable(updater);
    }

    public String modulesSource() {
        return settings.get(MODULES_KEY).trim();
    }

    public String appSource() {
        return settings.get(APP_KEY).trim();
    }

    public Path root() {
        return root;
    }

    /** Checks once, a few minutes after start and then twice a day, and says so if something is available. */
    public void startAutoCheck() {
        timer.scheduleWithFixedDelay(this::autoCheck, 5, 12 * 60, TimeUnit.MINUTES);
    }

    private void autoCheck() {
        if (!available() || modulesSource().isEmpty() || !settings.getBoolean("updates.autoCheck")) {
            return;
        }
        try {
            Check c = check();
            if (!c.items().isEmpty() && settings.getBoolean("updates.notify")) {
                long updates = c.items().stream().filter(i -> i.action().equals("update")).count();
                if (updates > 0) {
                    notices.post(Notice.of(Notice.SYSTEM, Notice.Severity.INFO, "Updates are available",
                            updates + (updates == 1 ? " update is" : " updates are") + " ready. Open Settings, Updates to install."));
                }
            }
        } catch (IOException | RuntimeException e) {
            LOG.log(Level.FINE, "Automatic update check failed: {0}", e.getMessage());
        }
    }

    private List<String> base(String command) {
        List<String> a = new ArrayList<>(List.of(updater.toString(), command, "--root", root.toString(), "--modules-dir",
                modulesDir.toString(), "--shell-version", shellVersion));
        if (!modulesSource().isEmpty()) {
            a.add("--modules");
            a.add(modulesSource());
        }
        if (!appSource().isEmpty()) {
            a.add("--app");
            a.add(appSource());
        }
        return a;
    }

    public Check check() throws IOException {
        JsonObject o = run(base("check"), 3);
        List<Item> items = new ArrayList<>();
        if (o.has("items") && o.get("items").isJsonArray()) {
            for (JsonElement e : o.getAsJsonArray("items")) {
                JsonObject i = e.getAsJsonObject();
                items.add(new Item(text(i, "id"), text(i, "installed"), text(i, "available"), text(i, "action"),
                        i.has("size") ? i.get("size").getAsLong() : 0, text(i, "changelog")));
            }
        }
        return new Check(List.copyOf(items), o.has("up_to_date") ? o.get("up_to_date").getAsInt() : 0);
    }

    /** Installs the updates for installed modules, plus exactly the named modules if any are given. */
    public List<Result> apply(List<String> only) throws IOException {
        List<String> a = base("apply");
        if (!only.isEmpty()) {
            a.add("--only");
            a.add(String.join(",", only));
        }
        return seen(results(run(a, 60)));
    }

    /** Asks the app repository whether a newer full application exists for this system. */
    public AppCheck appCheck() throws IOException {
        JsonObject o = run(base("app-check"), 2);
        return new AppCheck(text(o, "installed"), text(o, "available"), o.has("update") && o.get("update").getAsBoolean(),
                text(o, "changelog"), o.has("size") ? o.get("size").getAsLong() : 0);
    }

    /** Downloads the full application package and verifies it; returns where it was saved. Installing it is a separate step. */
    public Result appDownload() throws IOException {
        List<Result> r = seen(results(run(base("app-download"), 60)));
        if (r.isEmpty()) {
            throw new IOException("Nothing was downloaded.");
        }
        Result first = r.get(0);
        if (first.status().equals("failed")) {
            throw new IOException(first.detail());
        }
        return first;
    }

    /** Installs a marketplace package (a zip) after the updater has verified its hash, contents, id and version. */
    public Result installPackage(String id, String version, String url, String sha256, long size) throws IOException {
        List<String> a = new ArrayList<>(List.of(updater.toString(), "package-install", "--root", root.toString(), "--modules-dir",
                modulesDir.toString(), "--id", id, "--version", version, "--url", url, "--sha256", sha256));
        if (size > 0) {
            a.add("--size");
            a.add(Long.toString(size));
        }
        return single(results(run(a, 30)));
    }

    /** Removes a module that was installed from the marketplace. Modules shipped with FileStudio are refused. */
    public Result removeModule(String id) throws IOException {
        return single(results(run(List.of(updater.toString(), "remove", "--root", root.toString(), "--modules-dir",
                modulesDir.toString(), "--id", id), 2)));
    }

    private static Result single(List<Result> r) throws IOException {
        if (r.isEmpty()) {
            throw new IOException("The updater gave no answer.");
        }
        if (r.get(0).status().equals("failed")) {
            throw new IOException(r.get(0).detail());
        }
        return r.get(0);
    }

    public List<History> history() {
        if (!available()) {
            return List.of();
        }
        try {
            JsonObject o = run(List.of(updater.toString(), "history", "--root", root.toString()), 1);
            List<History> out = new ArrayList<>();
            if (o.has("history") && o.get("history").isJsonArray()) {
                for (JsonElement e : o.getAsJsonArray("history")) {
                    JsonObject h = e.getAsJsonObject();
                    out.add(new History(text(h, "time"), text(h, "action"), text(h, "id"), text(h, "from"), text(h, "to"), text(h, "detail")));
                }
            }
            return out;
        } catch (IOException e) {
            return List.of();
        }
    }

    private static List<Result> results(JsonObject o) {
        List<Result> out = new ArrayList<>();
        JsonArray list = o.has("results") && o.get("results").isJsonArray() ? o.getAsJsonArray("results") : new JsonArray();
        for (JsonElement e : list) {
            JsonObject r = e.getAsJsonObject();
            out.add(new Result(text(r, "id"), text(r, "from"), text(r, "to"), text(r, "status"), text(r, "detail"), text(r, "path")));
        }
        return out;
    }

    private static String text(JsonObject o, String key) {
        return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : "";
    }

    /** Runs the updater and returns its JSON answer. A failure with an "error" answer becomes an IOException with that text. */
    JsonObject run(List<String> command, int timeoutMinutes) throws IOException {
        if (!available()) {
            throw new IOException("This installation has no updater.");
        }
        Files.createDirectories(root);
        Process p = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        p.getOutputStream().close();
        byte[] out;
        try (InputStream in = p.getInputStream()) {
            out = in.readNBytes(8 << 20);
        }
        try {
            if (!p.waitFor(timeoutMinutes, TimeUnit.MINUTES)) {
                p.destroyForcibly();
                throw new IOException("The updater took too long and was stopped.");
            }
        } catch (InterruptedException e) {
            p.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted.");
        }
        String text = new String(out, StandardCharsets.UTF_8).trim();
        JsonObject o;
        try {
            o = JsonParser.parseString(text.isEmpty() ? "{}" : text.lines().reduce((a, b) -> b).orElse("{}")).getAsJsonObject();
        } catch (RuntimeException e) {
            throw new IOException("The updater gave an answer that could not be read.");
        }
        if (o.has("error")) {
            throw new IOException(o.get("error").getAsString());
        }
        if (p.exitValue() > 1) {
            throw new IOException("The updater stopped unexpectedly.");
        }
        return o;
    }

    @Override
    public void close() {
        timer.shutdownNow();
    }
}
