# FileStudio module SDK guide

For developers who build modules (tools that appear as tabs in FileStudio). Everything here describes what the shell does today; things that are not built yet are marked **Not built yet** so you do not plan around them.

A module is a **folder** containing a `module.json`, a program (the *worker*) and optionally a `ui.json`. The shell starts the worker once per job, sends it one `start` message on stdin and reads progress, results and the final outcome from stdout, one JSON object per line. A worker can be written in any language. Go (default, has an SDK) and Java (runs on the shell's own Java) are supported out of the box.

Reference material this guide builds on: [WORKER_PROTOCOL.md](WORKER_PROTOCOL.md), [MODULE_SPECIFICATION.md](MODULE_SPECIFICATION.md), [DYNAMIC_INPUT_SCHEMA.md](DYNAMIC_INPUT_SCHEMA.md), [UI_TEMPLATE_SPECIFICATION.md](UI_TEMPLATE_SPECIFICATION.md).

## 1. Quick start (Go)

A complete working module is in [`examples/hello-module/`](../examples/hello-module). Copy it, then:

1. Edit `module.json` (`id`, `family`, `name`, `publisher`, `executable`). The `id` is permanent.
2. Write your logic in `run`.
3. Build the worker next to `module.json`: `go build -o hello-module .` (on Windows the program must be named `<executable>.exe`).
4. Put your module folder inside a folder the shell searches: `modules/` beside the application (for example `modules/hello-module/module.json`), or any folder named by `-Dfilestudio.modules=<folder>[<path separator><folder>…]`. Each listed folder is searched for sub-folders that contain a `module.json`. Setting the property **replaces** the default `modules/` folder; it does not add to it. Restart FileStudio. A module that is rejected is listed with the reason under **Installed Modules**.

The Go SDK is the package `github.com/abraham-ny/File-Studio/workers/sdk` in this source tree. It is not published as a separate download. Use it through a `replace` directive (as the example's `go.mod` does) or copy the package into your project; it is about 160 lines and has no dependencies.

```go
func run(ctx context.Context, report *sdk.Reporter, params json.RawMessage) (map[string]any, error)
func main() { sdk.Main("your-module-id", "1.0.0", run) }
```

- `report.Progress(percent, text)` – 0–100, or a negative number for "unknown".
- `report.Message(text)` – status line. `report.Warning(text)` – listed under warnings.
- `report.Item(map)` – one row in the results table.
- `report.FileError(path, code, text)` – a problem with one file; the job carries on.
- Return a summary map for success, `ctx.Err()` when cancelled, or any other error to fail the job.

The SDK adds the `ready`, `started`, `heartbeat` and terminal messages, handles cancel, and treats a closed stdin as cancel.

## 2. `module.json`

```json
{"schema_version":1,"id":"repo-finder","family":"repo-finder","name":"Repo Finder",
 "version":"1.0.0","description":"One sentence for the module list.","publisher":"Your Name",
 "type":"module","edition":"free","executable":"repo-finder","protocol":1,
 "launcher":"native","platforms":["windows","linux","macos"],
 "presentation":{"mode":"shell-tab","template":"scanner","category":"scan","icon":"repo"},
 "capabilities":["file-read"],"minimum_shell_version":"3.0.0","ui":"ui.json"}
```

| Field | Rules |
|---|---|
| `schema_version`, `protocol` | Both `1`. Anything else is rejected. |
| `id`, `family` | Lower-case letters, digits and single hyphens (`[a-z0-9]+(-[a-z0-9]+)*`). `id` must be unique on the computer; two modules with the same `id` are not both loaded. |
| `version` | `x.y.z` (numbers only, no suffixes). |
| `type` | `module` (services are not supported yet). |
| `executable` | A plain file name in the module folder: no path, no arguments. Native workers get `.exe` added on Windows, so name the file `<executable>.exe` there. |
| `launcher` | Optional. `native` (default) runs the executable. `java-jar` runs `java -Xmx512m -Dfile.encoding=UTF-8 -jar <executable>` with the shell's own Java; the executable must end in `.jar`. No shell is involved in either case. |
| `platforms` | Optional list of `windows`, `linux`, `macos`. Missing or empty means every system. On other systems the module is skipped silently, not reported as an error. |
| `presentation.mode` | `shell-tab` (a tab in the shell) or `standalone-window`. `background` is reserved for the shell's own features (the directory watcher) and is not listed as a tool. |
| `presentation.template` | One of `file-processor`, `organizer`, `scanner`, `archive-manager`, `utility` (section 4). |
| `presentation.category` | Free text used to group modules, for example `scan`, `file-tools`. |
| `presentation.icon` | Optional name of a built-in icon: `rename`, `organize`, `tree`, `duplicate`, `archive`, `repo`, `disk`, `modules`, `file`, `folder`. Anything else shows the default. Modules cannot supply their own icon files yet. |
| `capabilities` | Informational words shown to the user (`file-read`, `file-write`, …). **They are not a sandbox.** A worker runs with the full permissions of the user. `tree-browse` is the one with an effect: it adds a tree explorer to the tab. |
| `minimum_shell_version` | `x.y.z`. A module needing a newer shell than the running one is rejected. The current shell is `3.0.0`. |
| `ui` | Optional file name of the input schema (section 5), shipped inside the folder. |

Unknown extra fields are ignored, so a module can carry its own metadata.

## 3. The protocol in short

Full text: [WORKER_PROTOCOL.md](WORKER_PROTOCOL.md). Use it if you write a worker without the Go SDK.

- UTF-8 JSON Lines, one object per line, each at most 1 MiB. **stdout is for protocol messages only**; write logs to stderr. Every message has `"protocol":1` and a `type`; job messages also carry `job_id`.
- A worker process handles **one job** and exits. The shell passes no command-line arguments.
- Worker → shell, in order: `ready` (`module_id`, `version`) first; then after `start` arrives: `started`, any number of `progress` (`percent`, `message`), `message`, `warning`, `item` (`data` object), `error` (`message`, `code`, optional `path`, `fatal`), `heartbeat` (every 5 s while running), and exactly one terminal message: `completed` (`summary` object), `cancelled`, or `error` with `fatal: true`.
- Shell → worker: `start` (`job_id`, `params`) once, and `cancel` (`job_id`). **A closed stdin means cancel** (the shell closed or crashed). Do not exit on end-of-input before you have read the `start` line, and keep reading after it.
- If you do not stop within 10 seconds of `cancel`, the shell kills the process and marks the job cancelled and "forced". Stop cleanly: remove partial files, then send `cancelled`.
- Never send `completed` for work that was interrupted or only partly done. Exiting without a terminal message, or with a non-zero code after `completed`, is a failed job.
- Validate `params` yourself. The shell checks the form, but a worker must never assume its input is sane.

Try a worker by hand (keep stdin open after the `start` line, otherwise the end of input cancels the job):

```
(printf '{"protocol":1,"type":"start","job_id":"1","params":{"root":"/tmp","options":{}}}\n'; sleep 5) | ./hello-module
```

## 4. Parameters the shell sends (`start.params`)

By template:

| Template | Fields |
|---|---|
| `scanner` | `root` (absolute folder) |
| `organizer` | `source`, `destination`, `categories` |
| `file-processor` | `inputs` (array of absolute paths), `destination` |
| `archive-manager` | `archive`, `destination` |
| `utility` | none |

Every job also gets:

- `options` – an object with one value per **visible** control from your `ui.json` (hidden controls are absent; supply your own defaults).
- `ignore` – array of the user's active Ignore List patterns (`*.tmp`, `node_modules`, `/abs/path/*`, …). Honour them when you walk folders. `workers/fsops` has the matcher (Go); `IgnoreMatcher.java` in the shell mirrors it. A worker that ignores them is allowed but surprises users.
- `journal_dir` – folder for undo records (section 7).
- `quarantine_dir` – folder where a worker may move files it wants to keep recoverable instead of deleting them.

Unknown fields are never an error, in either direction.

## 5. Input form (`ui.json`)

Data only – no scripts, markup or expressions. Control types: `dropdown`, `checkbox`, `toggle`, `text`, `number`, `radio`, `multiselect`, `slider`, `file-types`, `directory`, `label`, `separator`.

```json
{"schema_version":1,"controls":[
 {"id":"max_depth","type":"number","label":"Search depth","default":6,"min":1,"max":30},
 {"id":"action","type":"dropdown","label":"What to do","default":"list",
  "options":[{"value":"list","label":"List"},{"value":"label","label":"Rename"}]},
 {"id":"name","type":"text","label":"New name","maxLength":32,
  "visible_when":{"control":"action","equals":"label"}}]}
```

- Fields: `id` (unique), `type`, `label`, `default`, `options` (`value` + `label`), `min`, `max`, `maxLength`, `required` (text, directory), `visible_when`, `default_from`.
- `visible_when` supports one `{control, equals}` test against an **earlier** control. Nothing more complex.
- `default_from` may name only `files.includeHidden` or `files.followSymlinks`.
- Limits: 100 controls, 200 options per control, unique ids. Text is never interpreted as markup.
- The shell validates values and so must you. Saved values are discarded when `schema_version` changes.

## 6. Results

- **Items** become table rows. The columns are the keys of the **first** item (up to 12), so give every item the same keys. In Go, `map[string]any` is written with its keys in alphabetical order, so the columns appear alphabetically (the Repo Finder shows `branch`, `last_activity`, `name`, `note`, `path`, …); pass a struct with `json` tags to `report.Item` if you want a chosen column order. The shell does not reorder or hide columns yet. Rows beyond 20,000 are dropped and the user is told. Items are exported as CSV by the user.
- **Summary** (the object in `completed`) is shown as `key: value` lines; underscores become spaces, and the first four plain values appear in the completion notification. Use short numbers and text, not nested objects.
- Special summary keys: `undo_journal` (path of an undo record; adds an **Undo** button), `output_file` (with `tree-browse`: offers to open the result), and keys ending in `_file` are not shown in notifications.
- `warning` messages and non-fatal `error` messages are listed separately. Use `FileError` for a single unreadable file rather than failing the job.
- `notice` (a sentence in the summary) replaces the value list in the completion notification and is shown first in the results panel, for example `"Freed 1.2 GB by removing 3420 files."`. Keep it short and true.
- The shell raises a notification on completion or failure for you. Do not try to open windows or notifications yourself.

## 7. Undo records

If your worker changes or moves files, write an undo record so the user can reverse the job. Go workers use `workers/fsops` (`WriteJournal`, `Undo`, `TryUndo`); other languages write the same JSON into `journal_dir`:

```json
{"version":1,"module":"your-id","created":"2026-12-10T10:00:00Z",
 "ops":[{"kind":"move","from":"/a/old.txt","to":"/a/new.txt","size":0,"group":1}]}
```

Kinds: `move` (put `to` back at `from`), `copy` (remove `to` if its size is unchanged), `dir` (remove an empty folder). `group` is optional: operations of one group are undone together, groups last to first (needed when a folder is renamed after its contents). Return the record's path as `undo_journal`. Undo is the same module started with `{"journal":"<path>","options":{"action":"undo"}}`; anything changed since must be kept and reported, never overwritten. A record is renamed `.undone` after a full undo.

Limitation: the record is written when the job ends (or is cancelled). A worker that is killed mid-job leaves no record.

## 8. Rules every module must follow

These are the rules the stock modules were written to; marketplace modules are expected to follow them. Nothing enforces them automatically (a worker is not sandboxed), and no marketplace review process exists yet.

1. **Never overwrite or delete silently.** Moves and copies must not replace an existing file; make a unique name (`name (2).ext`) or skip and report. Prefer moving to `quarantine_dir` over deleting.
2. **No shell command built from paths or user text.** Start programs with an argument list, never through `cmd /c`, `sh -c` or string concatenation. Use absolute paths for system tools (do not rely on `PATH`). Validate anything that goes into an argument (see `workers/disk-tools/plan.go` for a worked example).
3. **Validate every parameter** and fail with a readable message. Treat paths from archives and the network as hostile (no `..`, no absolute names, do not follow links out of the destination).
4. **Respect cancel.** Check the context often; stop within a second or two; clean up partial output.
5. **Be honest in the summary.** Report what was done and what failed. Do not claim success for skipped or failed work.
6. **No secrets in output.** Strip credentials from anything you print (the Repo Finder removes `user:password@` from remote addresses).
7. **Do not block on input.** Workers have no terminal; stdin carries the protocol.
8. **Stay offline** unless the module's purpose needs the network, and say so in `capabilities` and the description.
9. **Memory and time.** Stream results as `item`s instead of collecting everything first; send progress at least every few seconds on long jobs.

## 9. Java workers

Reference: `workers-java/archive-manager/`.

- Folder: `workers-java/<name>/` with `module.json` (`"launcher":"java-jar"`, `"executable":"<name>.jar"`), `ui.json`, `src/` and `test/`. `java Build.java` compiles it, builds the jar and copies libraries into `lib/` next to it, named in the jar's `Class-Path`.
- Libraries a worker needs are listed in `Build.java` (`WORKER`) and shipped with the module. Add only what you use, and record each in `THIRD_PARTY_LICENSES.md`.
- The worker speaks the same protocol: read `start`, treat end of input as cancel, print only protocol lines on stdout, and send `completed` only after the work is done.
- Set the locale yourself if you handle non-ASCII file names; the shell sets `LC_ALL=C.UTF-8` for Java workers on Linux when the locale is not UTF-8.

## 10. Testing

- **Go:** `workers/testutil.Run(t, ctx, run, params)` drives your handler through the real protocol and returns `Summary`, `Items`, `Warnings`, `Err`. See any `main_test.go` in `workers/`. Remember that numbers in JSON arrive as `float64`.
- Test cancel (a cancelled context must return `ctx.Err()`, never a summary), bad parameters, and every path that writes or moves files, including conflicts and undo.
- Cross-check a Windows-only worker with `GOOS=windows go vet ./…`; this proves it compiles, not that it works.
- **Shell side:** `java Build.java test` builds everything and runs all tests; UI tests need a display (`xvfb-run -a java -Djavafx.path=/usr/share/java Build.java test` on a headless Linux box).
- To see your descriptor as the shell sees it, start FileStudio with `-Dfilestudio.modules=<your folder's parent>`.

## 11. Distribution and the marketplace (version 1)

You publish a module in three steps:

1. **Package it** as a `.zip` with `module.json` and the worker executable at the **top level** (no wrapping folder), plus any files they need (at most 200 files, 512 MB per file, 1 GB unpacked; no symlinks). The executable named in `module.json` must be in the zip (on Windows `name.exe` is accepted for `name`). Build one zip per system you support.
2. **Host it** at an `https://` address that stays up, for example a GitHub release asset. Compute the SHA-256 of each zip (`sha256sum file.zip`).
3. **Submit the metadata** on the marketplace website (the publisher dashboard): create an account with an email and password, then fill in the id, name, version, description, category, optional icon address, and one download (address + SHA-256 + architecture) per system.

Rules that are checked:

- The marketplace **id must equal the `id` in `module.json`** (lowercase letters and digits separated by single dashes, 3 to 64 characters). The first publisher to submit an id owns it. The `version` in `module.json` must equal the submitted version, or the install is refused.
- Versions are `x.y.z` and cannot go down. Publishing a new version means editing the module and submitting the new address and hash.
- New modules, and changed download addresses or hashes, wait for an administrator's approval before they are listed.
- FileStudio downloads the zip, checks the SHA-256, unpacks it into its own folder, validates `module.json` and installs it behind a pointer. It does not run anything from a package whose hash differs.
- An administrator can mark a module **risky** or **ban** it, deactivate it, or ban its publisher. Risky and banned modules stay visible with the reason, cannot be installed, and FileStudio will not run them if they are already installed.

Limits of version 1: there is no signing, so the hash proves the file is the one you submitted and nothing about who made it; the person who controls your hosting controls what users download. Dependencies between marketplace modules are not resolved. Updates to an installed marketplace module are offered as "Update" in the marketplace page. The module icon is optional (https, about 128x128).

Other things you can rely on:

- A module is a folder that works when placed in `modules/` (or a `-Dfilestudio.modules` folder). Keep it self-contained: the descriptor, the worker, `ui.json`, and any libraries beside it.
- Keep `id`, `family`, `version` (semantic versioning) and `minimum_shell_version` accurate.
- Build one worker per platform you support and declare them in `platforms`. Go workers cross-compile (`GOOS=windows GOARCH=amd64 go build -o name.exe .`).
- Compatibility: today the shell accepts only protocol `1` and descriptor `schema_version` `1`; anything else is listed as incompatible and not run. No promise is made yet about how long these versions stay supported.

## 12. Checklist before you ship

- [ ] `module.json` loads (the shell lists it, no error under Installed Modules) and `id` is unique.
- [ ] The worker prints only protocol lines on stdout.
- [ ] Cancel works and leaves no partial files.
- [ ] Bad parameters give a readable error, not a crash.
- [ ] Nothing is overwritten or deleted without being recoverable; undo record written if files change.
- [ ] No program is started through a shell; no secrets in output.
- [ ] Tests pass, including conflict and cancel cases.
- [ ] Anything you could not test (another operating system, say) is stated in your README.
