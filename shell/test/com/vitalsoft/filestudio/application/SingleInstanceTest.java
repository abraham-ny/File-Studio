package com.vitalsoft.filestudio.application;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class SingleInstanceTest {
    @TempDir Path dir;

    @Test
    void secondCopyIsRefusedAndCanAskTheFirstToShowItself() throws Exception {
        try (SingleInstance first = SingleInstance.acquire(dir)) {
            assertNotNull(first);
            assertNull(SingleInstance.acquire(dir), "a second copy cannot take the data folder");
            CountDownLatch shown = new CountDownLatch(1);
            first.onShowRequest(dir, shown::countDown);
            SingleInstance.requestShow(dir);
            assertTrue(shown.await(5, TimeUnit.SECONDS), "the first copy was asked to show its window");
            assertFalse(Files.exists(dir.resolve("show.request")), "the request is consumed");
        }
        try (SingleInstance again = SingleInstance.acquire(dir)) {
            assertNotNull(again, "the lock is free after the first copy ends");
        }
    }

    @Test
    void oldRequestsFromBeforeStartAreIgnored() throws Exception {
        Files.writeString(dir.resolve("show.request"), "1");
        try (SingleInstance first = SingleInstance.acquire(dir)) {
            CountDownLatch shown = new CountDownLatch(1);
            first.onShowRequest(dir, shown::countDown);
            assertFalse(shown.await(2, TimeUnit.SECONDS));
        }
    }
}
