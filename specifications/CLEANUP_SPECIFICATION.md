# Cleanup, schedule, reminders and first-run setup

Status: built in Phase 5b. Windows and macOS behaviour is **not tested** (only Linux has been run); see "Not verified".

## 1. The Cleanup module (`workers/cleanup`)

Removes old, regenerable leftovers. It is a normal module (utility template) with two actions:

- **scan** - counts what could be removed and deletes nothing.
- **clean** - deletes it. Needs `confirm: true`; the form shows the confirmation tick only when "Clean up" is chosen.

Options: `categories` (list of ids), `min_age_days` (0-3650, default 7), `confirm`, and `unattended` (set only by the scheduler).

### Categories

The folders are decided **inside the worker** from the operating system's own settings; the request only carries ids, so no path can be sent in to be deleted.

| Id | Windows | macOS | Linux | Cleaned unattended |
|---|---|---|---|---|
| `temp` | `%TEMP%`, `%LOCALAPPDATA%\Temp` | system temp folder (own files only) | `$TMPDIR` or `/tmp` (own files only) | yes |
| `crash-dumps` | `%LOCALAPPDATA%\CrashDumps`, WER report folders | `~/Library/Logs/DiagnosticReports` | `$XDG_DATA_HOME/apport`, `.../abrt` | yes |
| `thumbnails` | Explorer thumbnail cache | - | `$XDG_CACHE_HOME/thumbnails` | Linux only |
| `logs` | `%LOCALAPPDATA%\Logs` | `~/Library/Logs` | - | no |
| `trash` | - (the Recycle Bin is never touched) | `~/.Trash` | `$XDG_DATA_HOME/Trash` | **never** |

An id that exists on another system only is skipped with a message, not an error.

### Safety rules (each is tested)

1. Only **regular files** older than the age are deleted. Symbolic links are never followed and never deleted; a folder that is itself a link, a drive root and the home folder are refused.
2. Before deleting, the file is looked at again: if its size or modification time changed since the scan it is left alone.
3. The category's own folder is never removed. Sub-folders are removed only if this run emptied them; folders that were already empty are kept (programs keep some on purpose).
4. Shared folders (`/tmp`, the macOS temp folder) are limited to files owned by the current user.
5. Files on the Ignore List are skipped.
6. Files in use, or protected, are counted as "could not be removed" and left alone; they are not an error.
7. Cancel stops the job; files already deleted stay deleted.
8. **There is no undo.** Deleted files are gone. This is why cleaning always needs a confirmation, why "scan" is the default, and why the Trash is never cleaned by the schedule.

Summary values: `files_found`/`bytes_found` (scan) or `files_removed`/`bytes_freed`/`could_not_remove` (clean), and `notice`, a sentence for the notification ("Freed 1.2 GB by removing 3420 files"). `notice` is a convention any module can use (see MODULE_SDK.md section 6).

## 2. The schedule (`CleanupManager`)

Settings: `cleanup.schedule` (`off`, `daily`, `weekly`, `monthly`, `custom`), `cleanup.everyDays` (custom), `cleanup.mode` (`ask` default, `auto`), `cleanup.categories`, `cleanup.minAgeDays`, and state: `cleanup.lastRun`, `cleanup.lastPrompt`, `cleanup.lastNotice`, `app.firstRun`.

- Checked two minutes after start and then every hour, **only while FileStudio is running**. With background mode (tray) on, closing the window does not stop it; quitting from the tray, or closing the window when no tray is available, does. There is still no system scheduled task.
- Due = last finished cleanup (or first use, if none yet) plus the interval. A cleanup finished by hand restarts the count.
- **ask** (default): runs a scan. If at least 20 MB can be freed, a notification says how much, states that nothing has been deleted, and offers **Open Cleanup**. If less, nothing is shown and the cycle counts as done. If the person ignores the notification it is repeated after three days, not every hour.
- **auto** (the person must choose it): runs *clean* with `unattended`, which skips every category not marked unattended (never the Trash, logs or, on Windows, the thumbnail cache). Afterwards a notification gives the summary (warning colour if anything could not be removed). The job also appears in Activity.
- A failed scheduled run raises one warning and is retried after three days.

## 3. Reminders (`ReminderPolicy`, `ReminderService`)

Purpose: an occasional, useful nudge, not a stream. Defaults: **at most two a week**, spaced at least 3.5 days apart (7 days / per week), the same reminder never within 14 days, none in the first minutes of a session (first check after 10 minutes, then every 30 minutes).

| Id | When | Opens |
|---|---|---|
| `low-disk` | free space of the home drive under 10% or under 5 GB (once a week at most; works offline) | Cleanup |
| `cleanup` | no cleanup for 14 days, or 5 days after first use if none yet | Cleanup |
| `duplicates` | no completed Duplicate Finder job for 30 days, or 7 days after first use | Duplicate Finder |
| `watch` | no watched folder after 7 days (repeats at most monthly) | Watch List |

Every reminder has a button for its action and **Stop reminders**. Settings: `reminders.enabled`, `reminders.perWeek` (1-7), `reminders.onlyOnline` (default on), and `notifications.reminders` (popups on/off; the history keeps them). Do-not-disturb applies. The first-run setup offers Helpful / Quiet / None.

"Only when connected" is a **local check** that a network interface is up and has an address. FileStudio sends nothing over the network and cannot tell a working internet connection from a local network without one. The low-disk reminder ignores this setting.

Limitation, stated plainly: reminders reach the person only while FileStudio is running. Background mode (tray, optional start at login, both chosen by the person) keeps it running; if the person quits it or the desktop has no tray, nothing runs. Tray behaviour is not tested on real desktops here.

## 4. First-run setup and "What's new"

- `app.setupDone` is false on a new data folder: a six-step window opens (welcome, theme, reminders, cleanup schedule, optional folder to watch, summary). Each choice is saved as it is made; "Skip setup" or closing the window keeps the defaults and counts as done. Settings -> About has "Run the first-time setup again".
- `app.lastSeenVersion` is compared with `FileStudioApp.VERSION`. When the version is newer **and** `presets/changelog.json` has entries for it, a "FileStudio was updated" window lists the new entries (at most five versions) once. Settings -> About -> "What's new" shows the whole history.
- `presets/changelog.json` must have an entry for every release; a test fails if the current version has none. Versions are ordered by number, then by suffix (a release is newer than its previews).
- Installations from before this feature also see the setup once, because the flag did not exist.

## Not verified

- Cleanup on Windows and macOS (only compiled for those systems and unit-tested with test folders).
- Behaviour of the setup and notification windows on a real desktop (tested under a virtual display only).
- That the reminders achieve the "used twice a week" goal. That depends on people, and no usage data is collected to check it.
