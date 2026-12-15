# Watch List and Ignore List

## Parts

- `WatchStore` (shell): watched folders, ignore rules and the event log. Tables `watch_entries`, `ignore_rules`, `watch_events` (migration 3). Folders and rules are also held in memory so screens are right at once.
- `WatchManager` (shell): runs the background module `directory-watcher` as one long job (not recorded in job history), restarts it 0.6 s after any change to folders, rules or `watch.*` settings, writes events to the log (batched once a second) and turns them into notifications. If the worker fails it tells the user and retries after 10, 20 and 30 s.
- `directory-watcher` (Go worker, `presentation.mode = "background"`, so it is not listed as a tool).
- Watch List and Ignore List: toolbar buttons that open their own tabs.

## Worker behaviour

Input: `entries` (`id`, absolute `path`, `recursive`), `ignore`, and options `interval_seconds`, `large_mb`, `bulk_threshold`, `max_entries` (default 300 000 per folder) and `sensitive` (name globs, not case sensitive).

The first scan of a folder is the baseline and produces no events. Each later scan is compared with the previous one by path, size and modification time. Items sent: `entry`, `path`, `event` (`created`, `modified`, `deleted`, `bulk`, `folder_missing`, `folder_back`), `size`, `folder`, `flags` (`large`, `sensitive`, `bulk`). Temporary names (`.tmp`, `.part`, `.crdownload` ...) are skipped. When a scan finds more than `bulk_threshold` changes, only flagged ones are listed individually, followed by one `bulk` item with the count. A folder that disappears gives `folder_missing`; when it returns a new baseline is taken.

Limits: polling means a file that appears and disappears between two scans is never seen, and a rename is a deletion plus a creation. Hidden files are always included, since many sensitive files are hidden.

## Alerts

| Event | Popup | Level |
|---|---|---|
| Sensitive name (created, changed or deleted) | `watch.notifySensitive` | critical |
| Large file (created or changed, at least `watch.largeMb`) | `watch.notifyLarge` | warning |
| Bulk change | `watch.notifyBulk` | warning |
| Folder missing / back | always | warning / info |
| Any other change | `watch.notifyAll` (off) | info |

Everything is logged regardless. The log is pruned after `watch.keepDays` days.

## Ignore List

Case-insensitive. A pattern without a slash is matched against every file and folder name; a pattern with a slash is matched against the whole path, and a folder path ignores everything below it. `*` does not cross a slash. The same rules go to every worker as `ignore` in its parameters (Organizer, Renamer, Duplicate Finder, Storage Analyzer, Watcher; Archive Manager applies them when creating). Patterns that would ignore everything (`*`, `*/*`, `/`) and malformed ones are refused. `IgnoreMatcher` (Java) mirrors the Go matcher to power the "Try it" box; the two are separate implementations.
