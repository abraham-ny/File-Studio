package com.vitalsoft.filestudio.views;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class DrivesTest {
    @Test
    void pseudoFileSystemsAreHidden() {
        assertTrue(Pages.isPseudo("devtmpfs"));
        assertTrue(Pages.isPseudo("squashfs"));
        assertFalse(Pages.isPseudo("ext4"));
        assertFalse(Pages.isPseudo("NTFS"));
    }
}
