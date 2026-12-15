package com.vitalsoft.filestudio.views;

import com.vitalsoft.filestudio.models.ModuleInfo;
import com.vitalsoft.filestudio.models.TabState;
import com.vitalsoft.filestudio.modules.ModuleTab;
import com.vitalsoft.filestudio.services.SettingsService;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.TextField;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;

import java.util.function.Consumer;

/** Stand-in for a module until its worker exists. Each tab keeps its own folder. */
public final class ModulePlaceholderTab implements ModuleTab {
    private final ModuleInfo module;
    private final TextField folder = new TextField();
    private final Node content;

    public ModulePlaceholderTab(ModuleInfo module, String initialFolder, SettingsService settings,
                                Consumer<String> onFolderChosen) {
        this.module = module;
        folder.setText(initialFolder);
        folder.setPromptText("No folder selected");
        folder.setEditable(false);
        folder.setId("module-folder");
        HBox.setHgrow(folder, Priority.ALWAYS);
        Button choose = new Button("Choose folder…");
        choose.setOnAction(e -> Pickers.folder(choose.getScene().getWindow(), "Folder for " + module.name(),
                folder.getText(), settings).ifPresent(path -> {
            folder.setText(path);
            onFolderChosen.accept(path);
        }));
        HBox row = new HBox(folder, choose);
        row.getStyleClass().add("row");
        row.setAlignment(Pos.CENTER_LEFT);
        content = Ui.page(module.name(), module.description(),
                Ui.card(Ui.label("Working folder", "card-title"), row),
                Ui.card(Ui.label("Not available yet", "card-title"),
                        Ui.label("This module is planned for Phase " + module.plannedPhase()
                                + ". It will run as a separate worker using the \"" + module.template()
                                + "\" template. Nothing here reads or changes your files.", "muted")));
    }

    @Override
    public String folder() {
        return folder.getText();
    }

    @Override
    public String title() {
        String path = folder.getText();
        if (path.isBlank()) {
            return module.name();
        }
        java.nio.file.Path name = java.nio.file.Path.of(path).getFileName();
        return module.name() + " – " + (name == null ? path : name);
    }

    @Override
    public String icon() { return module.icon(); }

    @Override
    public Node content() { return content; }

    @Override
    public TabState state(boolean selected) {
        return new TabState("module", module.id(), folder.getText(), selected);
    }
}
