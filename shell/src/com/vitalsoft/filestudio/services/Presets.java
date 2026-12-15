package com.vitalsoft.filestudio.services;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.vitalsoft.filestudio.models.Category;
import com.vitalsoft.filestudio.models.ModuleInfo;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Reads and validates the JSON presets shipped with the application. */
public record Presets(List<ModuleInfo> modules, Map<String, String> defaultSettings, List<Category> organizerCategories) {

    private static final Pattern ID = Pattern.compile("[a-z0-9]+(-[a-z0-9]+)*");

    public static Presets load() throws IOException {
        return new Presets(
                parseModules(resource("stock-modules.json")),
                parseSettings(resource("default-settings.json")),
                CategoryRules.parseDocument(resource("default-organizer-rules.json")));
    }

    public ModuleInfo module(String id) {
        return modules.stream().filter(m -> m.id().equals(id)).findFirst().orElse(null);
    }

    public static List<ModuleInfo> parseModules(String json) {
        JsonObject root = versioned(json);
        List<ModuleInfo> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (JsonElement element : root.getAsJsonArray("modules")) {
            JsonObject m = element.getAsJsonObject();
            String id = required(m, "id");
            if (!ID.matcher(id).matches() || !seen.add(id)) {
                throw new IllegalArgumentException("Invalid or repeated module id: " + id);
            }
            result.add(new ModuleInfo(id, required(m, "family"), required(m, "name"), required(m, "description"),
                    required(m, "category"), required(m, "template"), required(m, "icon"), required(m, "edition"),
                    m.get("default_enabled").getAsBoolean(), m.get("multiple_tabs").getAsBoolean(),
                    m.get("planned_phase").getAsInt(), mode(m)));
        }
        return List.copyOf(result);
    }

    private static String mode(JsonObject module) {
        String mode = required(module, "mode");
        if (!mode.equals(ModuleInfo.SHELL_TAB) && !mode.equals(ModuleInfo.STANDALONE_WINDOW)) {
            throw new IllegalArgumentException("Unknown presentation mode: " + mode);
        }
        return mode;
    }

    public static Map<String, String> parseSettings(String json) {
        Map<String, String> result = new LinkedHashMap<>();
        versioned(json).getAsJsonObject("settings").entrySet()
                .forEach(e -> result.put(e.getKey(), e.getValue().getAsString()));
        return result;
    }

    static JsonObject versioned(String json) {
        JsonObject root = JsonParser.parseString(json).getAsJsonObject();
        if (!root.has("schema_version") || root.get("schema_version").getAsInt() != 1) {
            throw new IllegalArgumentException("Unsupported preset schema version");
        }
        return root;
    }

    private static String required(JsonObject object, String name) {
        JsonElement value = object.get(name);
        if (value == null || value.getAsString().isBlank()) {
            throw new IllegalArgumentException("Preset is missing '" + name + "'");
        }
        return value.getAsString();
    }

    private static String resource(String name) throws IOException {
        try (InputStream in = Presets.class.getResourceAsStream("/presets/" + name)) {
            if (in == null) {
                throw new IOException("Missing preset: " + name);
            }
            try (Reader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                StringBuilder text = new StringBuilder();
                char[] buffer = new char[4096];
                for (int n; (n = reader.read(buffer)) != -1; ) {
                    text.append(buffer, 0, n);
                }
                return text.toString();
            }
        }
    }
}
