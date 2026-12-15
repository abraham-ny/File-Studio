package com.vitalsoft.filestudio.views;

import com.vitalsoft.filestudio.models.TabState;
import com.vitalsoft.filestudio.navigation.Page;
import com.vitalsoft.filestudio.tabs.ShellTab;
import javafx.scene.Node;

/** A tab showing one of the fixed pages. */
public record PageTab(Page page, Node content, Runnable onDispose) implements ShellTab {
    @Override
    public String title() { return page.title(); }

    @Override
    public String icon() { return page.icon(); }

    @Override
    public TabState state(boolean selected) {
        return new TabState("page", page.id(), "", selected);
    }

    @Override
    public void dispose() { onDispose.run(); }
}
