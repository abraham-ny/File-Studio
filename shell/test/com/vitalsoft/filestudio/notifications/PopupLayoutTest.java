package com.vitalsoft.filestudio.notifications;

import javafx.geometry.Rectangle2D;
import org.junit.jupiter.api.Test;

import static com.vitalsoft.filestudio.notifications.PopupLayout.Corner.*;
import static org.junit.jupiter.api.Assertions.*;

class PopupLayoutTest {
    private final Rectangle2D screen = new Rectangle2D(0, 0, 1920, 1040);

    @Test
    void cornersAndStacking() {
        double[] br = PopupLayout.position(screen, BOTTOM_RIGHT, 380, 100, 0);
        assertArrayEquals(new double[] {1920 - 380 - 14, 1040 - 14 - 100}, br);
        double[] stacked = PopupLayout.position(screen, BOTTOM_RIGHT, 380, 100, 108);
        assertEquals(br[1] - 108, stacked[1]);
        assertArrayEquals(new double[] {14, 14}, PopupLayout.position(screen, TOP_LEFT, 380, 100, 0));
        assertEquals(14 + 108, PopupLayout.position(screen, TOP_RIGHT, 380, 100, 108)[1]);
        assertEquals(14, PopupLayout.position(screen, BOTTOM_LEFT, 380, 100, 0)[0]);
    }

    @Test
    void neverLeavesTheScreen() {
        Rectangle2D small = new Rectangle2D(100, 50, 300, 200);
        double[] p = PopupLayout.position(small, BOTTOM_RIGHT, 380, 100, 500);
        assertTrue(p[0] >= 100 && p[1] >= 50);
        assertTrue(PopupLayout.position(small, TOP_LEFT, 380, 100, 5000)[1] <= 50 + 200 - 100);
    }

    @Test
    void parsingAndSlide() {
        assertEquals(TOP_LEFT, PopupLayout.Corner.parse("top-left"));
        assertEquals(BOTTOM_RIGHT, PopupLayout.Corner.parse("nonsense"));
        assertTrue(PopupLayout.slideStart(screen, BOTTOM_RIGHT, 380, 1500) >= 1920);
        assertTrue(PopupLayout.slideStart(screen, BOTTOM_LEFT, 380, 14) <= -380);
    }
}
