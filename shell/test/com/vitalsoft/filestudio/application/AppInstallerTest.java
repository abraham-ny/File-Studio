package com.vitalsoft.filestudio.application;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AppInstallerTest {
    @Test
    void eachSystemGetsAnArgumentListAndNothingElse() {
        Path exe = Path.of("/tmp/x y/FileStudio-3.0.0-windows-x64-setup.exe");
        assertEquals(List.of(exe.toString(), "/SILENT", "/SUPPRESSMSGBOXES", "/CLOSEAPPLICATIONS", "/NORESTART"),
                AppInstaller.plan("Windows 11", exe));
        Path dmg = Path.of("/tmp/FileStudio-3.0.0-macos-arm64.dmg");
        assertEquals(List.of("open", dmg.toString()), AppInstaller.plan("Mac OS X", dmg));
        Path deb = Path.of("/tmp/a; rm -rf ~/FileStudio-3.0.0-linux-amd64.deb");
        assertEquals(List.of("xdg-open", deb.toString()), AppInstaller.plan("Linux", deb), "the name is one argument, never parsed");
    }

    @Test
    void otherFilesAreNotInstalledFromHere() {
        assertNull(AppInstaller.plan("Linux", Path.of("/tmp/FileStudio.tar.gz")));
        assertNull(AppInstaller.plan("Windows 11", Path.of("C:/x/FileStudio.dmg")));
        assertNull(AppInstaller.plan("Mac OS X", Path.of("/tmp/setup.exe")));
        assertNull(AppInstaller.plan("Linux", Path.of("/tmp/script.sh")));
    }
}
