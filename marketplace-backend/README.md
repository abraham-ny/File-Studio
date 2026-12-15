# FileStudio Marketplace backend (Apps Script)

A Google Apps Script web app with a Google Sheet as its database. It provides:

- the **publisher site**: register with an email and password, submit module metadata, see downloads and ratings
  (30-day chart, per module) and hide or edit modules;
- the **admin panel** (same page, for admins): overview, approve / risky / ban / deactivate / restore modules, ban or
  unban publishers, admin log;
- the **catalog** FileStudio reads: `?action=catalog`, plus `?action=track` and `?action=rate`.

Files: `Code.gs` (all server code), `Index.html` (the site), `appsscript.json`, `test/backend.test.js`.

## Set up

1. Create a Google Sheet (it stays private; only the script reads it). Open **Extensions > Apps Script**.
2. Replace the default `Code.gs` with this `Code.gs`; add an HTML file named exactly `Index` with `Index.html`; in Project Settings tick
   "Show appsscript.json" and paste `appsscript.json`. (If the script was not created from the sheet, add a script property `SHEET_ID` with the sheet's id.)
3. Run `setup()` once from the editor and accept the permissions. It creates the sheets (Users, Sessions, Modules, Ratings, Events, AuditLog).
4. **Deploy > New deployment > Web app**: Execute as **Me**, access **Anyone**. Copy the web app address (ends in `/exec`).
5. Open the address, **Create account** with your own email, then in the editor run `makeAdmin('you@example.com')`. Sign in again: the admin tabs appear.
   Admins are only ever made this way, never from the website.
6. In FileStudio: Settings, Updates, **Marketplace address** = the `/exec` address.
7. After changing the code, **Deploy > Manage deployments > Edit > New version**, or the old code keeps running.

Never put the sheet's address or the Apps Script editor link anywhere public.

## Behaviour to know

- New modules and changed download addresses/hashes are **pending** until an admin approves them (switch `CONFIG.AUTO_APPROVE` to `true` to skip this).
- Module ids are lowercase letters and digits separated by dashes and must equal the `id` in the module's `module.json`.
  The first publisher to use an id owns it.
- Download addresses must be `https://`; each needs a SHA-256. See `specifications/MODULE_SDK.md` section 11 for the zip format.
- The catalog is cached for 5 minutes; every change clears the cache.

## Known limits (first version)

- Passwords: salted, 1000 rounds of SHA-256 (Apps Script has no bcrypt/argon2). No email verification, no password reset, no OAuth yet.
- Sign-in lockout is per account (5 wrong passwords, 15 minutes). There is no per-IP limiting; Apps Script does not expose the caller's address.
- Sessions are random tokens kept (hashed) in the Sessions sheet for 7 days. The token lives in the page's session storage.
- `track` and `rate` are anonymous GET requests: counts can be inflated by someone determined.
- Apps Script quotas (runtime, URL fetch, concurrent executions) apply; reading whole sheets per request is fine for hundreds of modules, not for tens of thousands.
- The code runs in Google's runtime and was **not** run there while writing it: `test/backend.test.js` runs `Code.gs` against in-memory fakes of the Google services
  (`node test/backend.test.js`) to check the logic, and `Index.html` was only syntax-checked. Test the deployed site once by hand before inviting publishers.
