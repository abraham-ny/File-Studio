// Runs Code.gs in Node against in-memory fakes of the Google services it uses. This checks the logic (validation,
// aggregation, unique counting, retention). It does NOT prove anything about the real Apps Script runtime or quotas.
const fs = require('fs'), vm = require('vm'), assert = require('assert');

function makeEnv() {
  const sheets = {};
  const mkSheet = (name) => ({
    name, data: [],
    getLastRow() { return this.data.length; },
    getRange(r, c, nr, nc) {
      const s = this;
      const chain = { setFontWeight() { return chain; } };
      return Object.assign(chain, {
        getValues: () => { const out = []; for (let i = 0; i < nr; i++) { const row = s.data[r - 1 + i] || []; out.push(Array.from({ length: nc }, (_, k) => row[c - 1 + k] === undefined ? '' : row[c - 1 + k])); } return out; },
        setValues: (v) => { v.forEach((row, i) => { s.data[r - 1 + i] = s.data[r - 1 + i] || []; row.forEach((x, k) => { s.data[r - 1 + i][c - 1 + k] = x; }); }); return chain; }
      });
    },
    setFrozenRows() {}, deleteRows(start, n) { this.data.splice(start - 1, n); }
  });
  const ss = { getSheetByName: (n) => sheets[n] || null, insertSheet: (n) => (sheets[n] = mkSheet(n)) };
  const cache = {};
  const sandbox = {
    console, JSON, Date, Math, Number, String, Array, Object, Error, RegExp, parseInt,
    Logger: { log() {} },
    SpreadsheetApp: { getActiveSpreadsheet: () => ss, openById: () => ss },
    PropertiesService: { getScriptProperties: () => ({ getProperty: () => null }) },
    LockService: { getScriptLock: () => ({ waitLock() {}, releaseLock() {} }) },
    CacheService: { getScriptCache: () => ({ get: (k) => cache[k] || null, put: (k, v) => { cache[k] = v; } }) },
    ContentService: { MimeType: { JSON: 'json' }, createTextOutput: (t) => ({ text: t, setMimeType() { return this; } }) }
  };
  vm.createContext(sandbox);
  vm.runInContext(fs.readFileSync(__dirname + '/../Code.gs', 'utf8'), sandbox);
  return { g: sandbox, sheets, run: (c) => vm.runInContext(c, sandbox) };
}

const e = makeEnv(), g = e.g;
e.run('setup()');
['RawEvents', 'DailyStats', 'MonthlyStats', 'ModuleStats', 'UpdateStats', 'VersionStats', 'PlatformStats'].forEach((n) => assert.ok(e.sheets[n], n));

const uuid = (n) => '00000000-0000-4000-8000-' + String(n).padStart(12, '0');
const post = (body) => JSON.parse(g.doPost({ postData: { contents: typeof body === 'string' ? body : JSON.stringify(body) } }).text);
const batch = (n, events, over) => Object.assign({ v: 1, client: uuid(n), app: '3.0.0-phase9', os: 'linux', tz: 'Africa/Nairobi', events }, over || {});
const run = (id, value) => ({ type: 'module_run', id, value });

// the endpoint never returns data
assert.deepStrictEqual(JSON.parse(g.doGet({}).text), { ok: true, service: 'filestudio-statistics' });

// envelope validation
assert.equal(post('nope').ok, false);
assert.equal(post(batch(1, [], { v: 2 })).ok, false);
assert.equal(post(batch(1, [], { client: 'not-a-uuid' })).ok, false);
assert.equal(post(batch(1, [], { app: '../../x' })).ok, false);
assert.equal(post(batch(1, [], { os: 'beos' })).ok, false);
assert.equal(post(batch(1, new Array(101).fill({ type: 'start' }))).ok, false);
assert.equal(post('x'.repeat(70000)).ok, false);
assert.equal(e.sheets.RawEvents.data.length, 1, 'only the header so far');

// event validation: junk is dropped, nothing else is stored from it
let r = post(batch(1, [
  { type: 'start' }, run('demo-worker', 'completed'),
  run('/home/me/secret.txt', 'completed'), run('demo-worker', 'exploded'), { type: 'filename', id: 'a', value: 'b' },
  { type: 'crash', value: 'Failed to open /home/me/a.txt' }, { type: 'crash', value: 'java.lang.IllegalStateException' },
  { type: 'update', id: 'app', value: 'ok' }, { type: 'market', id: 'demo-worker', value: 'install' }, { type: 'start', id: 'x' },
  { type: 'module_run', id: { a: 1 }, value: 'completed' }, null, 5
]));
assert.deepStrictEqual(r, { ok: true, accepted: 5 });
const raw = JSON.stringify(e.sheets.RawEvents.data);
assert.ok(!raw.includes('/home') && !raw.includes('secret'), 'no path text is ever stored');
assert.equal(post(batch(1, [{ type: 'start' }], { tz: 'a b/<script>' })).ok, true);
assert.ok(e.sheets.RawEvents.data.some((row) => row[5] === 'unknown'), 'a bad time zone becomes "unknown"');

// per-client daily cap: excess is quietly dropped (and reported as fine)
const before = e.sheets.RawEvents.data.length;
for (let i = 0; i < 25; i++) post(batch(99, new Array(100).fill({ type: 'start' })));
assert.ok(e.sheets.RawEvents.data.length - before <= 2000, 'capped at 2000 per client per day');

// aggregation with controlled days: write raw rows directly across two months
const sh = e.sheets.RawEvents;
sh.data = [sh.data[0]];
const row = (day, c, type, id, value, app, os, tz) => ['t', day, uuid(c), app || '1.0', os || 'linux', tz || 'Europe/Paris', type, id || '', value || ''];
const D = (d) => '2026-11-' + String(d).padStart(2, '0');
// client 1 active on 20 different days, client 2 on one day: monthly unique = 2, sum of daily = 21
for (let d = 1; d <= 20; d++) sh.data.push(row(D(d), 1, 'start'));
sh.data.push(row(D(5), 2, 'start', '', '', '1.1', 'windows', 'Africa/Nairobi'));
sh.data.push(row(D(5), 2, 'module_run', 'demo-worker', 'completed', '1.1', 'windows', 'Africa/Nairobi'));
sh.data.push(row(D(5), 2, 'module_run', 'demo-worker', 'failed', '1.1', 'windows', 'Africa/Nairobi'));
sh.data.push(row(D(6), 1, 'module_run', 'demo-worker', 'cancelled'));
sh.data.push(row(D(6), 1, 'market', 'demo-worker', 'install'));
sh.data.push(row(D(7), 1, 'update', 'app', 'ok'));
sh.data.push(row(D(7), 1, 'update', 'app', 'failed'));
sh.data.push(row(D(8), 1, 'crash', '', 'java.lang.RuntimeException', '1.0'));
sh.data.push(row('2026-12-02', 1, 'start'));
sh.data.push(row('2026-12-02', 3, 'start'));

const now = new Date('2026-12-14T03:00:00Z');
g.aggregate(now);
const table = (name) => e.sheets[name].data.slice(1);
const daily = Object.fromEntries(table('DailyStats').map((x) => [x[0], x]));
assert.equal(daily['2026-11-05'][1], 1 + 1, 'two installations that day');
assert.equal(daily['2026-11-05'][3], 2, 'two module runs');
assert.equal(daily['2026-11-08'][4], 1, 'one crash');
assert.equal(daily['2026-11-07'][5], 1); assert.equal(daily['2026-11-07'][6], 1);
const monthly = Object.fromEntries(table('MonthlyStats').map((x) => [x[0], x]));
assert.equal(monthly['2026-11'][1], 2, 'unique installations, not the sum of the daily counts');
assert.equal(monthly['2026-12'][1], 2);
const sumDaily = table('DailyStats').filter((x) => x[0].startsWith('2026-11')).reduce((a, x) => a + x[1], 0);
assert.ok(sumDaily > monthly['2026-11'][1], 'summing days would overcount');
const mod = table('ModuleStats').find((x) => x[0] === '2026-11' && x[1] === 'demo-worker');
assert.deepStrictEqual(mod.slice(2), [3, 1, 1, 1, 2, 1, 0]);
assert.deepStrictEqual(table('UpdateStats').find((x) => x[1] === 'app' && x[0] === '2026-11').slice(2), [1, 1]);
const ver = Object.fromEntries(table('VersionStats').filter((x) => x[0] === '2026-11').map((x) => [x[1], x]));
assert.equal(ver['1.0'][2], 1); assert.equal(ver['1.0'][3], 1); assert.equal(ver['1.1'][2], 1);
assert.ok(table('PlatformStats').some((x) => x[0] === '2026-11' && x[1] === 'windows' && x[2] === 'Africa/Nairobi' && x[3] === 1));

// re-running updates in place (no duplicate rows)
const counts = ['DailyStats', 'MonthlyStats', 'ModuleStats'].map((n) => table(n).length);
g.aggregate(now);
assert.deepStrictEqual(['DailyStats', 'MonthlyStats', 'ModuleStats'].map((n) => table(n).length), counts);

// retention: old raw rows go, but statistics already computed for them stay, and a month that is only partly kept is not rewritten
const later = new Date('2027-03-01T03:00:00Z'); // 2026-11-* is now more than 90 days back, December is partly inside
g.aggregate(later);
assert.ok(!e.sheets.RawEvents.data.some((x) => String(x[1]).startsWith('2026-11')), 'old raw events are deleted');
const monthly2 = Object.fromEntries(table('MonthlyStats').map((x) => [x[0], x]));
assert.equal(monthly2['2026-11'][1], 2, 'the old month keeps its figure');
assert.equal(monthly2['2026-12'][1], 2, 'December raw rows are still there; its row is untouched or identical');

console.log('telemetry backend: all checks passed');
