# Packaging and releases (Phase 10)

## What a user gets

| System | File | How it installs | Runtime |
|---|---|---|---|
| Windows x64 | `FileStudio-<v>-windows-x64-setup.exe` (Inno Setup) | Per user, no administrator rights, in `%LOCALAPPDATA%\\Programs\\FileStudio`. Installing again over it upgrades it; a running FileStudio is closed first. Uninstall asks whether to delete `%APPDATA%\\FileStudio` (silent uninstall keeps it) | bundled |
| macOS arm64 | `FileStudio-<v>-macos-arm64.dmg` | Drag to Applications. **Not signed or notarized**: only an ad-hoc signature (no certificate), which Apple Silicon needs to run native code. macOS asks for confirmation the first time (right-click, Open) | bundled |
| Linux x64, arm64 | `.deb`, `.rpm`, `.tar.gz` | `.deb`/`.rpm` install to `/opt/filestudio` and add a menu entry; the `.tar.gz` unpacks anywhere and runs `bin/FileStudio` | bundled |

The runtime is Liberica Full (JDK with JavaFX) 25, assembled by `jlink` through `jpackage` with only the modules the shell, the Java workers and HTTPS need
(`Build.java` `runtimeModules()`, filtered by what the JDK has). It keeps `bin/java` because Java workers (Archive Manager) are started with it.
Intel Macs and Windows on Arm are not built. To add one, add a matrix entry to `release.yml` and make sure Liberica Full exists for it.

## Layout of an installed copy

```
<install>/…/app/            jpackage's folder ($APPDIR): lib/app on Linux, app on Windows, Contents/app in the macOS bundle
    filestudio-shell.jar, runtime jar, gson, sqlite-jdbc   (the only jars on the class path)
    modules/<id>/…          the modules that came with this version (read-only)
    updater/updater         the updater program
```

The native launcher passes `-Dfilestudio.bundledModules=$APPDIR/modules`. The application therefore works from a **writable copy** of the modules in
`<data folder>/modules` (see `ModuleSeeder`), because the install folder is read-only for the person (Program Files, `/opt`) or must not change
(a macOS bundle's signature), while the updater writes module updates next to the shipped files:

- missing module: copied; shipped version newer than the copy: replaced, keeping the updater's `versions/` and `current.json`;
- same version but a different application version (a rebuilt binary): refreshed once per application version;
- the copy is newer (the person updated it): left alone. A crash in the middle of a swap is recovered at the next start.

Development runs (no property) use `out/dist/modules` as before.

## Versions

`BuildInfo.DEVELOPMENT` (for example `3.0.0-phase10`) is what a build from the source tree reports, and needs an entry in `presets/changelog.json`.
A release build, `java -Dfilestudio.release=3.0.0 Build.java installer`, writes the number into the jar. It is refused if
`presets/changelog.json` has no entry for it, so the "what's new" page always exists. jpackage and Inno Setup get the numeric part (`3.0.0`).
**Modules have their own versions** (`module.json`). Change a module's code and you must raise its version: the release tool publishes a module only when
its version is higher than the one in the last `modules.json`, never republishes a version, and warns if the files changed under the same number.

## The release (`.github/workflows/release.yml`)

Trigger: push a tag `v3.0.0` (after adding the changelog entry), or run the workflow by hand with the version.

1. `prepare`: checks the version format, the changelog entry, and that the release does not exist yet.
2. `test`: the CI workflow (`ci.yml`). Linux must pass. Windows and macOS run the same tests but are marked `experimental` (see below).
3. `build` on Linux x64, Windows x64, macOS arm64 and Linux arm64 (the last may fail without stopping the release): `Build.java installer`
   (app image, then the installer) and `Build.java components` (module files + metadata). On Linux x64 it also runs `launcher/linux/test-install.sh`:
   install the `.deb`, start the application, upgrade it with a newer build, uninstall.
4. `publish`: `workers/releasetool` merges everything into one GitHub Release containing the installers, the changed modules' files,
   **`app.json`**, **`modules.json`**, `SHA256SUMS` and notes taken from the changelog. `modules.json` is merged with the previous release's file, so it
   always lists every current module and unchanged modules keep their old download addresses. Optionally `modules.json` is also published to a separate
   tracking repository (repository variable `TRACKER_REPO`, secret `TRACKER_REPO_TOKEN`).

The update sources are **built into the application** (defaults in `presets/default-settings.json`, no editor in Settings): `app.json` from the latest release of
`abraham-ny/File-Studio`, `modules.json` from the latest release of `abraham-ny/Studio-Module-Updates`, and the marketplace web app address. The release
workflow publishes `modules.json` to the tracking repository using the secret **`TRACKER_REPO_TOKEN`** (a fine-grained token with Contents read/write on that repository
only); without it the workflow ends with a warning and module updates are not visible to installed copies. The workflow also needs "Read and write permissions" for the
`GITHUB_TOKEN` (Settings, Actions, General). Nothing is signed; the updater checks size and SHA-256 only. No rollback exists, by design.

`app.json` lists one file per system: the setup program, the disk image and the `.deb`; the `.rpm` and `.tar.gz` are ordinary downloads. In Settings, Updates,
**Install and restart** runs the Windows setup silently (it closes and restarts FileStudio), opens the `.dmg` on macOS and the package in the desktop's installer on Linux.

## Not verified, in order of risk

- **Windows and macOS packaging has never been run.** The Inno Setup script, the macOS ad-hoc signing and `hdiutil` steps, and `make-icns.sh` are written
  from the documentation. The first release run will probably need a fix there.
- The Windows and macOS test jobs are marked `experimental` because those tests have never been run there; change `experimental` to `false` once they pass.
- The release workflow itself has not run (no repository here); it was only parsed.
- Liberica Full 25 and `setup-java`'s `jdk+fx`: the package could not be downloaded here, so the Linux checks used this machine's JDK 21 with Debian's OpenJFX 11
  (a development fallback in `Build.java`; the bundled image only runs here with `-Djava.library.path` pointing at the JavaFX natives). The real bundle has not been built.
- The `.rpm` and the Linux arm64 build were not built.
- A headless machine without desktop menu folders makes the `.deb`'s post-install fail (`xdg-desktop-menu`); real desktops have them. The test script creates the folder.
- Unsigned: Windows SmartScreen and macOS Gatekeeper will warn. Code signing, notarization, and Linux repositories are on the end-of-phases Todo.

## What was checked on Linux (this machine)

`Build.java package` and `installer` built the image, the `.deb` and the `.tar.gz`. `test-install.sh` passed: install, start under a virtual display (modules copied to the data folder),
upgrade with a newer build (data kept, modules refreshed), uninstall (program removed, data kept). Archive Manager (a Java module) ran under the bundled runtime. `releasetool` is
tested, including that the real updater accepts the `modules.json` and `app.json` it writes.
