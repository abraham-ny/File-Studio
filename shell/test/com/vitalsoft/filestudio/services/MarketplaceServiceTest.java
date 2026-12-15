package com.vitalsoft.filestudio.services;

import com.vitalsoft.filestudio.application.AppContext;
import com.vitalsoft.filestudio.runtime.ModuleDescriptor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class MarketplaceServiceTest {
    @TempDir Path dir;

    @Test
    void parsingKeepsOnlyWellFormedEntriesAndPackagesThatAreSafe() throws Exception {
        try (MarketFixture fx = new MarketFixture()) {
            var entries = MarketplaceService.parse(fx.catalog());
            assertEquals(List.of("zip-tool", "bad-tool", "risky-tool", "future-tool", "hostile-tool"), entries.stream().map(MarketplaceService.Entry::id).toList());
            var hostile = entries.get(4);
            assertTrue(hostile.packages().isEmpty(), "a package over plain http from elsewhere is dropped");
            assertTrue(entries.get(1).blocked() && entries.get(2).blocked() && !entries.get(0).blocked());
        }
        assertThrows(RuntimeException.class, () -> MarketplaceService.parse("{\"schema_version\":2,\"modules\":[]}"));
        assertThrows(RuntimeException.class, () -> MarketplaceService.parse("not json"));
    }

    @Test
    void refreshKeepsASavedCopyForOffline() throws Exception {
        try (MarketFixture fx = new MarketFixture(); AppContext c = AppContext.open(dir.resolve("data"), List.of(dir.resolve("modules")))) {
            MarketplaceService m = c.marketplace();
            assertTrue(m.configured(), "the address is built in");
            c.settings().set(MarketplaceService.URL_KEY, ""); // the tests never reach the network
            assertFalse(m.configured());
            assertThrows(IOException.class, m::refresh);
            c.settings().set(MarketplaceService.URL_KEY, fx.address());
            assertEquals(5, m.refresh().entries().size());
            assertEquals("Contains malware", m.blockedReason("bad-tool").orElseThrow());
            assertTrue(m.blockedReason("zip-tool").isEmpty());
            c.settings().set(MarketplaceService.URL_KEY, "https://127.0.0.1:1/never");
            assertThrows(IOException.class, m::refresh);
            assertEquals(5, m.known().size(), "a failed refresh keeps what was known");
        }
        try (AppContext c = AppContext.open(dir.resolve("data"), List.of(dir.resolve("modules")))) {
            assertEquals(5, c.marketplace().known().size(), "the saved copy is loaded at start");
        }
    }

    @Test
    void addressesMustBeHttpsOrLoopback() throws Exception {
        try (AppContext c = AppContext.open(dir.resolve("data"), List.of(dir.resolve("modules")))) {
            c.settings().set(MarketplaceService.URL_KEY, "http://example.com/exec");
            IOException e = assertThrows(IOException.class, c.marketplace()::refresh);
            assertTrue(e.getMessage().contains("https"), e.getMessage());
            c.settings().set(MarketplaceService.URL_KEY, "file:///etc/passwd");
            assertThrows(IOException.class, c.marketplace()::refresh);
        }
    }

    @Test
    void problemsExplainWhyAnEntryCannotBeInstalled() throws Exception {
        String updater = System.getProperty("filestudio.test.updater");
        assumeTrue(updater != null);
        System.setProperty("filestudio.updater", updater);
        try (MarketFixture fx = new MarketFixture(); AppContext c = AppContext.open(dir.resolve("data"), List.of(dir.resolve("modules")))) {
            c.settings().set(MarketplaceService.URL_KEY, fx.address());
            MarketplaceService m = c.marketplace();
            var list = m.refresh().entries();
            assertEquals("", m.problem(list.get(0)));
            assertEquals("Banned", m.problem(list.get(1)));
            assertEquals("Marked risky", m.problem(list.get(2)));
            assertEquals("Needs FileStudio 99.0.0", m.problem(list.get(3)));
            assertEquals("Not available for this system", m.problem(list.get(4)));
            assertThrows(IOException.class, () -> m.install(list.get(1)));
        } finally {
            System.clearProperty("filestudio.updater");
        }
    }

    @Test
    void installsRemovesAndReportsTheDownloadOnce() throws Exception {
        String updater = System.getProperty("filestudio.test.updater");
        assumeTrue(updater != null);
        System.setProperty("filestudio.updater", updater);
        try (MarketFixture fx = new MarketFixture(); AppContext c = AppContext.open(dir.resolve("data"), List.of(dir.resolve("modules")))) {
            c.settings().set(MarketplaceService.URL_KEY, fx.address());
            MarketplaceService m = c.marketplace();
            var zip = m.refresh().entries().get(0);
            var r = m.install(zip);
            assertEquals("installed", r.status());
            var scan = ModuleDescriptor.scan(List.of(dir.resolve("modules")));
            assertTrue(scan.problems().isEmpty(), scan.problems().toString());
            assertEquals(List.of("zip-tool"), scan.modules().stream().map(ModuleDescriptor::id).toList());
            long tracked = fx.requests.stream().filter(q -> q.startsWith("action=track&id=zip-tool&client=")).count();
            assertEquals(1, tracked);
            assertTrue(fx.requests.stream().anyMatch(q -> q.contains("client=" + c.settings().get(MarketplaceService.CLIENT_KEY))));
            assertEquals("skipped", m.install(zip).status(), "installing the same version again does nothing");
            assertEquals(1, fx.requests.stream().filter(q -> q.startsWith("action=track")).count(), "no second count");

            m.rate("zip-tool", 4);
            assertTrue(fx.requests.stream().anyMatch(q -> q.startsWith("action=rate&id=zip-tool") && q.endsWith("&stars=4")));
            assertThrows(IOException.class, () -> m.rate("zip-tool", 6));

            assertEquals("removed", m.remove("zip-tool").status());
            assertTrue(ModuleDescriptor.scan(List.of(dir.resolve("modules"))).modules().isEmpty());
            assertFalse(Files.exists(dir.resolve("modules").resolve("zip-tool")));
        } finally {
            System.clearProperty("filestudio.updater");
        }
    }
}
