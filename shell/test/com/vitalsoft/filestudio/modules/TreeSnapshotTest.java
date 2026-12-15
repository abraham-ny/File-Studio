package com.vitalsoft.filestudio.modules;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.StringReader;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class TreeSnapshotTest {
    private static TreeSnapshot read(String json) throws IOException {
        return TreeSnapshot.read(new StringReader(json));
    }

    @Test
    void readsVersion3AndVersion2() throws IOException {
        TreeSnapshot v3 = read("{\"name\":\"r\",\"type\":\"directory\",\"format_version\":1,\"children\":["
                + "{\"name\":\"e\",\"type\":\"directory\",\"children\":[]},"
                + "{\"name\":\"f\",\"type\":\"file\",\"size\":7,\"unknown\":{\"x\":[1]}}]}");
        assertEquals(2, v3.directories());
        assertEquals(1, v3.files());
        assertTrue(v3.root().children().get(0).isDirectory());
        assertEquals("r/f", v3.root().children().get(1).path());
        TreeSnapshot v2 = read("{\"name\":\"r\",\"isDir\":true,\"children\":["
                + "{\"name\":\"d\",\"isDir\":false,\"children\":[{\"name\":\"f\",\"isDir\":false,\"children\":[]}]}]}");
        assertTrue(v2.root().children().get(0).isDirectory());
        assertEquals(1, v2.files());
        assertEquals(List.of("f"), v2.search("F", 10).stream().map(TreeSnapshot.Node::name).toList());
    }

    @Test
    void rejectsBadInput() {
        for (String bad : new String[] {"", "[]", "{}", "{\"name\":\"a\",\"type\":\"file\"}", "{\"name\":",
                "{\"name\":\"a\",\"type\":\"directory\",\"children\":[1]}",
                "{\"name\":\"a\",\"children\":[".repeat(5000)}) {
            assertThrows(IOException.class, () -> read(bad));
        }
    }

    @Test
    void csvIsQuotedAndSafeForSpreadsheets() {
        JsonObject row = JsonParser.parseString("{\"name\":\"=HYPERLINK(\\\"x\\\")\",\"n\":-5}").getAsJsonObject();
        assertEquals("\"name\",\"n\"\r\n\"'=HYPERLINK(\"\"x\"\")\",\"-5\"\r\n",
                Results.csv(List.of("name", "n"), List.of(row)));
    }
}
