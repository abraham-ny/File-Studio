package com.vitalsoft.filestudio.services;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * Decides whether FileStudio may nudge the person, and about what. The aim is a rare, useful nudge (by default at
 * most twice a week, never two close together, never the same one twice in two weeks), not a stream of them.
 * Pure logic: no clock, no windows, no files.
 */
public final class ReminderPolicy {
    private static final long DAY = TimeUnit.DAYS.toMillis(1);
    private static final long GIB = 1024L * 1024 * 1024;
    /** The same reminder is not repeated within this time. */
    static final long SAME_REMINDER_COOLDOWN = 14 * DAY;

    public record Facts(long now, long firstRun, long lastCleanup, long lastDuplicateScan, boolean watchConfigured,
                        long freeBytes, long totalBytes, boolean cleanupAvailable, boolean duplicatesAvailable,
                        boolean watchAvailable, boolean online) { }

    /** @param shown reminder id to the time it was last shown */
    public record Config(boolean enabled, int perWeek, boolean onlyOnline, long snoozeUntil, Map<String, Long> shown) { }

    /** @param target which part of the app the button opens: cleanup, duplicate-finder or watch-list */
    public record Reminder(String id, String title, String body, String actionLabel, String target) { }

    private ReminderPolicy() { }

    public static Optional<Reminder> next(Facts f, Config c) {
        if (!c.enabled() || f.now() < c.snoozeUntil() || f.firstRun() <= 0 || c.perWeek() < 1) {
            return Optional.empty();
        }
        // A low disk is the one thing worth saying even without a connection.
        boolean low = f.totalBytes() > 0 && (f.freeBytes() < f.totalBytes() / 10 || f.freeBytes() < 5 * GIB);
        if (low && f.cleanupAvailable() && cooled(c, "low-disk", f.now(), 7 * DAY)) {
            return Optional.of(new Reminder("low-disk", "Your disk is running low",
                    "Only " + gib(f.freeBytes()) + " is free. Cleaning up leftover files can free some of it.",
                    "Clean up", "cleanup"));
        }
        if (c.onlyOnline() && !f.online()) {
            return Optional.empty();
        }
        // Spacing: at most perWeek in any week, and never two close together.
        int inWeek = 0;
        long newest = 0;
        for (long t : c.shown().values()) {
            if (f.now() - t < 7 * DAY) {
                inWeek++;
            }
            newest = Math.max(newest, t);
        }
        if (inWeek >= c.perWeek() || (newest > 0 && f.now() - newest < 7 * DAY / c.perWeek())) {
            return Optional.empty();
        }
        long cleanupBase = f.lastCleanup() > 0 ? f.lastCleanup() : f.firstRun();
        if (f.cleanupAvailable() && f.now() - cleanupBase >= (f.lastCleanup() > 0 ? 14 : 5) * DAY
                && cooled(c, "cleanup", f.now(), SAME_REMINDER_COOLDOWN)) {
            return Optional.of(new Reminder("cleanup", "Free up some space",
                    "Clean up residual files and unnecessary data, and look for duplicates, to free up space.",
                    "Scan for leftovers", "cleanup"));
        }
        long dupBase = f.lastDuplicateScan() > 0 ? f.lastDuplicateScan() : f.firstRun();
        if (f.duplicatesAvailable() && f.now() - dupBase >= (f.lastDuplicateScan() > 0 ? 30 : 7) * DAY
                && cooled(c, "duplicates", f.now(), SAME_REMINDER_COOLDOWN)) {
            return Optional.of(new Reminder("duplicates", "Look for duplicate files",
                    "Identical copies of files take up space. A scan only reports; nothing is changed.",
                    "Find duplicates", "duplicate-finder"));
        }
        if (f.watchAvailable() && !f.watchConfigured() && f.now() - f.firstRun() >= 7 * DAY
                && cooled(c, "watch", f.now(), 30 * DAY)) {
            return Optional.of(new Reminder("watch", "Keep an eye on your important folders",
                    "The Watch List can alert you when large or sensitive files appear in folders you choose.",
                    "Open Watch List", "watch-list"));
        }
        return Optional.empty();
    }

    private static boolean cooled(Config c, String id, long now, long cooldown) {
        Long last = c.shown().get(id);
        return last == null || now - last >= cooldown;
    }

    static String gib(long bytes) {
        return String.format(java.util.Locale.ROOT, "%.1f GB", bytes / (double) GIB);
    }

    /** "id@millis,id@millis" as stored in the settings. Unreadable parts are dropped. */
    public static Map<String, Long> parse(String text) {
        Map<String, Long> out = new java.util.LinkedHashMap<>();
        for (String part : text.split(",")) {
            int at = part.indexOf('@');
            if (at > 0) {
                try {
                    out.put(part.substring(0, at).trim(), Long.parseLong(part.substring(at + 1).trim()));
                } catch (NumberFormatException ignored) {
                    // Skip.
                }
            }
        }
        return out;
    }

    public static String format(Map<String, Long> shown) {
        StringBuilder sb = new StringBuilder();
        shown.forEach((k, v) -> sb.append(sb.length() > 0 ? "," : "").append(k).append('@').append(v));
        return sb.toString();
    }
}
