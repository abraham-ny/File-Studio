package com.vitalsoft.filestudio.tabs;

import com.vitalsoft.filestudio.models.TabState;
import javafx.scene.Node;

/** Contents of one workspace tab. Each instance owns its own state. */
public interface ShellTab {
    String title();

    String icon();

    Node content();

    /** Snapshot used for session restore. */
    TabState state(boolean selected);

    /** True while closing would abandon running work (used from Phase 2). */
    default boolean hasActiveJob() {
        return false;
    }

    /** Stop jobs and release listeners. */
    default void dispose() { }

    /** Called when the tab becomes visible. */
    default void activated() { }
}
