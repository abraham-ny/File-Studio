package com.vitalsoft.filestudio.application;

import javafx.application.Application;

/** Plain entry point so the app also starts from the class path. */
public final class Launcher {
    private Launcher() { }

    public static void main(String[] args) {
        Application.launch(FileStudioApp.class, args);
    }
}
