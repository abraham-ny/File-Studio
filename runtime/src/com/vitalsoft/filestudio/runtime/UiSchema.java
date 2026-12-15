package com.vitalsoft.filestudio.runtime;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Restricted, data-only description of a module's extra controls (version 1). */
public record UiSchema(int version, List<Control> controls) {

    public static final UiSchema EMPTY = new UiSchema(1, List.of());

    private static final Set<String> TYPES = Set.of("dropdown", "checkbox", "toggle", "text", "number", "radio",
            "multiselect", "slider", "file-types", "directory", "label", "separator");
    /** Shell settings a control may take its default from. */
    private static final Set<String> DEFAULT_SOURCES = Set.of("files.includeHidden", "files.followSymlinks");
    private static final Pattern ID = Pattern.compile("[a-z][a-z0-9_]{0,40}");

    public record Option(String value, String label) { }

    public record Control(String id, String type, String label, JsonElement defaultValue, List<Option> options,
                          double min, double max, int maxLength, boolean required,
                          String visibleControl, JsonElement visibleEquals, String defaultFrom) {
        public boolean holdsValue() {
            return !type.equals("label") && !type.equals("separator");
        }
    }

    public static UiSchema parse(JsonObject root) {
        require(root.has("schema_version") && root.get("schema_version").getAsInt() == 1,
                "unsupported UI schema version");
        JsonArray array = root.getAsJsonArray("controls");
        require(array != null && array.size() <= 100, "controls must be a list of at most 100");
        List<Control> controls = new ArrayList<>();
        Set<String> ids = new LinkedHashSet<>();
        for (JsonElement element : array) {
            JsonObject o = element.getAsJsonObject();
            String type = string(o, "type", "");
            require(TYPES.contains(type), "unknown control type: " + type);
            boolean value = !type.equals("label") && !type.equals("separator");
            String id = string(o, "id", "");
            if (value) {
                require(ID.matcher(id).matches() && !ids.contains(id), "control ids must be unique: '" + id + "'");
            }
            String label = string(o, "label", "");
            require(label.length() <= 500, "label too long");
            List<Option> options = new ArrayList<>();
            if (type.equals("dropdown") || type.equals("radio") || type.equals("multiselect")) {
                JsonArray list = o.getAsJsonArray("options");
                require(list != null && !list.isEmpty() && list.size() <= 200, id + " needs 1-200 options");
                for (JsonElement option : list) {
                    JsonObject p = option.getAsJsonObject();
                    options.add(new Option(string(p, "value", ""), string(p, "label", string(p, "value", ""))));
                }
            }
            double min = number(o, "min", 0);
            double max = number(o, "max", type.equals("slider") ? 100 : 1_000_000_000);
            require(min <= max, id + ": min exceeds max");
            int maxLength = (int) Math.max(1, Math.min(4096, number(o, "maxLength", 1024)));
            String visibleControl = null;
            JsonElement visibleEquals = null;
            if (o.has("visible_when")) {
                JsonObject rule = o.getAsJsonObject("visible_when");
                visibleControl = string(rule, "control", "");
                visibleEquals = rule.get("equals");
                require(ids.contains(visibleControl) && visibleEquals != null && visibleEquals.isJsonPrimitive(),
                        "visible_when must test an earlier control");
            }
            String defaultFrom = o.has("default_from") ? string(o, "default_from", "") : null;
            require(defaultFrom == null || DEFAULT_SOURCES.contains(defaultFrom), "default_from not allowed");
            Control control = new Control(id, type, label, o.get("default"), List.copyOf(options), min, max, maxLength,
                    o.has("required") && o.get("required").getAsBoolean(), visibleControl, visibleEquals, defaultFrom);
            if (value && control.defaultValue() != null) {
                check(control, control.defaultValue());
            }
            controls.add(control);
            if (value) {
                ids.add(id);
            }
        }
        return new UiSchema(1, List.copyOf(controls));
    }

    /** The default, or an empty value of the right type. */
    public static JsonElement initialValue(Control c) {
        if (c.defaultValue() != null) {
            return c.defaultValue();
        }
        return switch (c.type()) {
            case "checkbox", "toggle" -> new JsonPrimitive(false);
            case "number", "slider" -> new JsonPrimitive(c.min());
            case "multiselect", "file-types" -> new JsonArray();
            case "dropdown", "radio" -> new JsonPrimitive(c.options().get(0).value());
            default -> new JsonPrimitive("");
        };
    }

    public Set<String> visible(Map<String, JsonElement> values) {
        Set<String> shown = new LinkedHashSet<>();
        for (Control c : controls) {
            if (c.holdsValue() && isVisible(c, values, shown)) {
                shown.add(c.id());
            }
        }
        return shown;
    }

    public boolean isVisible(Control c, Map<String, JsonElement> values, Set<String> shown) {
        return c.visibleControl() == null
                || shown.contains(c.visibleControl()) && c.visibleEquals().equals(values.get(c.visibleControl()));
    }

    /** Validates what the user entered. Hidden controls are not submitted. */
    public JsonObject collect(Map<String, JsonElement> values) {
        Map<String, JsonElement> all = new HashMap<>(values);
        for (Control c : controls) {
            if (c.holdsValue()) {
                all.putIfAbsent(c.id(), initialValue(c));
            }
        }
        Set<String> shown = visible(all);
        JsonObject result = new JsonObject();
        for (Control c : controls) {
            if (shown.contains(c.id())) {
                check(c, all.get(c.id()));
                result.add(c.id(), all.get(c.id()));
            }
        }
        return result;
    }

    private static void check(Control c, JsonElement v) {
        String name = c.label().isEmpty() ? c.id() : c.label();
        switch (c.type()) {
            case "checkbox", "toggle" -> require(isPrimitive(v) && v.getAsJsonPrimitive().isBoolean(),
                    name + " must be on or off");
            case "number", "slider" -> {
                require(isPrimitive(v) && v.getAsJsonPrimitive().isNumber(), name + " must be a number");
                double d = v.getAsDouble();
                require(d >= c.min() && d <= c.max(),
                        name + " must be between " + (long) c.min() + " and " + (long) c.max());
            }
            case "dropdown", "radio" -> require(isPrimitive(v) && c.options().stream()
                    .anyMatch(o -> o.value().equals(v.getAsString())), name + " has an unknown choice");
            case "multiselect" -> {
                require(v != null && v.isJsonArray(), name + " must be a list");
                v.getAsJsonArray().forEach(item -> require(c.options().stream()
                        .anyMatch(o -> o.value().equals(item.getAsString())), name + " has an unknown choice"));
            }
            case "file-types" -> require(v != null && v.isJsonArray() && v.getAsJsonArray().size() <= 500,
                    name + " must be a list");
            default -> {
                require(isPrimitive(v) && v.getAsJsonPrimitive().isString(), name + " must be text");
                require(v.getAsString().length() <= c.maxLength(), name + " is too long");
                require(!c.required() || !v.getAsString().isBlank(), name + " is required");
            }
        }
    }

    private static boolean isPrimitive(JsonElement v) {
        return v != null && v.isJsonPrimitive();
    }

    private static String string(JsonObject o, String name, String fallback) {
        return o.has(name) ? o.get(name).getAsString() : fallback;
    }

    private static double number(JsonObject o, String name, double fallback) {
        return o.has(name) ? o.get(name).getAsDouble() : fallback;
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalArgumentException(message);
        }
    }
}
