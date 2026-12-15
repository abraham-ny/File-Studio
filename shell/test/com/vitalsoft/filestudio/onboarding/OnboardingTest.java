package com.vitalsoft.filestudio.onboarding;

import com.vitalsoft.filestudio.application.FileStudioApp;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.vitalsoft.filestudio.onboarding.Onboarding.Step.*;
import static org.junit.jupiter.api.Assertions.*;

class OnboardingTest {
    @Test
    void versionsAreOrderedSensibly() {
        assertTrue(Versions.compare("3.0.1", "3.0.0") > 0);
        assertTrue(Versions.compare("3.10.0", "3.9.9") > 0, "numbers, not text");
        assertTrue(Versions.compare("3.0.0", "3.0.0-phase5") > 0, "a release is newer than its previews");
        assertTrue(Versions.compare("3.0.0-phase5b", "3.0.0-phase5") > 0);
        assertTrue(Versions.compare("3.0.0-phase10", "3.0.0-phase9") > 0);
        assertEquals(0, Versions.compare("3.0.0", "3.0.0"));
        assertEquals(0, Versions.compare("3.0", "3.0.0"));
        assertTrue(Versions.compare("garbage", "0.0.0") == 0 || Versions.compare("garbage", "0.0.0") < 0);
    }

    private static Changelog log() {
        return Changelog.parse("{\"versions\":["
                + "{\"version\":\"3.0.0-phase5\",\"date\":\"d\",\"title\":\"t\",\"changes\":[{\"type\":\"new\",\"text\":\"a\"}]},"
                + "{\"version\":\"3.0.0-phase5b\",\"changes\":[{\"type\":\"fixed\",\"text\":\"b\"}]},"
                + "{\"version\":\"3.1.0\",\"changes\":[{\"type\":\"new\",\"text\":\"future\"}]}]}");
    }

    @Test
    void changelogIsSortedNewestFirstAndFiltered() {
        Changelog log = log();
        assertEquals(List.of("3.1.0", "3.0.0-phase5b", "3.0.0-phase5"), log.all().stream().map(Changelog.Entry::version).toList());
        assertEquals(List.of("3.0.0-phase5b"), log.since("3.0.0-phase5", "3.0.0-phase5b", 5).stream().map(Changelog.Entry::version).toList(),
                "nothing from a version newer than the running one");
        assertEquals(2, log.since("0.0.0", "3.0.0-phase5b", 5).size());
        assertEquals(1, log.since("0.0.0", "3.0.0-phase5b", 1).size(), "limit");
        assertEquals("", log.all().get(1).date());
    }

    @Test
    void theShippedChangelogLoadsAndCoversTheCurrentVersion() {
        Changelog shipped = Changelog.load();
        assertFalse(shipped.all().isEmpty());
        assertTrue(shipped.all().stream().anyMatch(e -> e.version().equals(FileStudioApp.VERSION)),
                "every release needs a changelog entry: " + FileStudioApp.VERSION);
        shipped.all().forEach(e -> assertFalse(e.changes().isEmpty(), e.version()));
    }

    @Test
    void whatToShowAtStartup() {
        Changelog log = log();
        assertEquals(WIZARD, Onboarding.decide(false, "", "3.0.0-phase5b", log));
        assertEquals(WIZARD, Onboarding.decide(false, "3.0.0-phase5", "3.0.0-phase5b", log), "setup first, whatever was seen");
        assertEquals(WHATS_NEW, Onboarding.decide(true, "3.0.0-phase5", "3.0.0-phase5b", log));
        assertEquals(NONE, Onboarding.decide(true, "3.0.0-phase5b", "3.0.0-phase5b", log), "already seen");
        assertEquals(NONE, Onboarding.decide(true, "3.1.0", "3.0.0-phase5b", log), "a downgrade shows nothing");
        assertEquals(NONE, Onboarding.decide(true, "3.0.0-phase5b", "3.0.1", log), "an update without notes shows nothing");
        assertEquals(WHATS_NEW, Onboarding.decide(true, "", "3.0.0-phase5b", log));
    }

    @Test
    void aDamagedChangelogDoesNotBreakStartup() {
        assertThrows(RuntimeException.class, () -> Changelog.parse("not json"));
        assertTrue(new Changelog(List.of()).all().isEmpty());
    }
}
