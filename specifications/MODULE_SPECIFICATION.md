# Module specification (v1)

Writing a module? Start with [MODULE_SDK.md](MODULE_SDK.md).

Each installed module is a directory holding `module.json` and its executable.

```json
{"schema_version":1,"id":"bulk-renamer","family":"bulk-renamer","name":"Bulk Renamer",
 "version":"1.0.0","description":"Batch rename files.","publisher":"FileStudio",
 "type":"module","edition":"free","executable":"bulk-renamer","protocol":1,
 "presentation":{"mode":"shell-tab","template":"file-processor","category":"file-tools"},
 "capabilities":["file-read","file-rename"],"minimum_shell_version":"3.0.0"}
```

Validation:
- `id`, `family`: `[a-z0-9]+(-[a-z0-9]+)*`. `version`: semantic version.
- `type`: `module` or `service`. `mode`: `shell-tab` or `standalone-window`.
- `executable`: a plain file name inside the module directory; `.exe` is added on Windows. No paths, no arguments.
- `ui` (optional): a plain file name in the module directory holding the dynamic input schema. It is shipped with the worker and read without running it.
- `capabilities` containing `tree-browse` adds a tree explorer; a `completed` summary with `output_file` offers to open it.
- Unknown `schema_version` or `protocol`, or a newer `minimum_shell_version`: listed as incompatible, not run.
- `capabilities` are shown to the user. They are **not** a sandbox: a worker runs with the user's permissions.

The registry (SQLite) records install state, version and enablement. A directory is only used when the registry and a valid descriptor agree.

Descriptors are searched in `modules/` beside the application, or in the folders named by `-Dfilestudio.modules`. `presets/stock-modules.json` lists stock modules, including planned ones; an installed descriptor takes precedence. Rejected modules are listed with the reason under Installed Modules.

Parameters sent in `start.params`, by template:

| Template | Fields |
|---|---|
| `scanner` | `root` |
| `organizer` | `source`, `destination`, `categories` |
| `file-processor` | `inputs` (array), `destination` |
| `archive-manager` | `archive`, `destination` |
| `utility` | none |

All also carry `options`, an object of the visible dynamic controls. A hidden control is absent, so workers supply their own defaults.

## Added in Phase 5

**Launcher.** `"launcher"` in `module.json` is `"native"` (default: `executable` is the worker program) or `"java-jar"` (`executable` is a `.jar` in the module folder, started with the shell's own Java as `java -Xmx512m -Dfile.encoding=UTF-8 -jar <jar>`; no shell is involved; libraries go in the jar's `Class-Path`, usually `lib/`).

**Background modules.** `presentation.mode = "background"` modules are started by the shell for its own features (the directory watcher) and are not listed as tools.

**Common job parameters.** Besides its own parameters the shell passes every worker `ignore` (active Ignore List patterns), `journal_dir` (where undo records go) and `quarantine_dir`. Workers that ignore them are fine; unknown fields are not an error.

**Undo records.** A worker that changes files writes a JSON record `{version, module, created, ops:[{kind, from, to, size}]}` into `journal_dir` and returns its path as `undo_journal` in the summary. Kinds: `move` (put `to` back at `from`), `copy` (remove `to` if its size is unchanged), `dir` (remove an empty folder). Starting the same module with `{"journal": path, "options": {"action": "undo"}}` reverses it; anything changed since is kept and reported. A record is renamed `.undone` after a full undo. A cancelled extraction or rename keeps a record for the part that was done.

**Safe operations.** Go workers share `workers/fsops`: no-replace moves and copies, unique names (`name (2).ext`), a walker that never follows links, the ignore matcher and the journal.

**Platforms and icon (added later).** `"platforms"` (optional list of `windows`, `linux`, `macos`) limits a module to those systems; on others it is skipped without an error. `presentation.icon` (optional) names a built-in icon.
