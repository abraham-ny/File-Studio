package com.vitalsoft.filestudio.services;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;

/**
 * The forced update check: three months after the application was installed or updated, FileStudio must check
 * the app repository for a newer version before it can be used. If there is none, the next check is due three
 * months after that check. This only decides when a check is due; the dialog that performs it is
 * onboarding/ExpiryGate. It does not defend against someone setting the system clock back.
 */
public final class ExpiryPolicy {
    public static final String INSTALLED_VERSION = "app.installedVersion";
    public static final String INSTALLED_AT = "app.installedAt";
    public static final String LAST_CHECK = "app.lastForcedCheck";
    public static final String POSTPONED_UNTIL = "app.forcedCheckPostponedUntil";
    public static final int MONTHS = 3;
    /** Offered only when the check could not run (no network, no source), so a plane trip is not a lock-out. */
    public static final Duration POSTPONE = Duration.ofDays(1);

    private final SettingsService settings;
    private final Clock clock;

    public ExpiryPolicy(SettingsService settings, Clock clock) {
        this.settings = settings;
        this.clock = clock;
    }

    /** Starts a new three-month period when this is the first run or the version changed (an update was installed). */
    public void recordRun(String version) {
        if (!version.equals(settings.get(INSTALLED_VERSION)) || parse(settings.get(INSTALLED_AT)) == null) {
            settings.set(INSTALLED_VERSION, version);
            settings.set(INSTALLED_AT, clock.instant().toString());
            settings.set(LAST_CHECK, "");
            settings.set(POSTPONED_UNTIL, "");
        }
    }

    /** When the next forced check falls due. */
    public Instant dueAt() {
        Instant from = parse(settings.get(INSTALLED_AT));
        Instant last = parse(settings.get(LAST_CHECK));
        if (from == null) {
            from = clock.instant();
        }
        if (last != null && last.isAfter(from)) {
            from = last;
        }
        ZoneId zone = ZoneId.systemDefault();
        return ZonedDateTime.ofInstant(from, zone).plusMonths(MONTHS).toInstant();
    }

    public boolean due() {
        Instant now = clock.instant();
        if (now.isBefore(dueAt())) {
            return false;
        }
        Instant postponed = parse(settings.get(POSTPONED_UNTIL));
        return postponed == null || !now.isBefore(postponed);
    }

    /** A check found the application up to date. */
    public void recordCheck() {
        settings.set(LAST_CHECK, clock.instant().toString());
        settings.set(POSTPONED_UNTIL, "");
    }

    /** The check could not run; ask again after a day. */
    public void postpone() {
        settings.set(POSTPONED_UNTIL, clock.instant().plus(POSTPONE).toString());
    }

    private static Instant parse(String s) {
        try {
            return s == null || s.isBlank() ? null : Instant.parse(s);
        } catch (DateTimeParseException e) {
            return null;
        }
    }
}
