package com.vitalsoft.filestudio.services;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class StorageSummaryTest {
    @Test
    void extensionsMapToKinds() {
        assertEquals(FileKinds.VIDEOS, FileKinds.of("MP4"));
        assertEquals(FileKinds.IMAGES, FileKinds.of("jpg"));
        assertEquals(FileKinds.AUDIO, FileKinds.of("flac"));
        assertEquals(FileKinds.DOCUMENTS, FileKinds.of("pdf"));
        assertEquals(FileKinds.ARCHIVES, FileKinds.of("zip"));
        assertEquals(FileKinds.CODE, FileKinds.of("ts"));
        assertEquals(FileKinds.OTHER, FileKinds.of("(none)"));
        assertEquals(FileKinds.OTHER, FileKinds.of("weirdext"));
    }

    @Test
    void summaryBecomesKindsAndTheRemainderIsOther() {
        JsonObject s = JsonParser.parseString("""
                {"total_bytes":1000,"files":5,"by_type":{"mp4":{"size":600,"count":1},"jpg":{"size":100,"count":2},
                 "mkv":{"size":50,"count":1}}}""").getAsJsonObject();
        StorageSummary.Result r = StorageSummary.fromSummary(s, "/home/x", 42);
        assertEquals(650, r.of(FileKinds.VIDEOS));
        assertEquals(100, r.of(FileKinds.IMAGES));
        assertEquals(250, r.of(FileKinds.OTHER), "bytes the type list did not cover");
        assertEquals(1000, r.total());
        assertEquals(FileKinds.VIDEOS, r.largest());
    }

    @Test
    void resultSurvivesStorageAndBadDataIsIgnored() {
        JsonObject s = JsonParser.parseString("{\"total_bytes\":10,\"files\":1,\"by_type\":{\"txt\":{\"size\":10,\"count\":1}}}").getAsJsonObject();
        StorageSummary.Result r = StorageSummary.fromSummary(s, "/h", 7);
        StorageSummary.Result back = StorageSummary.parse(r.toJson().toString());
        assertEquals(r, back);
        assertNull(StorageSummary.parse(""));
        assertNull(StorageSummary.parse("{not json"));
        assertNull(StorageSummary.parse("{\"time\":1}"));
    }
}
