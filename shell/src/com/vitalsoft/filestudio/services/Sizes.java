package com.vitalsoft.filestudio.services;

import java.util.Locale;

public final class Sizes {
    private Sizes() { }

    /** 1536 becomes "1.5 KB". Decimal units, as drive makers and most file managers use. */
    public static String human(long bytes) {
        if (bytes < 1000) {
            return bytes + " B";
        }
        String[] units = {"KB", "MB", "GB", "TB", "PB"};
        double value = bytes;
        int i = -1;
        while (value >= 1000 && i < units.length - 1) {
            value /= 1000;
            i++;
        }
        return String.format(Locale.ROOT, value >= 100 ? "%.0f %s" : "%.1f %s", value, units[i]);
    }
}
