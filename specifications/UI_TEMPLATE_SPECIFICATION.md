# UI templates

| Template | Regions |
|---|---|
| `file-processor` | input list with add/remove/clear, filters, destination, preview, results and errors |
| `organizer` | source, destination, categories, rules, conflict policy, preview, results |
| `scanner` | location, options, findings table (filter, sort), summary, export |
| `archive-manager` | archive picker, contents browser, extraction destination, creation options, results |
| `utility` | inputs, output, actions, status |

All have a pinned Start/Cancel bar with progress and status, a **Runtime Additions** section, a results card (summary, sortable and filterable table built from `item` messages, CSV export) and a warnings list. Each tab keeps its own inputs, job and results. Closing a tab with a running job asks first, then cancels it.

**Maturity:** only `scanner` and `utility` have been exercised by a real worker. `file-processor`, `organizer` and `archive-manager` provide their input areas; their previews and the archive contents browser come with the modules that need them (Phase 5).
