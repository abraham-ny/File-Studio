# Telemetry (Phase 9)

Optional, anonymous, off by default. No account or sign-in is involved and no feature depends on it.

## When anything is recorded

Only when the box is ticked (Settings, Privacy, "Share anonymous usage statistics"). The collector's address is built in (default of the hidden setting
`telemetry.endpoint`, `https://`; `http://` only to this computer for tests) and is not shown or editable. Unticking discards anything queued, on disk too.

## What an upload contains

```json
{"v":1,"client":"<random UUID>","app":"3.0.0-phase9","os":"linux","tz":"Africa/Nairobi",
 "events":[{"t":"2026-12-14T01:00:00Z","type":"module_run","id":"duplicate-finder","value":"completed"}]}
```

| Event | Fields | Meaning |
|---|---|---|
| `start` | none | FileStudio started (makes a day's "active installation") |
| `module_run` | module id, `completed`/`failed`/`cancelled` | A job you ran from a module tab finished. Background services and FileShare are not counted |
| `update` | module id or `app`, `ok`/`failed` | A module or app update/download result from the updater |
| `market` | module id, `install`/`remove` | A marketplace install or removal that worked |
| `crash` | exception class name | An uncaught exception. No message and no stack: those can contain paths |

The installation id is a random UUID made on this computer (not derived from hardware or the person) and can be reset (Settings, Privacy),
which also drops the queue. `tz` is the operating system's time zone name, a rough stand-in for region: the backend never sees an IP address, so
"approximate region" cannot be derived any other way. The marketplace keeps its own separate random id for download counting and ratings; the
two are not linked.

**Never collected:** file names, folder paths, directory or file contents, passwords, job arguments or inputs, results, error messages,
hardware identifiers. Every field is checked against a strict pattern before it is queued, the queue file is re-checked when loaded, and the
backend validates again and drops anything that does not match. "View what is collected" shows exactly the text of the next upload.

Module ids are sent for modules the person runs. A module someone built privately and gave a distinctive id would send that id; the pattern
allows only lowercase letters, digits and dashes.

## Sending

Batched and best effort: after 25 events, every 15 minutes, and once when FileStudio closes (connect 5 s, total 15 s at most). The server must answer
`{"ok":true}`; anything else keeps the events for the next try. The queue holds at most 500 events (oldest dropped). The queue is saved to
`<data>/telemetry/pending.json` only while the feature is on.

## Backend (`telemetry-backend/`, Apps Script + Sheets)

`doPost` validates and appends to **RawEvents**; a daily trigger runs `aggregate()`:

| Sheet | Content |
|---|---|
| RawEvents | One row per accepted event: server day, client, app, os, tz, type, id, value (client clock is ignored) |
| DailyStats | Per day: distinct active installations, starts, module runs, crashes, updates ok/failed |
| MonthlyStats | Per month: **distinct** installations over the whole month, days with data |
| ModuleStats | Per month and module: runs, outcomes, distinct users, marketplace installs/removes |
| UpdateStats | Per month and target (`app` or module): ok, failed |
| VersionStats | Per month and app version: distinct installations, crashes |
| PlatformStats | Per month, os and time zone: distinct installations |

Monthly uniqueness is computed from the ids, never by adding daily counts. Raw events are deleted after 90 days; a month is only rebuilt while all
of it is still inside that window, so older months keep the figure computed earlier. Limits: 2000 events per client per day and 50000 per day overall
(counted in the script cache, so approximate). The endpoint returns no data to anyone (`doGet` answers a fixed "ok").

**Limits of the figures:** anyone can POST with invented ids, so numbers are indicative, not audited. Some installations will be missing (opt-out, offline,
no address). The backend logic was run only against in-memory fakes of Google's services; it has not been deployed or run on Apps Script.
