# Update specification (Phase 6b)

Updates are done by a separate program, `updater`, so they work with the FileStudio window closed and a broken
shell cannot stop a fix from being installed. The shell starts it with an argument list (never a shell command) and
reads one JSON document from its output.

## What is and is not protected

Every downloaded file has a published **size and SHA-256** and is rejected if either differs. That catches damaged or
truncated downloads and a release asset that was swapped without updating the metadata. It does **not** prove who
published a file: whoever controls the release repositories (or their GitHub accounts) controls what users get. There is
no code signing. Keep two-factor sign-in on the accounts that own the release repositories.

## Sources

Two repositories as `owner/repo`, built in as the defaults of hidden settings (`abraham-ny/Studio-Module-Updates` for modules, `abraham-ny/File-Studio` for the app). They are not shown or editable in Settings; tests override the keys:

| Setting | Used for | Address fetched |
|---|---|---|
| `updates.modulesRepo` | module updates | `https://github.com/<owner>/<repo>/releases/latest/download/modules.json` |
| `updates.appRepo` | full application updates | `https://github.com/<owner>/<repo>/releases/latest/download/app.json` |

A full URL or a local file path can be given instead (mirrors, tests). Plain `http` is accepted only for localhost.

## Publishing module updates

1. Build the module for each platform and attach the files to a release in the module's own repository.
2. In the tracker repository, publish a **new release** whose asset is `modules.json`. The updater only reads the
   latest release, so each release lists everything that is currently current.

```json
{
  "schema_version": 2,
  "modules": [
    {
      "id": "bulk-renamer",
      "platforms": [
        {
          "os": "windows", "arch": "amd64", "version": "1.2.0",
          "minimum_shell_version": "3.0.0",
          "changelog": "Fixes a crash on long paths.",
          "dependencies": [{"id": "fsops-helper", "minimum_version": "1.0.0"}],
          "files": [
            {"path": "module.json", "url": "https://github.com/me/bulk-renamer/releases/download/v1.2.0-win/module.json", "size": 812, "sha256": "..."},
            {"path": "bulk-renamer.exe", "url": "https://github.com/me/bulk-renamer/releases/download/v1.2.0-win/bulk-renamer.exe", "size": 5123456, "sha256": "..."}
          ]
        },
        {"os": "linux", "arch": "amd64", "version": "1.1.0", "files": ["..."]}
      ]
    }
  ]
}
```

Rules the updater enforces:

- `os` is `windows`, `linux` or `macos` (`darwin` is accepted for `macos`); `arch` is `amd64`, `arm64` or `any`.
- **Each platform has its own version.** A Windows fix can be published while Linux stays on its older build; a module
  with no entry for the user's system is simply not offered.
- `version` is `x.y.z`. A build is offered only if it is **newer** than what is installed; there are no downgrades.
- `files` must include `module.json`; the `id` and `version` inside it must match the entry, and its `executable` must be among the
  files (a `.exe` suffix is accepted). Paths are relative, at most three segments, with no `..`, drive letters or backslashes.
- At most 200 files, 512 MB per file, 1 GB per build.
- `minimum_shell_version` newer than the installed application hides the build until the application is updated.
- Dependencies are installed first and must meet `minimum_version`; if they cannot, the module is skipped and says why.

Installation: files are downloaded one by one into a staging folder (size and hash checked as they stream in), the
module is validated, moved to `<modules>/<id>/versions/<version>/`, and `current.json` is switched atomically. Only the
newest version is kept; older version folders are deleted. The files the application shipped with are never modified.
The shell uses the pointer only when its version is newer than the shipped files, so a full application update (which
ships newer modules) automatically supersedes older module updates, and the leftovers are cleaned up. Updated modules
load after a restart. Installing an update updates only modules that are already installed; a new module is installed
only when it is named.

## Publishing application updates

In the app repository, publish a release with an `app.json` asset:

```json
{
  "schema_version": 2,
  "version": "3.1.0",
  "changelog": "What changed.",
  "platforms": [
    {"os": "windows", "arch": "amd64", "name": "FileStudio-3.1.0-setup.exe",
     "url": "https://github.com/me/File-Studio/releases/download/v3.1.0/FileStudio-3.1.0-setup.exe", "size": 123456789, "sha256": "..."}
  ]
}
```

A full application update replaces everything, modules included. The updater downloads and verifies the package into its
`staged/app/<version>/` folder and records it in `pending.json`. **Applying it is not built yet** (it needs the
installer/launcher of Phase 10): the shell tells the user where the file is and to close FileStudio and run it.

## Forced three-month check

`ExpiryPolicy` stores the installed version and time (`app.installedAt`, reset whenever the version changes) and the
time of the last successful forced check. A check is due three calendar months after the later of the two. When it is due
(at start, or whenever the window is brought forward, including from the tray) a window that cannot be closed or bypassed
runs the app check:

- no update: the check is recorded, the window closes, the next one is due in three months;
- update available: the only choices are *Download update* and *Quit FileStudio*, and it stays due on every start;
- check could not run (offline, no app repository set): *Try again*, or *Try later*, which asks again after one day. This
  keeps a trip without network from locking the application, at the cost that someone can keep postponing while offline.
  It can be removed if you want a hard lock.

This is a speed bump for honest users, not a security control: it relies on the local clock and settings.

## Commands

`updater check|apply|app-check|app-download|history --root DIR --modules-dir DIR --modules SOURCE --app SOURCE --shell-version X [--os --arch --only a,b]`.
Output is JSON. `apply` and `app-download` hold `updater.lock`; history is `update-history.jsonl`.
There is deliberately **no rollback** command.

## Not verified

Tested against local files and a local HTTP server only. Not run against real GitHub releases, on Windows or macOS
(only cross-compiled and vetted), and the staged application package is not installed by anything yet.
