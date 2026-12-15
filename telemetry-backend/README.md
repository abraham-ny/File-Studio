# FileStudio statistics backend (Apps Script)

Collects the optional anonymous statistics described in `specifications/TELEMETRY_SPECIFICATION.md`.

## Set up

1. Create a Google Sheet (keep it private) and open **Extensions > Apps Script**. Replace `Code.gs` with this file's; in Project Settings tick "Show appsscript.json" and paste `appsscript.json`.
   If the script was not created from the sheet, add the script property `SHEET_ID`.
2. Run `setup()` (creates RawEvents, DailyStats, MonthlyStats, ModuleStats, UpdateStats, VersionStats, PlatformStats) and `installTrigger()` (daily aggregation) once, and accept the permissions.
3. **Deploy > New deployment > Web app**: execute as **Me**, access **Anyone**. Copy the `/exec` address.
4. The address is built into FileStudio (`telemetry.endpoint` in `presets/default-settings.json`); change it there and rebuild. Tick the box in Settings, Privacy to test. After changing the code, deploy a **new version**.

Never publish the sheet's address or the editor link.

## Test

`node test/backend.test.js` runs `Code.gs` against in-memory fakes (validation, caps, daily/monthly figures, unique counting, retention).
It does not prove anything about the real Apps Script runtime; send one real batch after deploying and look at RawEvents.

## Notes

- POSTs to an Apps Script web app answer through a redirect; FileStudio follows it and requires `{"ok":true}` in the final reply.
- Raw events are kept 90 days. Edit `CONFIG` in `Code.gs` to change retention or the abuse caps.
- Apps Script does not expose the caller's IP, so none is stored and "region" is the client's time zone name.
