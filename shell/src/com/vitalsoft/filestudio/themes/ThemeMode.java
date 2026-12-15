package com.vitalsoft.filestudio.themes;

import java.util.Locale;

public enum ThemeMode {
    SYSTEM, LIGHT, DARK;

    public static ThemeMode parse(String value) {
        for (ThemeMode m : values()) {
            if (m.id().equals(value)) {
                return m;
            }
        }
        return SYSTEM;
    }

    public String id() {
        return name().toLowerCase(Locale.ROOT);
    }
}
