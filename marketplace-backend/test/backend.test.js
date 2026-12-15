// Runs Code.gs in Node against small in-memory fakes of the Google services it uses.
// This checks the logic (accounts, moderation, catalog, counters). It does NOT prove anything about
// the real Apps Script runtime, quotas or the Index.html page in a browser.
const fs = require('fs'), vm = require('vm'), crypto = require('crypto'), assert = require('assert');

function makeEnv() {
  const sheets = {};
  const mkSheet = (name) => ({
    name, data: [], frozen: 0,
    getLastRow() { return this.data.length; },
    getRange(r, c, nr, nc) {
      const s = this;
      return {
        getValues: () => { const out = []; for (let i = 0; i < nr; i++) { const row = s.data[r - 1 + i] || []; out.push(Array.from({ length: nc }, (_, k) => row[c - 1 + k] === undefined ? '' : row[c - 1 + k])); } return out; },
        setValues: (v) => { v.forEach((row, i) => { s.data[r - 1 + i] = s.data[r - 1 + i] || []; row.forEach((x, k) => { s.data[r - 1 + i][c - 1 + k] = x; }); }); return { setFontWeight() {} }; },
        setValue: (x) => { s.data[r - 1] = s.data[r - 1] || []; s.data[r - 1][c - 1] = x; },
        setFontWeight() {}
      };
    },
    setFrozenRows() {}, appendRow(row) { this.data.push(row.slice()); }
  });
  const ss = { getSheetByName: (n) => sheets[n] || null, insertSheet: (n) => (sheets[n] = mkSheet(n)), getSheets: () => Object.values(sheets), deleteSheet() {} };
  const cacheStore = {};
  let uuid = 0;
  const sandbox = {
    console, JSON, Date, Math, Number, String, Array, Object, Error, RegExp, parseInt,
    Logger: { log() {} },
    SpreadsheetApp: { getActiveSpreadsheet: () => ss, openById: () => ss },
    PropertiesService: { getScriptProperties: () => ({ getProperty: () => null }) },
    LockService: { getScriptLock: () => ({ waitLock() {}, releaseLock() {} }) },
    CacheService: { getScriptCache: () => ({ get: (k) => cacheStore[k] || null, put: (k, v) => { cacheStore[k] = v; }, remove: (k) => { delete cacheStore[k]; } }) },
    Utilities: {
      DigestAlgorithm: { SHA_256: 'sha256' }, Charset: { UTF_8: 'utf8' },
      computeDigest: (alg, text) => Array.from(crypto.createHash('sha256').update(text, 'utf8').digest()).map((b) => (b > 127 ? b - 256 : b)),
      getUuid: () => crypto.randomUUID()
    },
    ContentService: { MimeType: { JSON: 'json' }, createTextOutput: (t) => ({ text: t, setMimeType() { return this; } }) },
    HtmlService: { XFrameOptionsMode: { DEFAULT: 1 }, createHtmlOutputFromFile: () => ({ setTitle() { return this; }, addMetaTag() { return this; }, setXFrameOptionsMode() { return this; } }) }
  };
  vm.createContext(sandbox);
  vm.runInContext(fs.readFileSync(__dirname + '/../Code.gs', 'utf8'), sandbox);
  return { ctx: sandbox, sheets, run: (code) => vm.runInContext(code, sandbox) };
}

const sha = 'a'.repeat(64);
const mod = (over) => Object.assign({ id: 'test-tool', name: 'Test Tool', version: '1.0.0', description: 'Does a useful thing for files.', category: 'File tools',
  packages: [{ os: 'windows', arch: 'any', url: 'https://github.com/x/y/releases/download/v1/t-win.zip', sha256: sha }, { os: 'linux', arch: 'any', url: 'https://github.com/x/y/releases/download/v1/t-lin.zip', sha256: sha }] }, over || {});

const e = makeEnv();
const g = e.ctx;
const ok = (r) => { assert.ok(r.ok, r.error); return r.data; };
const bad = (r, text) => { assert.ok(!r.ok, 'expected a failure'); if (text) assert.ok(r.error.includes(text), r.error); };
const get = (params) => JSON.parse(g.doGet({ parameter: params }).text);

e.run('setup()');
assert.ok(e.sheets.Users && e.sheets.Modules && e.sheets.Events);

// accounts
bad(g.api_register('nope', 'password1', 'Pub'), 'valid email');
bad(g.api_register('a@b.co', 'short', 'Pub'), '8 characters');
const reg = ok(g.api_register('Dev@Example.com', 'password1', 'Dev Studio'));
bad(g.api_register('dev@example.com', 'password2', 'Other'), 'already registered');
bad(g.api_register('x@example.com', 'password2', 'dev studio'), 'already used');
assert.ok(!JSON.stringify(e.sheets.Users.data).includes('password1'), 'the password must not be stored');
bad(g.api_login('dev@example.com', 'wrong'), 'not right');
bad(g.api_login('nobody@example.com', 'x'), 'not right');
const login = ok(g.api_login('dev@example.com', 'password1'));
assert.equal(login.user.role, 'publisher');
bad(g.api_adminOverview(login.token), 'Administrators only');
bad(g.api_myModules('garbage'), 'sign in');

// lockout after repeated failures
const victim = ok(g.api_register('v@example.com', 'password1', 'Victim'));
for (let i = 0; i < 5; i++) g.api_login('v@example.com', 'bad' + i);
bad(g.api_login('v@example.com', 'password1'), 'Too many');

// validation
const t = login.token;
bad(g.api_saveModule(t, mod({ id: 'Bad.Id!' })), 'module id');
bad(g.api_saveModule(t, mod({ version: '1.0' })), 'version');
bad(g.api_saveModule(t, mod({ packages: [] })), 'at least one');
bad(g.api_saveModule(t, mod({ packages: [{ os: 'windows', arch: 'any', url: 'http://x/y.zip', sha256: sha }] })), 'https');
bad(g.api_saveModule(t, mod({ packages: [{ os: 'windows', arch: 'any', url: 'https://x.io/y.zip', sha256: 'zz' }] })), 'SHA-256');
bad(g.api_saveModule(t, mod({ iconUrl: 'javascript:alert(1)' })), 'https');

// submit: pending, so not in the catalog
const saved = ok(g.api_saveModule(t, mod()));
assert.equal(saved.status, 'pending');
assert.equal(get({ action: 'catalog' }).modules.length, 0);

// admin
e.run("makeAdmin('dev@example.com')");
const admin = ok(g.api_login('dev@example.com', 'password1')).token;
ok(g.api_adminSetModuleStatus(admin, 'test-tool', 'active', ''));
let cat = get({ action: 'catalog' });
assert.equal(cat.modules.length, 1);
assert.equal(cat.modules[0].publisher, 'Dev Studio');
assert.ok(!JSON.stringify(cat).includes('dev@example.com'), 'emails must never be in the catalog');
assert.equal(cat.modules[0].packages.length, 2);

// another publisher cannot take the id
const other = ok(g.api_register('o@example.com', 'password1', 'Other Pub')).token;
bad(g.api_saveModule(other, mod()), 'another publisher');

// downloads: one per client until the window passes
const client = 'client-0123456789abcdef';
assert.equal(get({ action: 'track', id: 'test-tool', client }).counted, true);
assert.equal(get({ action: 'track', id: 'test-tool', client }).counted, false);
assert.equal(get({ action: 'track', id: 'test-tool', client: 'client-ffffffffffffffff' }).counted, true);
assert.equal(get({ action: 'track', id: 'test-tool', client: 'short' }).ok, false);
assert.equal(get({ action: 'catalog' }).modules[0].downloads, 2);

// ratings: one per client, changeable
get({ action: 'rate', id: 'test-tool', client, stars: 5 });
get({ action: 'rate', id: 'test-tool', client: 'client-ffffffffffffffff', stars: 3 });
get({ action: 'rate', id: 'test-tool', client, stars: 4 });
assert.equal(get({ action: 'rate', id: 'test-tool', client, stars: 9 }).ok, false);
cat = get({ action: 'catalog' });
assert.equal(cat.modules[0].rating, 3.5);
assert.equal(cat.modules[0].ratingCount, 2);

// editing: version cannot go down; changed downloads go back to pending
bad(g.api_saveModule(admin, mod({ version: '0.9.0' })), 'cannot go down');
const edited = ok(g.api_saveModule(admin, mod({ version: '1.1.0', packages: [{ os: 'linux', arch: 'any', url: 'https://github.com/x/y/releases/download/v2/t.zip', sha256: 'b'.repeat(64) }] })));
assert.equal(edited.status, 'pending');
assert.equal(get({ action: 'catalog' }).modules.length, 0, 'pending modules are not listed');
ok(g.api_adminSetModuleStatus(admin, 'test-tool', 'active', ''));

// risky / banned: listed but with no downloads and a reason
bad(g.api_adminSetModuleStatus(admin, 'test-tool', 'risky', ''), 'reason');
ok(g.api_adminSetModuleStatus(admin, 'test-tool', 'risky', 'Writes outside its folder'));
let m = get({ action: 'catalog' }).modules[0];
assert.equal(m.status, 'risky'); assert.equal(m.packages.length, 0); assert.equal(m.statusReason, 'Writes outside its folder');
ok(g.api_adminSetModuleStatus(admin, 'test-tool', 'banned', 'Malware'));
assert.equal(get({ action: 'track', id: 'test-tool', client: 'client-eeeeeeeeeeeeeeee' }).ok, false);
ok(g.api_adminSetModuleStatus(admin, 'test-tool', 'active', ''));

// hide and deactivate
ok(g.api_setHidden(t, 'test-tool', true));
assert.equal(get({ action: 'catalog' }).modules.length, 0);
ok(g.api_setHidden(t, 'test-tool', false));
bad(g.api_setHidden(other, 'test-tool', true), 'not found');
ok(g.api_adminSetModuleStatus(admin, 'test-tool', 'deactivated', ''));
assert.equal(get({ action: 'catalog' }).modules.length, 0);
ok(g.api_adminSetModuleStatus(admin, 'test-tool', 'active', ''));

// banning a publisher bans all their modules in the catalog and blocks sign-in
const ot = ok(g.api_saveModule(other, mod({ id: 'other-tool', name: 'Other Tool' })));
ok(g.api_adminSetModuleStatus(admin, 'other-tool', 'active', ''));
const users = ok(g.api_adminUsers(admin));
const otherUser = users.find((u) => u.email === 'o@example.com');
ok(g.api_adminSetUserStatus(admin, otherUser.id, 'banned', 'Spam'));
m = get({ action: 'catalog' }).modules.find((x) => x.id === 'other-tool');
assert.equal(m.status, 'banned'); assert.equal(m.packages.length, 0);
bad(g.api_myModules(other), 'banned');
bad(g.api_login('o@example.com', 'password1'), 'banned');
bad(g.api_adminSetUserStatus(admin, users.find((u) => u.role === 'admin').id, 'banned', 'x'), 'cannot be banned');

// analytics for the publisher, and the audit log for admins
const a = ok(g.api_analytics(t));
assert.equal(a.modules, 1); assert.equal(a.days.length, 30); assert.equal(a.totalDownloads, 2);
assert.equal(a.days[29].downloads, 2);
assert.ok(ok(g.api_adminLog(admin)).length >= 5);
bad(g.api_adminLog(victim.token), 'Administrators only');

// logout kills the session
ok(g.api_logout(t));
bad(g.api_myModules(t), 'expired');
console.log('backend logic: all checks passed');
