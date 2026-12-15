package com.vitalsoft.filestudio.services;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The Ignore List rules, as the workers apply them: case-insensitive; a pattern without a "/" is matched against
 * each file or folder name; a pattern with one is matched against the whole path, and a folder path ignores
 * everything below it. In a pattern * matches any run of characters except /, ? one character, [..] a set.
 * This copy lets the Ignore List screen show what a rule does; the workers have their own implementation.
 */
public final class IgnoreMatcher {
    private record Rule(String pattern, Pattern regex, boolean path) { }

    private final List<Rule> rules = new ArrayList<>();

    public IgnoreMatcher(List<String> patterns) {
        for (String raw : patterns) {
            String p = slash(raw.trim()).toLowerCase(Locale.ROOT);
            if (!p.isEmpty()) {
                rules.add(new Rule(p, Pattern.compile(glob(p)), p.contains("/")));
            }
        }
    }

    public boolean ignored(String path) {
        String full = slash(path).toLowerCase(Locale.ROOT);
        String name = full.substring(full.lastIndexOf('/') + 1);
        for (Rule r : rules) {
            if (!r.path()) {
                if (r.regex().matcher(name).matches()) {
                    return true;
                }
                continue;
            }
            String folder = r.pattern().endsWith("/") ? r.pattern().substring(0, r.pattern().length() - 1) : r.pattern();
            if (r.regex().matcher(full).matches() || full.equals(folder) || full.startsWith(folder + "/")) {
                return true;
            }
        }
        return false;
    }

    /** Like the workers: backslashes are separators on Windows only. */
    private static String slash(String s) {
        return java.io.File.separatorChar == '\\' ? s.replace('\\', '/') : s;
    }

    static String glob(String p) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < p.length(); i++) {
            char c = p.charAt(i);
            switch (c) {
                case '*' -> out.append("[^/]*");
                case '?' -> out.append("[^/]");
                case '[' -> {
                    int end = p.indexOf(']', i + 1);
                    if (end < 0) {
                        out.append("\\[");
                    } else {
                        String set = p.substring(i + 1, end);
                        boolean negate = set.startsWith("^") || set.startsWith("!");
                        if (negate) {
                            set = set.substring(1);
                        }
                        out.append('[').append(negate ? "^" : "").append(set.replace("\\", "\\\\").replace("[", "\\[")).append(']');
                        i = end;
                    }
                }
                default -> out.append(Pattern.quote(String.valueOf(c)));
            }
        }
        return out.toString();
    }
}
