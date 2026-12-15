package com.vitalsoft.filestudio.tabs;

import com.vitalsoft.filestudio.models.TabState;
import com.vitalsoft.filestudio.views.Icons;
import javafx.event.Event;
import javafx.scene.control.ContextMenu;
import javafx.scene.control.MenuItem;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Predicate;

/** Owns the workspace TabPane. */
public final class TabManager {
    private final TabPane pane;
    private final Predicate<ShellTab> confirmAbandonJob;

    public TabManager(TabPane pane, Predicate<ShellTab> confirmAbandonJob) {
        this.pane = pane;
        this.confirmAbandonJob = confirmAbandonJob;
        pane.setTabClosingPolicy(TabPane.TabClosingPolicy.ALL_TABS);
        pane.getSelectionModel().selectedItemProperty().addListener((obs, old, now) -> {
            ShellTab shellTab = shellTab(now);
            if (shellTab != null) {
                shellTab.activated();
            }
        });
    }

    public Tab open(ShellTab shellTab, boolean closable) {
        Tab tab = new Tab(shellTab.title(), shellTab.content());
        tab.setGraphic(Icons.of(shellTab.icon()));
        tab.setUserData(shellTab);
        tab.setClosable(closable);
        tab.setOnCloseRequest((Event e) -> {
            if (!mayClose(shellTab)) {
                e.consume();
            }
        });
        tab.setOnClosed(e -> shellTab.dispose());
        MenuItem close = new MenuItem("Close");
        close.setDisable(!closable);
        close.setOnAction(e -> close(tab));
        MenuItem closeOthers = new MenuItem("Close others");
        closeOthers.setOnAction(e -> closeOthers(tab));
        tab.setContextMenu(new ContextMenu(close, closeOthers));
        pane.getTabs().add(tab);
        pane.getSelectionModel().select(tab);
        return tab;
    }

    /** Selects the first tab matching, returning false if there is none. */
    public boolean selectFirst(Predicate<TabState> match) {
        for (Tab tab : pane.getTabs()) {
            if (match.test(shellTab(tab).state(false))) {
                pane.getSelectionModel().select(tab);
                return true;
            }
        }
        return false;
    }

    public void close(Tab tab) {
        ShellTab shellTab = shellTab(tab);
        if (tab.isClosable() && mayClose(shellTab)) {
            pane.getTabs().remove(tab);
            shellTab.dispose();
        }
    }

    public void closeSelected() {
        Tab tab = pane.getSelectionModel().getSelectedItem();
        if (tab != null) {
            close(tab);
        }
    }

    public void closeOthers(Tab keep) {
        for (Tab tab : new ArrayList<>(pane.getTabs())) {
            if (tab != keep) {
                close(tab);
            }
        }
        pane.getSelectionModel().select(keep);
    }

    public ShellTab selected() {
        return shellTab(pane.getSelectionModel().getSelectedItem());
    }

    public List<TabState> states() {
        List<TabState> states = new ArrayList<>();
        Tab current = pane.getSelectionModel().getSelectedItem();
        for (Tab tab : pane.getTabs()) {
            states.add(shellTab(tab).state(tab == current));
        }
        return states;
    }

    public void onSelectionChanged(Consumer<ShellTab> listener) {
        pane.getSelectionModel().selectedItemProperty()
                .addListener((obs, old, now) -> listener.accept(shellTab(now)));
    }

    private boolean mayClose(ShellTab tab) {
        return !tab.hasActiveJob() || confirmAbandonJob.test(tab);
    }

    private static ShellTab shellTab(Tab tab) {
        return tab == null ? null : (ShellTab) tab.getUserData();
    }
}
