# FileStudio v3 architecture

## Layers

```
┌──────────────────────── Desktop shell (Java, JavaFX) ───────────────────────┐
│ navigation · tabs · views · settings · themes · notifications               │
│ services: SQLite, settings, presets, recent folders, session                │
├──────────────────── Runtime (Java library, same process) ───────────────────┤
│ module registry · process manager · JSONL protocol · job tracking           │
└───────┬──────────────────────┬───────────────────────────┬──────────────────┘
        │ stdin/stdout JSONL   │                           │ local IPC
   worker processes       worker processes           services (Phase 8)
   (Go by default)        (other languages)
Updater (separate executable, Go; Phase 6) works with the shell closed.
```

Rules:
- The shell never performs a module's file processing.
- The shell depends on descriptors and the protocol, never on a specific worker.
- The runtime has no JavaFX imports, so it can be tested headless or moved out of process later.
- Nothing blocks the JavaFX thread: database writes and OS queries run on background threads.

## Decisions taken

| Area | Choice | Why |
|---|---|---|
| UI | JavaFX, FXML for the window frame, code for dynamic pages | Pages are data-driven |
| Runtime to ship | Liberica **Full** JDK 25 LTS (25.0.5+11, 21 Oct 2026) | LTS, includes JavaFX; 27 is not LTS, and JavaFX 27 development raised its minimum JDK to 25 |
| Compile target | `--release 21`, no JavaFX API newer than 11 | Builds with what could be tested here (see Risks) |
| Build | `java Build.java` | No Maven/Gradle install needed; same command on Windows and Linux |
| Local state | SQLite (sqlite-jdbc), numbered migrations | Spec section 17 |
| Defaults vs. user data | Defaults in `presets/*.json`; the database stores only overrides | New presets never overwrite customisations |
| JSON | Gson | Small, already used by v2 |
| Workers | Go, `context.Context` cancellation | Spec |
| Update integrity (Phase 6) | SHA-256 + size | Integrity only; no code signing. Marketplace signatures (Phase 7) are still open |
| System theme | Small per-OS probe (registry / `defaults` / `gsettings`) | Works without JavaFX 22's preferences API |
| Telemetry | Off by default, no built-in address | Optional and privacy-conscious; see TELEMETRY_SPECIFICATION.md |

## Decisions that need your approval

Each has a recommended default. Nothing built so far locks them in.

- **D1 Java level.** Recommend: raise to `--release 25` once the build is confirmed on Liberica 25. Alternative: stay on 21.
- **D2 Runtime placement (taken as recommended in Phase 2).** A Java library inside the shell process. Alternative: a separate runtime daemon, which only pays off if jobs must survive closing the window.
- **D3 Archive worker language.** Recommend: a **Java** worker that reuses Commons Compress on the bundled runtime. Trade-off: slower start than Go, but keeps 7z and the other formats v2 had; Go's standard library has no 7z or xz.
- **D4 v2 extras.** Recommend: keep disk tools as a Windows-only module with confirmations and without "format"; move the upscaler and repo finder to optional, non-stock modules. Alternative: drop any of them.
- **D5 Licensing.** Recommend: shell, runtime and free modules stay Apache-2.0; premium modules live in a separate repository.

Note: an earlier "FileOps" Qt Quick/C++ project also targets FileStudio v3. This remake follows the JavaFX instructions; its Bulk Renamer is a useful behaviour reference for Phase 4.

## Directory structure

```
FileStudio-v3/
  Build.java            build, test, run, package
  presets/              shipped defaults (JSON)
  shell/                com.vitalsoft.filestudio.{application,navigation,tabs,views,modules,
                        settings,themes,notifications,services,models}; resources; tests
  runtime/              com.vitalsoft.filestudio.runtime: descriptors, protocol, jobs, UI schema.
                        No JavaFX or shell imports (compiled on its own).
  workers/              one Go module: sdk/, demo-worker/ (development only), directory-tree-cloner/
  specifications/
  -- added when their phase starts --
  updater/ (P6)  marketplace/ (P7)  services/ notification-hosts/ (P8)  launcher/ release/ (P10)
```

## Data

Data directory: `%APPDATA%\FileStudio` (Windows), `~/Library/Application Support/FileStudio` (macOS), `$XDG_DATA_HOME/filestudio` (Linux). `FILESTUDIO_HOME` overrides it.

Schema 1: `settings`, `recent_dirs`, `open_tabs`, `schema_version`. Schema 2: `modules`, `module_settings`, `jobs`, `job_events`. Later migrations add `components`, `update_history`, `repositories`, `services`.

## Migration plan

| Phase | Delivers | Exit test |
|---|---|---|
| 0 | These documents | Reviewed |
| 1 | Shell | Launches, navigates, persists, themes |
| 2 | Runtime, protocol, Go test worker | Launch, progress, cancel, forced kill, crash all handled |
| 3 | Templates and dynamic controls | Demo worker renders dropdown, toggle, text |
| 4 | Directory Tree Cloner (it only reads user files, so it is the safest proof) | Full loop with job history |
| 5 | Bulk Renamer, Organizer, Duplicate Finder, Archive Manager, approved extras | Per-module tests incl. conflict and traversal cases |
| 6-10 | Updater, marketplace, services, telemetry, packaging | Per spec |

## Status

Phases 0 to 10 are implemented and tested as described in README.md, including what has **not** been verified (Windows, macOS, a real desktop,
GitHub Releases, deployed Apps Script). The Windows and macOS parts of Phase 10 are unverified (PACKAGING_SPECIFICATION.md). The items on the end-of-phases Todo (payments, entitlements, trust levels, signing, marketplace dependency resolution,
installing a staged app update) come after it.
