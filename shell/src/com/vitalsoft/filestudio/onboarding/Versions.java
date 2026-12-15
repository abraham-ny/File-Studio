package com.vitalsoft.filestudio.onboarding;

import java.util.regex.Pattern;

/** Orders version names such as 3.0.0, 3.0.0-phase5 and 3.0.0-phase5b. A name with a suffix is older than the plain one. */
public final class Versions {
    private static final Pattern SPLIT = Pattern.compile("[.\\-]");

    private Versions() { }

    public static int compare(String a, String b) {
        String[] x = SPLIT.split(a.trim());
        String[] y = SPLIT.split(b.trim());
        int core = 3;
        for (int i = 0; i < core; i++) {
            int c = Long.compare(number(x, i), number(y, i));
            if (c != 0) {
                return c;
            }
        }
        boolean xs = x.length > core;
        boolean ys = y.length > core;
        if (xs != ys) {
            return xs ? -1 : 1;
        }
        // Both have a suffix (or neither): compare it piece by piece, numbers as numbers.
        for (int i = core; i < Math.max(x.length, y.length); i++) {
            String p = i < x.length ? x[i] : "";
            String q = i < y.length ? y[i] : "";
            int c = naturalCompare(p, q);
            if (c != 0) {
                return c;
            }
        }
        return 0;
    }

    private static long number(String[] parts, int i) {
        try {
            return i < parts.length ? Long.parseLong(parts[i]) : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static int naturalCompare(String p, String q) {
        String[] a = p.split("(?<=\\D)(?=\\d)|(?<=\\d)(?=\\D)");
        String[] b = q.split("(?<=\\D)(?=\\d)|(?<=\\d)(?=\\D)");
        for (int i = 0; i < Math.max(a.length, b.length); i++) {
            String s = i < a.length ? a[i] : "";
            String t = i < b.length ? b[i] : "";
            int c;
            if (!s.isEmpty() && !t.isEmpty() && Character.isDigit(s.charAt(0)) && Character.isDigit(t.charAt(0))) {
                c = Long.compare(Long.parseLong(s), Long.parseLong(t));
            } else {
                c = s.compareTo(t);
            }
            if (c != 0) {
                return c;
            }
        }
        return 0;
    }
}
