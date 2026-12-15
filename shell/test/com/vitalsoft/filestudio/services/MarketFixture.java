package com.vitalsoft.filestudio.services;

import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Test helper: a local stand-in for the marketplace web app plus the module package it points to. */
public final class MarketFixture implements AutoCloseable {
    public final HttpServer server;
    public final String base;
    public final List<String> requests = new CopyOnWriteArrayList<>();
    public final byte[] zip;
    public final String zipSha;

    public MarketFixture() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(out)) {
            z.putNextEntry(new ZipEntry("module.json"));
            z.write(UpdateFixture.moduleJson("zip-tool", "1.0.0").getBytes(StandardCharsets.UTF_8));
            z.closeEntry();
            z.putNextEntry(new ZipEntry("zip-tool"));
            z.write("binary".getBytes(StandardCharsets.UTF_8));
            z.closeEntry();
        }
        zip = out.toByteArray();
        zipSha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(zip));
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/exec", ex -> {
            String q = ex.getRequestURI().getQuery() == null ? "" : ex.getRequestURI().getQuery();
            requests.add(q);
            byte[] body = q.startsWith("action=catalog") ? catalog().getBytes(StandardCharsets.UTF_8) : "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.createContext("/pkg.zip", ex -> {
            ex.sendResponseHeaders(200, zip.length);
            ex.getResponseBody().write(zip);
            ex.close();
        });
        server.start();
    }

    public String address() {
        return base + "/exec";
    }

    private String pkg(String os, String sha) {
        return "{\"os\":\"" + os + "\",\"arch\":\"any\",\"url\":\"" + base + "/pkg.zip\",\"sha256\":\"" + sha + "\",\"size\":0}";
    }

    private String entry(String id, String name, String desc, String category, String status, String reason, String extra, String packages) {
        return "{\"id\":\"" + id + "\",\"name\":\"" + name + "\",\"version\":\"1.0.0\",\"description\":\"" + desc + "\",\"category\":\"" + category
                + "\",\"publisher\":\"Dev Studio\",\"downloads\":1234,\"rating\":4.5,\"ratingCount\":8,\"status\":\"" + status
                + "\",\"statusReason\":\"" + reason + "\",\"tags\":[\"alpha\",\"beta\"]" + extra + ",\"packages\":[" + packages + "]}";
    }

    String catalog() {
        String all = pkg("windows", zipSha) + "," + pkg("linux", zipSha) + "," + pkg("macos", zipSha);
        return "{\"schema_version\":1,\"modules\":["
                + entry("zip-tool", "Zip Tool", "Packs files into archives quickly", "Archives", "active", "", "", all) + ","
                + entry("bad-tool", "Bad Tool", "Does something nasty", "Other", "banned", "Contains malware", "", "") + ","
                + entry("risky-tool", "Risky Tool", "Touches files it should not", "Other", "risky", "Writes outside its folder", "", "") + ","
                + entry("future-tool", "Future Tool", "Needs a much newer app", "Developer", "active", "", ",\"minimumShellVersion\":\"99.0.0\"", all) + ","
                + entry("hostile-tool", "Hostile Tool", "Package over plain http", "Other", "active", "", "", "{\"os\":\"linux\",\"arch\":\"any\",\"url\":\"http://evil.example/x.zip\",\"sha256\":\"" + zipSha + "\"}") + ","
                + "{\"id\":\"Bad Id\",\"version\":\"1.0.0\",\"status\":\"active\"},{\"id\":\"weird-status\",\"version\":\"1.0.0\",\"status\":\"pending\"},\"junk\"]}";
    }

    @Override
    public void close() {
        server.stop(0);
    }

    public static void unused() throws IOException { }
}
