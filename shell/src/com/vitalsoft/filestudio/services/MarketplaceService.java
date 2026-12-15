package com.vitalsoft.filestudio.services;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.vitalsoft.filestudio.application.FileStudioApp;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The marketplace listing. It reads the catalog from the marketplace web app (the address is a setting, nothing is
 * shipped), keeps the last good copy for offline use, and installs by handing a package to the updater.
 * Downloads and ratings are reported with a random per-installation id, never an account or a file name.
 */
public final class MarketplaceService {
    public static final String URL_KEY = "marketplace.url";
    public static final String CLIENT_KEY = "marketplace.clientId";
    private static final Pattern ID = Pattern.compile("[a-z0-9]+(-[a-z0-9]+)*");
    private static final Pattern SEMVER = Pattern.compile("\\d{1,6}\\.\\d{1,6}\\.\\d{1,6}");
    private static final Pattern SHA = Pattern.compile("[0-9a-f]{64}");
    private static final int MAX_BYTES = 8 << 20;

    public record Package(String os, String arch, String url, String sha256, long size) { }

    public record Entry(String id, String name, String version, String description, String category, String publisher,
                        String iconUrl, String homepageUrl, String license, String changelog, String minimumShellVersion,
                        List<String> tags, List<Package> packages, long downloads, double rating, int ratingCount,
                        String status, String statusReason) {
        /** Banned or risky modules are shown but cannot be installed or run. */
        public boolean blocked() {
            return status.equals("banned") || status.equals("risky");
        }
    }

    public record Catalog(List<Entry> entries, boolean fromCache) { }

    private final SettingsService settings;
    private final UpdateService updates;
    private final Path cacheFile;
    private final String shellVersion;
    private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(10)).build();
    private volatile List<Entry> last = List.of();

    public MarketplaceService(SettingsService settings, UpdateService updates, Path cacheFile, String shellVersion) {
        this.settings = settings;
        this.updates = updates;
        this.cacheFile = cacheFile;
        this.shellVersion = shellVersion;
        try {
            if (Files.isRegularFile(cacheFile)) {
                last = parse(Files.readString(cacheFile, StandardCharsets.UTF_8));
            }
        } catch (IOException | RuntimeException e) {
            last = List.of();
        }
    }

    public String url() {
        return settings.get(URL_KEY).trim();
    }

    public boolean configured() {
        return !url().isEmpty();
    }

    /** What was last loaded (from the network or the saved copy). */
    public List<Entry> known() {
        return last;
    }

    /** If the last known listing says this module is banned or risky, why; used to stop running it. */
    public Optional<String> blockedReason(String id) {
        return last.stream().filter(e -> e.id().equals(id) && e.blocked()).findFirst()
                .map(e -> e.statusReason().isBlank() ? "It was removed from the marketplace for violating its rules." : e.statusReason());
    }

    private URI endpoint(String query) throws IOException {
        String base = url();
        URI u;
        try {
            u = URI.create(base);
        } catch (IllegalArgumentException e) {
            throw new IOException("The marketplace address is not valid.");
        }
        boolean local = "localhost".equals(u.getHost()) || "127.0.0.1".equals(u.getHost());
        if (!("https".equals(u.getScheme()) || ("http".equals(u.getScheme()) && local))) {
            throw new IOException("The marketplace address must start with https://.");
        }
        return URI.create(base + (base.contains("?") ? "&" : "?") + query);
    }

    private String get(String query) throws IOException {
        try {
            HttpResponse<java.io.InputStream> r = http.send(HttpRequest.newBuilder(endpoint(query)).timeout(Duration.ofSeconds(25))
                    .header("Accept", "application/json").GET().build(), HttpResponse.BodyHandlers.ofInputStream());
            try (java.io.InputStream in = r.body()) {
                if (r.statusCode() != 200) {
                    throw new IOException("The marketplace answered with status " + r.statusCode() + ".");
                }
                byte[] data = in.readNBytes(MAX_BYTES + 1);
                if (data.length > MAX_BYTES) {
                    throw new IOException("The marketplace answer is too large.");
                }
                return new String(data, StandardCharsets.UTF_8);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted.");
        }
    }

    /** Loads the listing from the web app; on success the copy kept for offline use is replaced. */
    public Catalog refresh() throws IOException {
        if (!configured()) {
            throw new IOException("The marketplace is not available right now.");
        }
        String body = get("action=catalog");
        List<Entry> entries;
        try {
            entries = parse(body);
        } catch (RuntimeException e) {
            throw new IOException("The marketplace gave an answer that could not be read.");
        }
        last = entries;
        try {
            Files.createDirectories(cacheFile.getParent());
            Files.writeString(cacheFile, body, StandardCharsets.UTF_8);
        } catch (IOException e) {
            // Not fatal: the listing just is not available offline next time.
        }
        return new Catalog(entries, false);
    }

    /** Parses the catalog defensively: an entry that does not look right is skipped, never trusted. */
    static List<Entry> parse(String json) {
        JsonObject root = JsonParser.parseString(json).getAsJsonObject();
        if (!root.has("schema_version") || root.get("schema_version").getAsInt() != 1) {
            throw new IllegalArgumentException("unsupported catalog version");
        }
        List<Entry> out = new ArrayList<>();
        JsonArray list = root.getAsJsonArray("modules");
        for (JsonElement el : list) {
            try {
                JsonObject o = el.getAsJsonObject();
                String id = str(o, "id");
                String version = str(o, "version");
                String status = str(o, "status");
                if (!ID.matcher(id).matches() || !SEMVER.matcher(version).matches()
                        || !List.of("active", "risky", "banned").contains(status)) {
                    continue;
                }
                List<Package> packages = new ArrayList<>();
                if (o.has("packages") && o.get("packages").isJsonArray()) {
                    for (JsonElement p : o.getAsJsonArray("packages")) {
                        JsonObject po = p.getAsJsonObject();
                        String url = str(po, "url");
                        String sha = str(po, "sha256").toLowerCase(Locale.ROOT);
                        String os = str(po, "os");
                        if ((url.startsWith("https://") || url.startsWith("http://127.0.0.1") || url.startsWith("http://localhost")) && SHA.matcher(sha).matches() && List.of("windows", "linux", "macos").contains(os)) {
                            packages.add(new Package(os, str(po, "arch").isEmpty() ? "any" : str(po, "arch"), url, sha,
                                    po.has("size") ? po.get("size").getAsLong() : 0));
                        }
                    }
                }
                List<String> tags = new ArrayList<>();
                if (o.has("tags") && o.get("tags").isJsonArray()) {
                    o.getAsJsonArray("tags").forEach(t -> tags.add(t.getAsString()));
                }
                String icon = str(o, "iconUrl");
                out.add(new Entry(id, str(o, "name"), version, str(o, "description"), str(o, "category"), str(o, "publisher"),
                        icon.startsWith("https://") ? icon : "", str(o, "homepageUrl"), str(o, "license"), str(o, "changelog"),
                        str(o, "minimumShellVersion"), List.copyOf(tags), List.copyOf(packages),
                        o.has("downloads") ? o.get("downloads").getAsLong() : 0,
                        o.has("rating") ? o.get("rating").getAsDouble() : 0, o.has("ratingCount") ? o.get("ratingCount").getAsInt() : 0,
                        status, str(o, "statusReason")));
            } catch (RuntimeException e) {
                // Skip a malformed entry.
            }
        }
        return List.copyOf(out);
    }

    private static String str(JsonObject o, String key) {
        return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : "";
    }

    /** The package for this system, or null. A package for the exact architecture wins over an "any" one. */
    public static Package packageFor(Entry e, String os, String arch) {
        Package any = null;
        for (Package p : e.packages()) {
            if (!p.os().equals(os)) {
                continue;
            }
            if (p.arch().equals(arch)) {
                return p;
            }
            if (p.arch().equals("any")) {
                any = p;
            }
        }
        return any;
    }

    public static String thisOs() {
        String n = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        return n.startsWith("windows") ? "windows" : n.contains("mac") || n.contains("darwin") ? "macos" : "linux";
    }

    public static String thisArch() {
        String a = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        return a.contains("aarch64") || a.contains("arm64") ? "arm64" : "amd64";
    }

    /** Why this entry cannot be installed here, or empty if it can. */
    public String problem(Entry e) {
        if (e.blocked()) {
            return e.status().equals("banned") ? "Banned" : "Marked risky";
        }
        if (packageFor(e, thisOs(), thisArch()) == null) {
            return "Not available for this system";
        }
        if (!e.minimumShellVersion().isEmpty() && SEMVER.matcher(e.minimumShellVersion()).matches()
                && compare(e.minimumShellVersion(), shellVersion.split("[-+]")[0]) > 0) {
            return "Needs FileStudio " + e.minimumShellVersion();
        }
        if (!updates.available()) {
            return "This installation has no updater";
        }
        return "";
    }

    public static int compare(String a, String b) {
        String[] x = a.split("\\.");
        String[] y = b.split("\\.");
        for (int i = 0; i < 3; i++) {
            int c = Integer.compare(Integer.parseInt(x[i]), i < y.length ? Integer.parseInt(y[i]) : 0);
            if (c != 0) {
                return c;
            }
        }
        return 0;
    }

    /** Installs a module, then reports the download (best effort). Takes a while: call off the FX thread. */
    public UpdateService.Result install(Entry e) throws IOException {
        String why = problem(e);
        if (!why.isEmpty()) {
            throw new IOException(why + ".");
        }
        Package p = packageFor(e, thisOs(), thisArch());
        UpdateService.Result r = updates.installPackage(e.id(), e.version(), p.url(), p.sha256(), p.size());
        if (r.status().equals("installed")) {
            observer.accept(e.id(), "install");
            try {
                get("action=track&id=" + enc(e.id()) + "&client=" + enc(clientId()));
            } catch (IOException ignored) {
                // The count is informational.
            }
        }
        return r;
    }

    public UpdateService.Result remove(String id) throws IOException {
        UpdateService.Result r = updates.removeModule(id);
        observer.accept(id, "remove");
        return r;
    }

    public void rate(String id, int stars) throws IOException {
        if (stars < 1 || stars > 5) {
            throw new IOException("Choose 1 to 5 stars.");
        }
        get("action=rate&id=" + enc(id) + "&client=" + enc(clientId()) + "&stars=" + stars);
    }

    private volatile java.util.function.BiConsumer<String, String> observer = (id, action) -> { };

    /** Told after a successful install or remove (module id, "install" or "remove"); used for optional statistics. */
    public void setObserver(java.util.function.BiConsumer<String, String> observer) {
        this.observer = observer == null ? (id, action) -> { } : observer;
    }

    /** A random id for this installation, created on first use. It is not linked to any person. */
    String clientId() {
        String id = settings.get(CLIENT_KEY);
        if (id.length() < 16) {
            id = UUID.randomUUID().toString();
            settings.set(CLIENT_KEY, id);
        }
        return id;
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
