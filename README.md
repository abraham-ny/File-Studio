<div align="center">

<img src="launcher/icons/filestudio-1024.png" alt="FileStudio icon" width="96" height="96">

# FileStudio

**A modular desktop file manager: organize, rename, clean up, watch and share your files with small tools that update on their own.**

[![Latest release](https://img.shields.io/github/v/release/abraham-ny/File-Studio?display_name=tag&sort=semver&color=2563eb&logo=github)](https://github.com/abraham-ny/File-Studio/releases/latest)
[![Build](https://github.com/abraham-ny/File-Studio/actions/workflows/ci.yml/badge.svg?branch=v3)](https://github.com/abraham-ny/File-Studio/actions/workflows/ci.yml)
[![License](https://img.shields.io/github/license/abraham-ny/File-Studio?color=3da639)](LICENSE)
[![GitHub downloads](https://img.shields.io/github/downloads/abraham-ny/File-Studio/total?logo=github&color=8957e5)](https://github.com/abraham-ny/File-Studio/releases)
[![SourceForge downloads](https://img.shields.io/sourceforge/dt/filestudio?logo=sourceforge&color=ff6600)](https://sourceforge.net/projects/filestudio/)
[![Stars](https://img.shields.io/github/stars/abraham-ny/File-Studio?logo=github&color=e3b341)](https://github.com/abraham-ny/File-Studio/stargazers)

![Windows](https://img.shields.io/badge/Windows-0078D4?logo=windows&logoColor=white)
![macOS](https://img.shields.io/badge/macOS-000000?logo=apple&logoColor=white)
![Linux](https://img.shields.io/badge/Linux-FCC624?logo=linux&logoColor=black)
![Java 25](https://img.shields.io/badge/Java-25-ED8B00?logo=openjdk&logoColor=white)
![JavaFX](https://img.shields.io/badge/JavaFX-UI-5382A1?logo=openjdk&logoColor=white)
![Go 1.24](https://img.shields.io/badge/Go-1.24-00ADD8?logo=go&logoColor=white)

<br>

[![Download from GitHub](https://img.shields.io/badge/Download-GitHub%20Releases-2ea44f?style=for-the-badge&logo=github&logoColor=white)](https://github.com/abraham-ny/File-Studio/releases/latest)
&nbsp;
<a href="https://sourceforge.net/projects/filestudio/files/"><img alt="Download File-Studio from SourceForge" src="https://a.fsdn.com/con/app/sf-download-button" height="40"></a>
&nbsp;
<a href="https://ko-fi.com/abrahamny"><img alt="Support me on Ko-fi" src="https://ko-fi.com/img/githubbutton_sm.svg" height="40"></a>

<br><br>

<img src="docs/images/dashboard-dark.png" alt="The FileStudio home page in the dark theme" width="640">

<sub>The home page with the dark theme. The screenshot comes from the automated interface tests on Linux and shows sample data.</sub>

</div>

## About

FileStudio is a rewrite of [File-Studio](https://github.com/abraham-ny/File-Studio) as a small desktop shell plus independent modules. Every tool runs as its own program, so one can be updated, disabled or replaced without reinstalling the app, and a tool that fails cannot take the window down with it. Everything works offline; the only things that go online are the update check, the optional marketplace and the optional statistics (off until you tick the box).

**Highlights**

- 🧹 **Clean up and organize:** a File Organizer, a Bulk Renamer, a Duplicate Finder with quarantine instead of deletion, and a Cleanup tool that scans first and asks before it deletes.
- 👀 **Watch what changes:** a Watch List with alerts for large files, sensitive file names and bursts of changes, and an Ignore List that every tool respects.
- 📊 **See where the space goes:** a dashboard with a storage chart, a Storage Analyzer and a Repo Finder.
- 📦 **Archives:** list, test, extract and create zip, tar, tar.gz, tar.bz2, tar.xz and 7z, with protection against unsafe archives.
- 📡 **Share on your network:** FileShare serves chosen folders read-only to other devices on the same network, with a QR code and an access key.
- ↩️ **Undo:** the tools that change files write an undo record, so a job can be reversed from its card or from Activity.
- 🧩 **Modules and a marketplace:** install, update, rate and remove modules from other publishers. Each download is checked against its published SHA-256.
- 🔔 **Tray and notifications:** keeps the Watch List and cleanup schedule running in the system tray, with borderless popup notifications.

## Download

Get the installer for your system from the [latest release](https://github.com/abraham-ny/File-Studio/releases/latest) (also on [SourceForge](https://sourceforge.net/projects/filestudio/files/)). No Java is needed: a runtime is included.

| System | File | Notes |
| --- | --- | --- |
| Windows | `FileStudio-<version>-windows-x64-setup.exe` | Installs for your own account, no administrator needed. |
| macOS (Apple silicon) | `FileStudio-<version>-macos-arm64.dmg` | Not signed or notarized: right-click the app and choose **Open** the first time. |
| Linux | `.deb` (Debian, Ubuntu), `.rpm` (Fedora, openSUSE) or `.tar.gz` | The `.tar.gz` needs no install: unpack it anywhere and run `bin/FileStudio`. |

Releases are not code-signed, so Windows SmartScreen and macOS Gatekeeper will warn you. Each release lists a SHA-256 for every file in `SHA256SUMS`.

## Support the project

FileStudio is free and open source (Apache License 2.0). If it saves you time, you can [buy me a coffee on Ko-fi](https://ko-fi.com/abrahamny). Bug reports and ideas are welcome as [issues](https://github.com/abraham-ny/File-Studio/issues).

## Requirements

- A JDK 21 or newer that includes JavaFX. The release builds use BellSoft Liberica **Full** JDK 25.
- Go 1.24 or newer, to build the workers.

## Build and run

```
java Build.java deps      # once: downloads libraries from Maven Central
java Build.java run
java Build.java run-dev   # also shows the Demo Worker (File Tools)
java Build.java test      # Java and Go tests, including the Java worker's tests
java Build.java package   # native app image in out/package (needs JavaFX jmods)
```

With a JDK that lacks JavaFX, add `-Djavafx.path=DIR` before `Build.java`. On Debian/Ubuntu: `apt install openjfx`, then `-Djavafx.path=/usr/share/java`.

UI tests need a display (`xvfb-run -a` on a headless Linux machine) and are skipped on Linux without one. `-Dfilestudio.screenshots=DIR` saves screenshots.

`deps` downloads the libraries from Maven Central into `lib/` (a failed download is retried a few times). See THIRD_PARTY_LICENSES.md for the libraries and their licences.

## What works

- **Shell:** sidebar, tabs, settings, light/dark/system themes, recent folders, folder drag and drop, tab restore. `Ctrl+O` open folder, `Ctrl+W` close tab, `Ctrl+,` settings. Only one copy can run per data folder.
- **Dashboard (Home):** jobs today and this week, success rate, folders watched, changes / large / sensitive files in the last 24 hours, space in quarantine, a 7-day chart, recent jobs and alerts, and quick actions.
- **Notifications:** borderless, transparent popup windows in a screen corner (position, duration, number on screen, Do not disturb, per-kind switches under Settings, Notifications). They pause when the pointer is over them. Everything is also kept in a history under Activity. Job results, watch alerts and test notifications use them; short form-validation messages stay as in-window toasts.
- **Watch List** (toolbar): watch folders (with or without subfolders), pause them, log created / changed / deleted items, and get a popup for large files, sensitive file names and bursts of changes. Thresholds and the sensitive-name list are editable. Details in specifications/WATCH_SPECIFICATION.md.
- **Ignore List** (toolbar): names and folders that the Watch List and every tool skip, with a box to try a path.
- **Undo:** the Organizer, Bulk Renamer, Duplicate Finder (quarantine) and Archive Manager (extract, create) write an undo record. A job's *Undo* button, or Activity, reverses it. A file changed since is kept, not overwritten.
- **Bulk Renamer:** replace (text or regex), change case, add prefix/suffix, number, remove characters, change extension. Preview by default; conflicts are never overwritten.
- **File Organizer:** sorts files into category folders (rules in Settings, Organizer); move or copy; keeps both on a name clash, or skips.
- **Duplicate Finder:** size, then partial hash, then SHA-256. Reports by default; optionally moves extra copies to quarantine (nothing is deleted).
- **Storage Analyzer:** biggest files, biggest folders and totals by file type.
- **Cleanup:** removes old temporary files, crash reports, thumbnail caches and old logs (`%TEMP%` on Windows, the temporary folder and caches on Linux and macOS). It scans first, deletes only after an explicit confirmation, never follows links and has no undo. A **schedule** (daily, weekly, monthly or every N days) either asks first (default) or cleans the safe categories by itself and then shows a summary notification. The schedule runs while FileStudio is running, which includes the tray (see Background mode). See `specifications/CLEANUP_SPECIFICATION.md`.
- **Background mode:** closing the window can keep FileStudio in the system tray so the Watch List, cleanup schedule and reminders keep working (Settings, General; also a step in the setup wizard). Optional start at login writes one small startup file (Linux autostart entry, macOS launch agent, Windows Startup-folder .cmd) and starts hidden in the tray; turning it off deletes the file. Starting a second copy brings the running window forward.
- **Updater:** a separate program (`workers/updater`, built to `out/dist/updater`). Module updates come from `modules.json` in the latest release of the app repository, next to `app.json` (one entry per module and per platform, each platform with its own version and direct file URLs on GitHub releases); app updates come from `app.json` in the same release. Files are verified by size and SHA-256 (integrity, not authenticity: there is no code signing), installed into a versioned folder behind an atomic pointer, and only the newest version is kept (no rollback). Three months after an install or update FileStudio forces an app update check. Settings, Updates drives it. The sources are built in (both from the latest release of `abraham-ny/File-Studio`) and are not shown or editable in the interface; the settings keys remain only as test overrides. See `specifications/UPDATE_SPECIFICATION.md`.
- **FileShare:** shares folders you choose, read-only, over a small web page for other devices on the same local network (toolbar button or Home). It shows addresses with a QR code and an access key, a best-effort `.local` name (mDNS), and who is downloading. Sharing is off until you start it, requires the key by default, serves only loopback and private-network clients, never serves key/password-like files (`.env`, `id_rsa*`, `*.pem`, `*.key`, ...), skips hidden files and Ignore List matches, refuses links that lead out of a shared folder, forces script-capable pages to download, rate-limits wrong keys, and stops after an hour by default. No uploads, no folder zip, plain HTTP (no encryption) - see `specifications/FILESHARE_SPECIFICATION.md`.
- **Storage chart:** the Home page shows how much space videos, images, audio, documents, archives, code and other files use in your home folder, with quick actions that open the related tools (Find large videos, Clean up leftovers, Organize files, Remove duplicates). The first scan starts only when you press the button (names and sizes only, nothing leaves the computer); it refreshes about weekly while FileStudio runs.
- **Reminders:** by default at most two occasional, low-key notifications a week (free up space, look for duplicates, set up the Watch List, low disk space), each with a button and a "Stop reminders" button; all adjustable or off in Settings. They appear while FileStudio is running (also in the tray) and never contact the internet ("when connected" is a local check).
- **First-time setup and What's new:** a six-step setup on first start (everything optional, defaults are safe) and a change list after an update (`presets/changelog.json`).
- **Repo Finder:** finds Git, Mercurial and Subversion repositories below a folder and shows branch, remote address (credentials removed), last activity and repositories that exist only on this computer. Reads a few small files per repository; never runs git.
- **Disk Tools (Windows only):** lists drives and free space, checks for errors (read only), analyzes fragmentation, optimizes, repairs (`chkdsk /f`) and renames a drive. Changing actions need a confirmation tick. Format, eject and compress-drive are deliberately not included. The module is not offered on other systems. **The Windows part has never been run** (only compiled for Windows and its command and input checks unit-tested); treat it as untested until tried on a real Windows machine.
- **Archive Manager** (Java worker): list, test, extract and create zip, tar, tar.gz, tar.bz2, tar.xz and 7z. Refuses names that leave the destination, never creates links, never overwrites, stops archive bombs.
- **Directory Tree Cloner:** captures a folder to minified JSON and browses saved trees.
- **Runtime:** validated module descriptors, one process per job, JSON Lines protocol, progress, cancel with forced-kill timeout (10 s), job history, enable/disable. Modules can be Go (default) or Java (`"launcher": "java-jar"`).

## Not yet working or not verified

- **Windows:** the installer is built and installs. v3.0.0 crashed on start on a machine where another JavaFX was on the PATH (issue #18); the fix (own JavaFX libraries only) is checked in CI by starting the packaged app, but has not yet been confirmed on that machine. **macOS:** the `.dmg` is built by CI but has never been run. Linux has been run from the installers and from the `.tar.gz`. The popup windows were checked on Linux under Xvfb, which has no compositor, so their transparent corners show as white there; behaviour on real desktops, including whether a popup takes keyboard focus, is unverified.
- The Watch List polls (default every 5 s). A file created and removed between two checks is not seen, and a rename appears as a deletion plus a creation. It runs while FileStudio is running, including in the tray; it stops when you quit.
- Archives: file permissions and owners are not restored. Encrypted entries are reported, not opened. 7z extraction of very large solid archives can need more memory than the 512 MB the worker is given. Non-ASCII file names need a UTF-8 file system encoding on Linux (the shell sets `LC_ALL=C.UTF-8` for the worker when the locale is not UTF-8).
- Archive Manager ships with Apache Commons Compress 1.25.0 in this build (see THIRD_PARTY_LICENSES.md).
- Undo records are written when a job ends (or is cancelled). If a worker is killed or the machine loses power mid-job, the changes made so far have no undo record. Moves never replace an existing file when the file system supports hard links; on file systems without them (FAT, some network shares) a move falls back to a plain rename, which can replace a file that appeared in the meantime.
- The Watch List reads at most 300 000 items per folder (which items are dropped when a folder is larger is not defined). A sub-folder that cannot be read is treated as unchanged rather than deleted. Folders renamed by the Bulk Renamer are renamed after their contents and undone in the opposite order.
- Windows-reserved file names (CON, NUL, names ending in a dot or space, `:`) are refused by the Archive Manager only when it runs on Windows, which has not been tested.
- Updater: tested with local files and a local HTTP server only (not GitHub Releases, Windows or macOS). Shell and runtime updates are only staged; applying them after the shell exits needs the Phase 10 launcher. There is no release-signing tool yet.
- FileShare uses plain HTTP: anyone on the same network who gets the link and key can read the shared folders, and they can see the traffic. Use it on networks you trust. Only checked here with automated tests and local connections; not tried with a real phone, a real router, firewalls (Windows and macOS may ask to allow the app), or the `.local` name on real devices (Android browsers often cannot resolve it). The QR encoder was verified with an independent decoder (OpenCV) for several lengths.
- Background mode needs a system tray. If the desktop has none (some Linux desktops need an extension), closing the window quits as before and start at login is not offered to run hidden. Start at login only works in the installed app (needs the jpackage launcher path). The tray, the autostart files and the second-launch handover are tested only as far as automated tests can go here (file contents, single-instance signalling, wizard and settings); they have not been tried on a real Windows, macOS or tray-enabled Linux desktop.
- Cleanup on Windows and macOS has not been run; the Windows temp folder rules are untested.
- The image upscaler is not part of this build; it is planned as a marketplace module. Third-party modules come from the marketplace (version 1, see below); there is no package signing yet.
- **Services and system notifications (Phase 8):** `ServiceManager` supervises long-running workers (single instance, heartbeat health, bounded restarts, graceful stop, version tracking); the Watch List watcher runs under it. A `notification-host` service shows native notifications (Linux D-Bus tested against a real bus daemon; Windows and macOS written but not run). Settings, Services. See `specifications/SERVICE_SPECIFICATION.md` and `NOTIFICATION_SPECIFICATION.md`.
- **Marketplace (version 1):** `marketplace-backend/` is a Google Apps Script web app (publisher accounts, dashboard with analytics, admin panel with approve/risky/ban/deactivate, public catalog JSON) and the shell has a Marketplace page (grid/list, search, install, remove, rate). See `marketplace-backend/README.md` and `specifications/REPOSITORY_SPECIFICATION.md`. 
- **Packaging and releases (Phase 10):** `java Build.java installer` makes the app image and the installer for the system you run it on (Inno Setup on Windows, `.dmg` on macOS, `.deb`/`.rpm`/`.tar.gz` on Linux), with a bundled Liberica runtime. `.github/workflows/` tests, builds on each system and publishes a GitHub Release with `app.json` and `modules.json`. Only the Linux path has been run; Windows and macOS packaging are written but unverified. See `specifications/PACKAGING_SPECIFICATION.md`.
- **Optional statistics (Phase 9):** off by default; nothing is recorded or sent until you tick Settings, Privacy (the collector address is built in and not editable). Whitelisted, pattern-checked events only; "view what is collected" and "reset ID" in Settings. `telemetry-backend/` is the Apps Script collector with raw and aggregated sheets. See `specifications/TELEMETRY_SPECIFICATION.md`.
- No detachable tabs. English only.
- Workers run with your full user permissions; `capabilities` are informational, not a sandbox.

## Data

Windows `%APPDATA%\FileStudio`, macOS `~/Library/Application Support/FileStudio`, Linux `~/.local/share/filestudio`. Set `FILESTUDIO_HOME` to use another folder. Inside: `filestudio.db`, `journals/` (undo records), `quarantine/` (duplicate copies), `filestudio.lock`.

## Layout

```
Build.java
presets/          stock modules, default settings, organizer rules
shell/            JavaFX application and tests
runtime/          module descriptors, protocol, jobs, UI schema, and tests
workers/          Go: sdk/, fsops/ (shared safe file operations), testutil/, one folder per module
workers-java/     Java workers (archive-manager)
specifications/   architecture, inventory, protocol and specs; MODULE_SDK.md is the guide for module authors
examples/         hello-module: a minimal, complete Go module to copy
```

To add a Go worker: create `workers/<name>/` with `main.go`, `module.json` and optionally `ui.json`; use `sdk.Main`. To add a Java worker: `workers-java/<name>/` with `module.json`, `ui.json`, `src/` and `test/`. The build picks both up.
