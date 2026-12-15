package com.vitalsoft.filestudio.navigation;

/** The fixed destinations of the sidebar. */
public enum Page {
    HOME("home", "Home", "home", null),
    FILE_TOOLS("file-tools", "File Tools", "rename", "file-tools"),
    ORGANIZE("organize", "Organize", "organize", "organize"),
    SCAN("scan", "Scan and Analyze", "duplicate", "scan"),
    ARCHIVES("archives", "Archives", "archive", "archives"),
    INSTALLED("installed", "Installed Modules", "modules", null),
    MARKETPLACE("marketplace", "Marketplace", "market", null),
    ACTIVITY("activity", "Activity / History", "activity", null),
    SETTINGS("settings", "Settings", "settings", null),
    /** Opened from the toolbar, not the sidebar. */
    WATCH_LIST("watch-list", "Watch List", "watch", null),
    IGNORE_LIST("ignore-list", "Ignore List", "ignore", null),
    FILE_SHARE("file-share", "FileShare", "share", null);

    private final String id;
    private final String title;
    private final String icon;
    private final String category;

    Page(String id, String title, String icon, String category) {
        this.id = id;
        this.title = title;
        this.icon = icon;
        this.category = category;
    }

    public String id() { return id; }
    public boolean inSidebar() { return this != WATCH_LIST && this != IGNORE_LIST && this != FILE_SHARE; }
    public String title() { return title; }
    public String icon() { return icon; }
    /** Module category listed on this page, or null. */
    public String category() { return category; }

    public static Page byId(String id) {
        for (Page p : values()) {
            if (p.id.equals(id)) {
                return p;
            }
        }
        return null;
    }
}
