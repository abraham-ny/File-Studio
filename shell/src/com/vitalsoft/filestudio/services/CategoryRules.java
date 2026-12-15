package com.vitalsoft.filestudio.services;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.vitalsoft.filestudio.models.Category;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Organizer categories: parsing, validation and storage format. */
public final class CategoryRules {
    private static final Pattern BAD_FOLDER = Pattern.compile("[<>:\"/\\\\|?*\\p{Cntrl}]");

    private CategoryRules() { }

    static List<Category> parseDocument(String json) {
        return fromArray(Presets.versioned(json).getAsJsonArray("categories"));
    }

    public static List<Category> fromJson(String json) {
        return fromArray(JsonParser.parseString(json).getAsJsonArray());
    }

    public static String toJson(List<Category> categories) {
        JsonArray array = new JsonArray();
        for (Category c : categories) {
            JsonObject o = new JsonObject();
            o.addProperty("name", c.name());
            o.addProperty("folder", c.folder());
            JsonArray extensions = new JsonArray();
            c.extensions().forEach(extensions::add);
            o.add("extensions", extensions);
            array.add(o);
        }
        return array.toString();
    }

    /** Accepts "jpg, .PNG *.gif" and returns [jpg, png, gif]. */
    public static List<String> parseExtensions(String text) {
        Set<String> result = new LinkedHashSet<>();
        for (String part : text.split("[,;\\s]+")) {
            String ext = part.toLowerCase(Locale.ROOT).replaceFirst("^\\*?\\.+", "");
            if (!ext.isEmpty()) {
                result.add(ext);
            }
        }
        return List.copyOf(result);
    }

    /** Returns a message describing the first problem, or null when valid. */
    public static String validate(List<Category> categories) {
        Set<String> names = new java.util.HashSet<>();
        Map<String, String> owner = new HashMap<>();
        for (Category c : categories) {
            if (c.name().isBlank() || !names.add(c.name().toLowerCase(Locale.ROOT))) {
                return "Category names must be present and unique.";
            }
            String folder = c.folder();
            if (folder.isBlank() || folder.equals(".") || folder.equals("..") || BAD_FOLDER.matcher(folder).find()) {
                return "\"" + c.name() + "\" needs a plain folder name (no slashes or reserved characters).";
            }
            for (String ext : c.extensions()) {
                String other = owner.put(ext, c.name());
                if (other != null) {
                    return "Extension ." + ext + " is in both " + other + " and " + c.name() + ".";
                }
            }
        }
        return null;
    }

    private static List<Category> fromArray(JsonArray array) {
        List<Category> result = new ArrayList<>();
        for (JsonElement element : array) {
            JsonObject o = element.getAsJsonObject();
            List<String> extensions = new ArrayList<>();
            o.getAsJsonArray("extensions").forEach(e -> extensions.add(e.getAsString()));
            result.add(new Category(o.get("name").getAsString(), o.get("folder").getAsString(), List.copyOf(extensions)));
        }
        String problem = validate(result);
        if (problem != null) {
            throw new IllegalArgumentException(problem);
        }
        return List.copyOf(result);
    }
}
