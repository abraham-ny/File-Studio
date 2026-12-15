package com.vitalsoft.filestudio.views;

import com.vitalsoft.filestudio.services.SettingsService;
import javafx.stage.DirectoryChooser;
import javafx.stage.Window;

import java.io.File;
import java.util.Optional;

/** Native folder dialog that starts somewhere sensible and never throws on a stale path. */
public final class Pickers {
    private Pickers() { }

    public static Optional<String> folder(Window owner, String title, String current, SettingsService settings) {
        DirectoryChooser chooser = new DirectoryChooser();
        chooser.setTitle(title);
        for (String candidate : new String[] {current, settings.get("general.defaultPickerDir"),
                System.getProperty("user.home")}) {
            if (candidate != null && !candidate.isBlank() && new File(candidate).isDirectory()) {
                chooser.setInitialDirectory(new File(candidate));
                break;
            }
        }
        return Optional.ofNullable(chooser.showDialog(owner)).map(File::getAbsolutePath);
    }
}
