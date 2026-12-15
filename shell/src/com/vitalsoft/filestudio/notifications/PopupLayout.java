package com.vitalsoft.filestudio.notifications;

import javafx.geometry.Rectangle2D;

/** Where popups go. Pure geometry, so it can be tested without a screen. */
public final class PopupLayout {
    public static final double MARGIN = 14;
    public static final double GAP = 8;

    private PopupLayout() { }

    public enum Corner {
        BOTTOM_RIGHT, BOTTOM_LEFT, TOP_RIGHT, TOP_LEFT;

        public static Corner parse(String text) {
            for (Corner c : values()) {
                if (c.name().replace('_', '-').equalsIgnoreCase(text)) {
                    return c;
                }
            }
            return BOTTOM_RIGHT;
        }

        boolean bottom() { return this == BOTTOM_RIGHT || this == BOTTOM_LEFT; }

        boolean right() { return this == BOTTOM_RIGHT || this == TOP_RIGHT; }
    }

    /**
     * The top-left corner for a popup that is {@code width} x {@code height}, with {@code stackedHeight} of other
     * popups already between it and the screen edge. The result never leaves the usable screen area.
     */
    public static double[] position(Rectangle2D screen, Corner corner, double width, double height, double stackedHeight) {
        double x = corner.right() ? screen.getMaxX() - width - MARGIN : screen.getMinX() + MARGIN;
        double y = corner.bottom() ? screen.getMaxY() - MARGIN - stackedHeight - height : screen.getMinY() + MARGIN + stackedHeight;
        x = Math.max(screen.getMinX(), Math.min(x, screen.getMaxX() - width));
        y = Math.max(screen.getMinY(), Math.min(y, screen.getMaxY() - height));
        return new double[] {x, y};
    }

    /** The sliding offset used while a popup enters: it starts off-screen on the side it came from. */
    public static double slideStart(Rectangle2D screen, Corner corner, double width, double target) {
        return corner.right() ? Math.max(target, screen.getMaxX()) : Math.min(target, screen.getMinX() - width);
    }
}
