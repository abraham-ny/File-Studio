# Worker protocol v1

UTF-8 JSON Lines. One object per line, at most 1 MiB. stdout carries protocol only; logs go to stderr.

Common fields: `protocol` (1), `type`, `job_id` (all job events).

Shell to worker: `start` (`job_id`, `params`), `cancel` (`job_id`), and, optionally, `command` (`job_id`, `name`, `data`). EOF on stdin means cancel.

Worker to shell:

| type | fields |
|---|---|
| ready | `module_id`, `version` |
| started | |
| progress | `percent` 0-100 or null, `message` |
| message, warning | `message` |
| item | `data` (object) |
| error | `message`, `code`, `path?`, `fatal` |
| heartbeat | sent every 5 s while running |
| completed | `summary` |
| cancelled | |

States: Running → Cancellation requested → Cancelled | Completed | Failed.

- Exactly one terminal message: `completed`, `cancelled`, or `error` with `fatal: true`.
- Exit without a terminal message = Failed.
- A worker sends `completed` only if the work fully finished. A cancel that arrives after that point can still yield `completed`; work that was interrupted never does.
- `completed` followed by a non-zero exit = Failed.
- The shell starts one process per job and passes no arguments. Workers use the same message format for `start` and `cancel` as shown above, with `protocol` and `job_id`.
- No response to `cancel` within the timeout (default 10 s): the process is killed and the job is Cancelled, flagged "forced".
- Malformed or unknown lines are logged and ignored; a different `protocol` is refused.
- Workers validate `params` themselves.

## Commands to a running worker (additive, Phase 8)

Services (long-running workers) need to be told things after they start, for example "show this notification". The shell may send
`{"protocol":1,"type":"command","job_id":"...","name":"notify","data":{...}}` at any time while the job runs. A worker that wants
commands registers a handler (Go SDK: `report.OnCommand`); commands are delivered one at a time, in order, on their own goroutine, and a
full queue (64) drops the newest. A worker that registers nothing ignores every command, so existing workers are unaffected. Answers are
ordinary `item` messages. Protocol stays version 1: an older worker simply never reacts. The shell can only rely on a response when the
module's descriptor says it is a `service`.

Health: the shell treats the 5-second `heartbeat` as the liveness signal of a service. No heartbeat for 30 s means "not responding": the
service is asked to stop, killed if it does not, and restarted under the restart policy.

Related: [MODULE_SPECIFICATION.md](MODULE_SPECIFICATION.md), [DYNAMIC_INPUT_SCHEMA.md](DYNAMIC_INPUT_SCHEMA.md).
