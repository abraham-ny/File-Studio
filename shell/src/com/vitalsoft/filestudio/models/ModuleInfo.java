package com.vitalsoft.filestudio.models;

/** A module known to the shell. Phase 2 merges these with installed descriptors. */
public record ModuleInfo(String id, String family, String name, String description, String category,
                         String template, String icon, String edition, boolean defaultEnabled,
                         boolean multipleTabs, int plannedPhase, String mode) {

    public static final String SHELL_TAB = "shell-tab";
    public static final String BACKGROUND = "background";
    public static final String STANDALONE_WINDOW = "standalone-window";
}
