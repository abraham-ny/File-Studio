package com.vitalsoft.filestudio.onboarding;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** What changed in each version, shown after an update. Read from presets/changelog.json. */
public final class Changelog {
    public record Change(String type, String text) { }

    public record Entry(String version, String date, String title, List<Change> changes) { }

    private final List<Entry> entries;

    public Changelog(List<Entry> entries) {
        this.entries = entries.stream().sorted(Comparator.comparing(Entry::version, Versions::compare).reversed()).toList();
    }

    public static Changelog load() {
        try (InputStream in = Changelog.class.getResourceAsStream("/presets/changelog.json")) {
            if (in == null) {
                return new Changelog(List.of());
            }
            return parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException e) {
            return new Changelog(List.of()); // A damaged file must not stop the program from starting.
        }
    }

    public static Changelog parse(String json) {
        JsonObject root = JsonParser.parseString(json).getAsJsonObject();
        List<Entry> list = new ArrayList<>();
        for (JsonElement v : root.getAsJsonArray("versions")) {
            JsonObject o = v.getAsJsonObject();
            List<Change> changes = new ArrayList<>();
            for (JsonElement c : o.getAsJsonArray("changes")) {
                JsonObject co = c.getAsJsonObject();
                changes.add(new Change(co.get("type").getAsString(), co.get("text").getAsString()));
            }
            list.add(new Entry(o.get("version").getAsString(), o.has("date") ? o.get("date").getAsString() : "",
                    o.has("title") ? o.get("title").getAsString() : "", changes));
        }
        return new Changelog(list);
    }

    /** All entries, newest first. */
    public List<Entry> all() {
        return entries;
    }

    /** Entries newer than {@code seen} and not newer than {@code current}, newest first, at most {@code limit}. */
    public List<Entry> since(String seen, String current, int limit) {
        return entries.stream().filter(e -> Versions.compare(e.version(), seen) > 0 && Versions.compare(e.version(), current) <= 0)
                .limit(limit).toList();
    }
}
