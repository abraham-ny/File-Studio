package com.vitalsoft.filestudio.services;

import java.util.concurrent.TimeUnit;

/** When a cleanup is due. Pure arithmetic so it can be tested without a clock or a window. */
public record CleanupSchedule(String every, int customDays) {
    /** After an "are you sure?" notice nobody reacted to, wait this long before asking again. */
    public static final long REPROMPT_MILLIS = TimeUnit.DAYS.toMillis(3);

    public static CleanupSchedule from(SettingsService settings) {
        return new CleanupSchedule(settings.get("cleanup.schedule"), settings.getInt("cleanup.everyDays", 1, 365));
    }

    /** Days between cleanups, or 0 when scheduling is off. */
    public int intervalDays() {
        return switch (every) {
            case "daily" -> 1;
            case "weekly" -> 7;
            case "monthly" -> 30;
            case "custom" -> customDays;
            default -> 0;
        };
    }

    public boolean enabled() {
        return intervalDays() > 0;
    }

    /**
     * @param lastRun   when a cleanup last finished, or 0 if never
     * @param firstRun  when FileStudio was first used, the starting point if nothing was cleaned yet
     * @return the time the next cleanup is due
     */
    public long dueAt(long lastRun, long firstRun) {
        long base = lastRun > 0 ? lastRun : firstRun;
        return base + TimeUnit.DAYS.toMillis(intervalDays());
    }

    public boolean isDue(long now, long lastRun, long firstRun) {
        return enabled() && firstRun > 0 && now >= dueAt(lastRun, firstRun);
    }

    public boolean mayAskAgain(long now, long lastPrompt) {
        return lastPrompt <= 0 || now - lastPrompt >= REPROMPT_MILLIS;
    }
}
