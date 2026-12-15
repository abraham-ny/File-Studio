# Marketplace (version 1)

Replaces the earlier signed-repository outline for now. Security is intentionally basic in this version and will be
improved later; see "Known limits".

## Parts

| Part | Where | Job |
|---|---|---|
| Web app | Google Apps Script, deployed as a web app (source kept outside this repository) | Publisher accounts and dashboard, admin panel, public JSON for FileStudio |
| Spreadsheet | a private Google Sheet the script owns | Users, Modules, Ratings, Events, Sessions, AuditLog |
| Shell | `MarketplaceService`, `MarketplaceView` | Reads the catalog, shows grid/list with search, installs, rates |
| Updater | `package-install`, `remove` commands | Downloads, verifies, unpacks and installs a package; removes marketplace modules |

FileStudio never reads the spreadsheet directly. It calls the web app, which returns only public fields (no emails,
password hashes or session data). The address of the web app is built in (default of the hidden setting `marketplace.url`, not shown in Settings);
nothing is shipped as a default.

## Web app API (used by FileStudio)

| Request | Answer |
|---|---|
| `GET ?action=catalog` | `{schema_version:1, modules:[{id,name,version,description,category,publisher,iconUrl,homepageUrl,license,changelog,minimumShellVersion,tags,packages:[{os,arch,url,sha256,size}],downloads,rating,ratingCount,status,statusReason}]}` |
| `GET ?action=track&id=&client=` | counts a download (once per installation per module per 6 hours) |
| `GET ?action=rate&id=&client=&stars=` | one rating (1-5) per installation per module; sending again changes it |

`status` is `active`, `risky` or `banned`. Pending and deactivated modules are not listed. Banned and risky entries have no
`packages`. A banned publisher's modules are all reported as banned. `client` is a random id the shell makes for itself; it is
not linked to any person.

## Moderation

Statuses: `pending` (waiting for approval), `active`, `risky`, `banned`, `deactivated`. Risky and banned need a reason, which
is shown to users. Admins can also ban publishers (their sign-in stops and their modules are reported as banned). Every admin
action is written to the AuditLog sheet. Publishers can hide their own modules. There is no automatic approval unless
`CONFIG.AUTO_APPROVE` is switched on in `Code.gs`.

## In FileStudio

- Grid or list view (remembered), search over name, id, description, publisher, category and tags (every word must match), category filter.
- Each entry shows publisher, version, category, rating, downloads and description; the icon is optional and loaded only if "show module icons" is on.
- Banned and risky entries are greyed out with the reason and an inactive button. If one is already installed, FileStudio will not open it and says why.
- Entries that need a newer FileStudio, or have no package for this system, show why they cannot be installed.
- The last good listing is saved and shown when the web app cannot be reached.

## Known limits (version 1)

- No package signing: the SHA-256 in the listing detects damaged or swapped downloads but does not prove who made a package. Whoever controls a publisher's hosting, or the Apps Script project and sheet, controls what users get.
- Accounts are email + password with no email verification or reset. Passwords are salted and iterated SHA-256 (what Apps Script offers), weaker than bcrypt/argon2. Sign-in is rate limited per account only.
- Download and rating counts are anonymous GET requests and can be inflated by someone who tries.
- Apps Script has quotas and is slow for large sheets; it is fine for a first version, not for heavy traffic.
- Dependencies between marketplace modules are not resolved. Entitlements, payments and trust levels are not built.
