package com.vitalsoft.filestudio.modules;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.List;
import java.util.stream.Collectors;

/** Text forms of worker results. */
public final class Results {
    private Results() { }

    public static String cell(JsonElement value) {
        if (value == null || value.isJsonNull()) {
            return "";
        }
        return value.isJsonPrimitive() ? value.getAsString() : value.toString();
    }

    public static String csv(List<String> columns, List<JsonObject> rows) {
        StringBuilder text = new StringBuilder(line(columns));
        for (JsonObject row : rows) {
            text.append(line(columns.stream().map(c -> cell(row.get(c))).collect(Collectors.toList())));
        }
        return text.toString();
    }

    private static String line(List<String> cells) {
        return cells.stream().map(Results::quote).collect(Collectors.joining(",")) + "\r\n";
    }

    /** File names are untrusted: a leading =, +, - or @ would run as a spreadsheet formula. */
    private static String quote(String value) {
        String safe = !value.isEmpty() && "=+-@\t\r".indexOf(value.charAt(0)) >= 0 && !value.matches("-?\\d+(\\.\\d+)?")
                ? "'" + value : value;
        return '"' + safe.replace("\"", "\"\"") + '"';
    }
}
