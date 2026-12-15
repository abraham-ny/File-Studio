package com.vitalsoft.filestudio.application;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AppPathsTest {
    @Test
    void perPlatformLocations() {
        assertEquals(Path.of("/o"), AppPaths.dataDir(Map.of("FILESTUDIO_HOME", "/o"), "Linux", "/h"));
        assertEquals(Path.of("/h/.local/share/filestudio"), AppPaths.dataDir(Map.of(), "Linux", "/h"));
        assertEquals(Path.of("/h/.local/share/filestudio"),
                AppPaths.dataDir(Map.of("XDG_DATA_HOME", "relative"), "Linux", "/h"));
        assertEquals(Path.of("/ad", "FileStudio"), AppPaths.dataDir(Map.of("APPDATA", "/ad"), "Windows 11", "/h"));
        assertEquals(Path.of("/h/Library/Application Support/FileStudio"), AppPaths.dataDir(Map.of(), "Mac OS X", "/h"));
    }
}
