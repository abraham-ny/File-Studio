# FileStudio v2 feature inventory

Source: github.com/abraham-ny/File-Studio, commit af7213d (30 Sep 2025). Read statically; v2 was **not built or run** (it needs Java 8 and is Windows-oriented), so behaviour below is what the code says.

## What v2 is

NetBeans/Ant, Java 8, JavaFX. Packages `filestudio` and `filestudio.modules`, about 30 classes. Two UIs: a classic undecorated window (`FXMLDocument.fxml`) and a "Metro" tabbed window (`MetroPanel.fxml`), plus `Splash`, `StartupDialog`, `SettingsUI`.

At HEAD the app starts on the splash screen, shows "Setup complete!", and no code path then opens either main window.

## Inventory

| Existing feature | Current implementation | v3 owner | Reuse / rewrite | Status |
|---|---|---|---|---|
| Bulk rename (replace text, include folders, size/date filters, common-word guess, parent-folder name) | `BulkRenamerController`, `FileRenamer`, `WordPredictor` | `workers/bulk-renamer` (Go) | Rewrite; keep every option | Not started (Phase 4/5) |
| Organize by type (audio, video, picture, document, app, archive) | `Organizer`, `OrganizerController` | `workers/file-organizer` (Go) | Rewrite; extensions carried into `default-organizer-rules.json` | Rules carried over |
| Organizer destination folders | `UserSettings` (java.util.prefs), `SettingsUI` | Shell settings | Rewrite | Settings UI built (Phase 1) |
| Ignore list / Watch list | `AddListController`, `fs-ignore-list.json`, `fs-watch-list.json` | Organizer exclusions; watch list needs a service | Rewrite. Lists are edited but never consulted in v2 | Exclusions setting built |
| Duplicate finder (SHA-512, eco mode, auto select, auto delete, select/clear) | `Finder`, `DuplicateFinderController` | `workers/duplicate-finder` (Go) | Rewrite; add size pre-filter | Not started |
| Compress to zip, tar, 7z, gz, rar, tar.{gz,bz2,xz,sz,deflate} | `ArchiveExtractor` over Commons Compress | `workers/archive-manager` | Reuse the **library**, not the wrapper (see ARCHITECTURE, decision D3) | Not started |
| Extract archive | `ArchiveExtractor.unarchive`, `ArchiverController` | same | Same | Not started |
| Directory tree snapshot and browser | `DirTreesController`, `DirNode`, `DirectorySnapshot`, `SnapshotBuilder` | `workers/directory-tree-cloner` (Go) + shell tree browser | Rewritten; the browser also opens v2 `{name,isDir,children}` files | **Built (Phase 4)** |
| Recent workspaces | `JsonHandler`, `~/fs-workspaces.json` | Shell | Rewrite | Built (Phase 1); v2 file not imported |
| Drag and drop a folder | `MetroPanelController`, `StartupDialogController` | Shell | Rewrite | Built |
| Detachable tabs | `MetroPanelController.detachTab` | Shell | Rewrite | Not built; planned with `standalone-window` (Phase 3) |
| Light/dark theme | JMetro + two CSS files, restart required | Shell theme system | Rewrite, live switching | Built |
| Startup dialog ("open with folder") | `StartupDialog` | Shell startup setting | Rewrite | Replaced by Home + "restore tabs" |
| Disk list with free space | `DiskInfo`, `DiskItemController` | Home dashboard | Rewrite | Built (read-only) |
| Disk actions: open, rename, eject, format, chkdsk, defrag, compact | `FXMLDocumentController.processDisk` (Windows commands) | `workers/disk-tools`, Windows only | Approved (D4): Windows only. Built: list drives, check, analyze, optimize, repair, rename. Left out on purpose: format, eject, compact (v2 ran compact by accident). **Windows code never run** | Built, Windows part untested |
| Image upscale 2x, "Launch Upscaler" | imgscalr; `OpenUpscaler.exe` (not in repo) | Marketplace module later (D4) | Not built here | Deferred |
| File multiplier (N copies of a file) | `FileMultiplier` (classic-UI fields, no handler) | Utility module | Rewrite, small | Not started |
| Repo finder | `RepoFinderController` stub, no FXML content | `workers/repo-finder` | Approved (D4). The v2 stub had no content, so this is a new design: finds Git / Mercurial / Subversion repositories | Built |
| OneDrive / Dropbox / Google Drive tiles | Loading-spinner placeholder only | None | Nothing to migrate | n/a |
| Update check | GitHub latest-release call | Updater (Phase 6) | Rewrite | Setting only |
| Share, feedback (mailto), donate (PayPal), help, source link | `FXMLDocumentController`, `MetroPanelController` | Shell About page | Rewrite | Not built |
| Logging to `~/fs-logs.txt` | `FLogger` | Shell logging | Rewrite | Built (rotating log) |
| Context-menu integration with the OS | Not present (only a Javadoc comment about command-line args) | New work if wanted | n/a | n/a |
| Custom file picker | Not present; JavaFX choosers are used | n/a | n/a | n/a |

## Defects not to carry forward

**Data loss or damage (avoid running v2 on real data):**

1. Duplicate finder "Auto Delete" deletes every file in a duplicate group, including the original.
2. Disk menu "Scan For Errors" has no `break` and falls through to "Compress", running `compact` over the drive.
3. Duplicate "Delete Selected" can include group header rows, whose value is a bare file name resolved against the working directory.
4. Duplicate selection is computed once after the scan, so unticking a box afterwards does not remove that file from the delete list.
5. Renamer applies a regex to the **full path**, not the name, and ignores `renameTo` results.
6. Organizer uses `File.renameTo` unchecked; on Linux/macOS it can silently replace an existing file.
7. Extraction (`xTractZip`) logs a path-traversal entry and then writes it anyway; it also ignores the chosen destination.

**Privacy:**

8. Every launch writes an index of the whole home directory, with user name, computer name and local IP, to `~/tres/fs-init.json`. You may want to delete that file.

**Functional:**

9. Command injection risk: disk label and paths are passed through `cmd /c`.
10. Reading recent folders throws when `~/fs-workspaces.json` does not exist yet.
11. Update check calls `getAsJsonObject(responseText)` on an empty object, so it cannot return a tag.
12. Settings saves the Apps folder as the Pictures folder.
13. "Media Upscale" tab loads `modules/Upscaler.fxml`, which does not exist.
14. Compression errors are swallowed; extraction reports "Done!" before it has run.
15. Tree snapshot files treat empty folders as files (and v2 reads `children`, not `isDir`).
16. Paths are built with `\` throughout.

## Dependencies and licences

| Jar in `lib/` | Used by v2 | Licence | v3 |
|---|---|---|---|
| commons-compress 1.25.0 | yes | Apache-2.0 | Keep, upgrade to 1.26+ (CVE-2024-25710, CVE-2024-26308) |
| xz 1.10 | via Commons Compress | 0BSD | Keep with archive worker |
| zstd-jni 1.5.6-4 | via Commons Compress (optional) | BSD-2-Clause | Keep with archive worker |
| gson 2.8.6 | yes | Apache-2.0 | Keep, newer version |
| jmetro 8.6.14 | yes | BSD-3-Clause (upstream; not stated in jar) | Drop (own CSS) |
| jfoenix 8.0.10 | yes (snackbar) | Apache-2.0 (upstream) | Drop |
| imgscalr 4.2 | yes (upscale) | Apache-2.0 (upstream) | Only if upscaler is kept |
| json-path 2.5.0, json-smart 2.3 | not imported | Apache-2.0 | Drop |
| **json.jar** | not imported | **JetBrains IDE plugin classes** (`com.jetbrains.jsonSchema`, `com.intellij.json`) | **Remove from the v2 repo.** It is not `org.json` |

TestNG is used by tests. The tests depend on absolute `C:\Users\Admin\...` paths. Project licence: Apache-2.0.

Image assets (cloud-provider logos, icons of unknown origin) are not copied into v3.

- Background mode (tray, start at login) and the Home storage chart: see BACKGROUND_SPECIFICATION.md.
- FileShare: see FILESHARE_SPECIFICATION.md.
- Updater: see UPDATE_SPECIFICATION.md.
