# Services (Phase 8)

A service is a long-running worker. Its descriptor has `"type": "service"` and `presentation.mode` `background` (a service never has a tab). It
speaks the normal worker protocol over its own stdin/stdout (see WORKER_PROTOCOL.md, "Commands to a running worker"); nothing listens on a
port or a socket, so there is nothing for another user or program on the machine to connect to. (Background workers that are `type: module`,
like FileShare, still run as before and are not supervised by the service manager.)

## ServiceManager (shell)

| Concern | Behaviour |
|---|---|
| Registration | A feature registers a `Spec`: module id, name, default start policy, how to build its parameters, what to do with its `item` messages, what to do when it fails |
| Start policy | `AUTO` (started by `startAll()` when FileStudio starts) or `MANUAL` (started by whoever needs it). The person can change it per service (Settings, Services). The directory watcher and the notification host are `MANUAL`: their features start and stop them |
| Single instance | Starting a running service does nothing. A lock file `<data>/services/<id>.lock` is held while it runs, so a second FileStudio process, or a second manager, reports "EXTERNAL" instead of starting another copy. The lock dies with the process, so a crash does not leave it stuck |
| Health | The worker's heartbeat (every 5 s). 30 s without one: asked to stop, killed after the cancel timeout, restarted |
| Crash detection | The job ending without being stopped by the manager |
| Restart policy | Back-off 2 s, 4 s, 8 s ... up to 60 s. At most 5 failures within 10 minutes; the 6th puts the service in `FAILED` and it stays down until a person presses Restart. 60 s of stable running forgets earlier failures |
| Graceful stop | `cancel`, then the job manager's cancel timeout (setting `jobs.cancelTimeoutSeconds`), then kill. FileStudio stops every service when it closes |
| Version tracking | The version of the descriptor being run is recorded in `<data>/services/versions.json` with the one before it; Settings, Services shows "updated from x" |
| Independent updates | A service is a module, so the updater and marketplace can update it on its own. The new version runs after the service is next started or restarted (FileStudio does not rescan modules while running, so an updated descriptor is read at the next FileStudio start) |
| Status | `STOPPED`, `RUNNING`, `RESTARTING`, `FAILED`, `UNAVAILABLE` (module not installed), `EXTERNAL` |

Not built: services that outlive FileStudio (they stop when it closes; the tray background mode keeps FileStudio itself running), an operating-system
service/daemon installer, IPC with other programs, and a file indexer or any other service beyond the two below. "Version tracking" records
versions; it does not roll anything back.

## Services shipped

- `directory-watcher` (Watch List) now runs under the manager, so a crash is restarted with back-off instead of the earlier ad-hoc retry.
- `notification-host` (this phase), described in NOTIFICATION_SPECIFICATION.md.
