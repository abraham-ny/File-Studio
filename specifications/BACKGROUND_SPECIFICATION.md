# Background mode and storage chart

## Background mode
- Settings: `background.enabled` (default true; effective only if a system tray exists), `background.startAtLogin` (default false), `background.noticeShown`.
- `BackgroundMode` adds an AWT tray icon (Open FileStudio, Quit FileStudio) and sets JavaFX implicit exit off. If the tray is unavailable or the icon cannot be added, nothing changes: closing the window quits.
- Closing the window with tray + enabled: window state saved, window hidden, jobs/watcher/cleanup/reminders continue; the first time a notification says FileStudio is still running. No exit confirmation, since nothing stops.
- Quit from the tray ends the process normally (jobs are cancelled by the shell's normal close).
- `--background` (written by start at login) starts without showing the window and without the setup/what's-new dialogs, but only when the tray icon was added; otherwise the window opens.
- A second launch writes `show.request` in the data folder and exits; the first instance polls it (every 0.7 s) and brings its window forward.
- Start at login (`Autostart`): one file, written atomically, removed to undo. Linux `~/.config/autostart/filestudio.desktop`; macOS `~/Library/LaunchAgents/com.vitalsoft.filestudio.plist`; Windows `%APPDATA%\Microsoft\Windows\Start Menu\Programs\Startup\FileStudio.cmd` (a brief console flash is possible). The launcher path comes from `jpackage.app-path` (or `-Dfilestudio.launcher`), must be absolute and free of control characters (and of `" % ^ & | < > !` on Windows). Without a launcher the option is disabled. No shell is run and no registry is touched.
- Not verified: real tray behaviour on any desktop, the Windows and macOS startup files being honoured, jpackage launcher property.

## Storage chart
- `StorageSummary` runs the `storage-analyzer` worker on the home folder with `summary_only` (no result rows; summary has `total_bytes`, `files`, `by_type` = extension → size/count for the top 500 extensions). Bytes outside the listed extensions count as Other.
- Extensions map to Videos, Images, Audio, Documents, Archives, Code, Other (`FileKinds`; `ts` counts as code).
- The first scan happens only when the person presses "Scan my storage". After that it refreshes when the result is older than 7 days, checked hourly while running. The result is kept in the `storage.summary` setting.
- Home shows a donut, a legend (name, size, percent) and quick actions whose first label names the largest kind (Find large videos). Actions open Storage Analyzer / Duplicate Finder on the scanned folder, Cleanup, and File Organizer (Downloads if present).
