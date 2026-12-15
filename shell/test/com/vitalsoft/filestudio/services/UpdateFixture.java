package com.vitalsoft.filestudio.services;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;

/**
 * Test helper: a module installed the stock way, a modules.json offering a newer build of it for this system
 * (and a different version for another system, to prove the right one is chosen), and an app.json.
 */
public final class UpdateFixture {
    public final Path modulesDir;
    public final Path modulesJson;
    public final Path appJson;
    public final String id;

    private UpdateFixture(Path modulesDir, Path modulesJson, Path appJson, String id) {
        this.modulesDir = modulesDir;
        this.modulesJson = modulesJson;
        this.appJson = appJson;
        this.id = id;
    }

    static String moduleJson(String id, String version) {
        return "{\"schema_version\":1,\"id\":\"" + id + "\",\"family\":\"x\",\"name\":\"Updatable\",\"version\":\"" + version
                + "\",\"description\":\"d\",\"publisher\":\"p\",\"type\":\"module\",\"edition\":\"free\",\"executable\":\"" + id + "\","
                + "\"protocol\":1,\"presentation\":{\"mode\":\"shell-tab\",\"template\":\"utility\",\"category\":\"scan\"},"
                + "\"capabilities\":[],\"minimum_shell_version\":\"3.0.0\"}";
    }

    static String thisOs() {
        String n = System.getProperty("os.name").toLowerCase();
        return n.startsWith("windows") ? "windows" : n.contains("mac") ? "macos" : "linux";
    }

    private static String file(Path dir, String name, byte[] data) throws Exception {
        Path f = dir.resolve(name);
        Files.write(f, data);
        return "{\"path\":\"" + name + "\",\"url\":\"" + f.toUri() + "\",\"size\":" + data.length + ",\"sha256\":\""
                + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data)) + "\"}";
    }

    private static String build(Path release, String id, String os, String version) throws Exception {
        String exe = os.equals("windows") ? id + ".exe" : id;
        Path dir = Files.createDirectories(release.resolve(os));
        return "{\"os\":\"" + os + "\",\"arch\":\"any\",\"version\":\"" + version + "\",\"minimum_shell_version\":\"3.0.0\","
                + "\"changelog\":\"Fixes things.\",\"dependencies\":[],\"files\":["
                + file(dir, "module.json", moduleJson(id, version).getBytes(StandardCharsets.UTF_8)) + ","
                + file(dir, exe, ("new " + os).getBytes(StandardCharsets.UTF_8)) + "]}";
    }

    /** The module is installed at oldVersion; this system's build is newVersion; the other system's build is 9.0.0. */
    public static UpdateFixture create(Path dir, String id, String oldVersion, String newVersion, String appVersion) throws Exception {
        Path modules = Files.createDirectories(dir.resolve("modules"));
        Path stock = Files.createDirectories(modules.resolve(id));
        Files.writeString(stock.resolve("module.json"), moduleJson(id, oldVersion));
        boolean windows = thisOs().equals("windows");
        Files.writeString(stock.resolve(windows ? id + ".exe" : id), "old");

        Path release = Files.createDirectories(dir.resolve("release"));
        String other = windows ? "linux" : "windows";
        Path modulesJson = release.resolve("modules.json");
        Files.writeString(modulesJson, "{\"schema_version\":2,\"modules\":[{\"id\":\"" + id + "\",\"platforms\":["
                + build(release, id, other, "9.0.0") + "," + build(release, id, thisOs(), newVersion) + "]}]}");

        byte[] pkg = "full app package".getBytes(StandardCharsets.UTF_8);
        Path appFiles = Files.createDirectories(release.resolve("app"));
        String pkgFile = file(appFiles, "FileStudio-" + appVersion + "-setup", pkg);
        String entry = pkgFile.substring(pkgFile.indexOf("\"url\""));
        Path appJson = release.resolve("app.json");
        Files.writeString(appJson, "{\"schema_version\":2,\"version\":\"" + appVersion + "\",\"changelog\":\"Everything is new.\","
                + "\"platforms\":[{\"os\":\"" + thisOs() + "\",\"arch\":\"any\",\"name\":\"FileStudio-" + appVersion + "-setup\","
                + entry + "]}".substring(0, 0));
        // entry ends with "}" closing the file object; close the platform entry and the arrays.
        Files.writeString(appJson, Files.readString(appJson) + "]}");
        return new UpdateFixture(modules, modulesJson, appJson, id);
    }
}
