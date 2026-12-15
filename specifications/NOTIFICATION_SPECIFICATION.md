# Notifications

## Implemented (Phase 5)

`NotificationCenter` (shell) receives a `Notice`: category (`jobs`, `watch`, `system`), severity (`INFO`, `SUCCESS`, `WARNING`, `CRITICAL`), title, body and optional action buttons. For each notice it

1. stores a row in the `notifications` table (history, shown on the Activity page; pruned after `notifications.historyDays`), whatever else happens;
2. decides whether a popup may show: `notifications.enabled`; not `notifications.dnd`, unless the notice is `CRITICAL` and `notifications.criticalBreaksDnd` is on; and the category switch (`notifications.jobs`, `notifications.watch`);
3. hands the notice to a `Presenter`.

`PopupPresenter` shows each notice in its own `NotificationPopup`: an undecorated (`StageStyle.TRANSPARENT`), always-on-top window with a severity stripe and icon, title, message, action buttons, a close button and a bar that counts down `notifications.durationSeconds`. The countdown pauses while the pointer is over the popup. Popups stack in the chosen corner (`notifications.position`), the oldest nearest the edge; at most `notifications.maxVisible` are shown and the rest wait (at most 20, oldest dropped). Popups use the active theme. Geometry lives in `PopupLayout` and is tested without a screen.

Used by: finished and failed jobs, undo results, Watch List alerts, the Watch List's own failures, test notifications. Not used: short validation messages next to a form, which stay as in-window toasts.

Watch alerts are rate limited: at most 4 popups per 10 seconds, then one "N more alerts" popup.

Not verified: behaviour on a desktop with a compositor, on Windows and on macOS, and whether a new popup takes keyboard focus from another application (JavaFX has no cross-platform way to forbid it).

## System notifications (Phase 8)

One `notification-host` service (Go, `workers/notification-host`) shows notifications through the operating system for the whole application; workers never show desktop notifications themselves. The shell's `SystemNotifier` is the presenter: it sends `notify` commands and receives `shown`, `action`, `closed` and `error` events as items.

Notice fields sent: `id` (made by the shell), `title`, `body`, `severity`, up to three `actions` (`id`, `label`), `module_id`, `job_id`, `timeout_ms`. The host cleans every field (control characters removed, lengths limited, duplicate action ids dropped) before using it. An action pressed on the desktop comes back as `{event: "action", id, action, module_id, job_id}` and runs the notice's button on the UI thread; only actions that were offered count.

When it is used (setting `notifications.system`): `hidden` (default) while the main window is hidden or minimised, `always`, or `off`. Do-not-disturb and the category switches apply first, exactly as for popups, and the history is written either way. The host starts the first time it is needed, so nothing runs while the window is open. If it cannot start, does not answer within 4 s, reports an error for a notice, or the platform cannot return button presses for a notice that has buttons, FileStudio's own popup is shown instead: a notification is never lost because the system would not show it.

| Platform | Adapter | Buttons | Status |
|---|---|---|---|
| Linux, other freedesktop desktops | `org.freedesktop.Notifications` on the session bus, spoken directly (no `notify-send`, no library) | yes, if the desktop's service lists the `actions` capability | Tested against a real `dbus-daemon` with a stand-in notification service: capabilities, `Notify` (hints, actions, replace by id, timeouts), `ActionInvoked`, `NotificationClosed`, foreign ids ignored, missing service. **Not tested against a real desktop** (GNOME, KDE, ...) |
| Windows | Toast through Windows PowerShell and WinRT, text passed in environment variables | no | **Written, not run.** It borrows PowerShell's own app identity because FileStudio has no registered one yet; Windows may label the toast "Windows PowerShell". It needs powershell.exe |
| macOS | `osascript display notification`, text passed as script arguments | no | **Written, not run.** The notification is attributed to Script Editor. A proper UserNotifications adapter needs a signed app bundle (Phase 10) |

The Windows and macOS adapters are command-based because a native toast or UserNotifications call from Go without cgo or a library is not practical; they run fixed scripts and never build commands from notification text. They are compile-checked (`GOOS=windows`/`darwin go vet`) only.

## Reminders category (Phase 5b)

Category `reminders` (setting `notifications.reminders`, default on) carries the occasional suggestions from `ReminderService`; do-not-disturb applies and the history keeps them. A notice may also carry a one-sentence `notice` summary from a module (see MODULE_SDK.md). Cleanup schedule notices use the `jobs` category. Rules for how often reminders may appear are in CLEANUP_SPECIFICATION.md section 3.
