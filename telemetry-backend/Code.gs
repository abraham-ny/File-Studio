// FileStudio anonymous statistics collector (Google Apps Script).
//
// Receives batches of events from FileStudio installations that have opted in, keeps them in RawEvents, and builds the
// aggregate sheets: DailyStats, MonthlyStats, ModuleStats, UpdateStats, VersionStats, PlatformStats.
// It stores nothing that identifies a person: no IP address (Apps Script does not even expose it), no file names, no paths.
// A public endpoint holds no secret and can be spammed, so treat every figure as indicative.

var CONFIG = {
  RETAIN_DAYS: 90,          // raw events older than this are deleted by aggregate()
  MAX_BODY: 65536,          // bytes
  MAX_EVENTS_PER_BATCH: 100,
  MAX_EVENTS_PER_CLIENT_PER_DAY: 2000,
  MAX_EVENTS_PER_DAY: 50000 // whole service; beyond this events are dropped (approximate: counted in the script cache)
};

var SHEETS = {
  RawEvents: ['received', 'day', 'client', 'app', 'os', 'tz', 'type', 'id', 'value'],
  DailyStats: ['day', 'active_installs', 'starts', 'module_runs', 'crashes', 'updates_ok', 'updates_failed'],
  MonthlyStats: ['month', 'active_installs', 'days_with_data'],
  ModuleStats: ['month', 'module', 'runs', 'completed', 'failed', 'cancelled', 'users', 'market_installs', 'market_removes'],
  UpdateStats: ['month', 'target', 'ok', 'failed'],
  VersionStats: ['month', 'app', 'active_installs', 'crashes'],
  PlatformStats: ['month', 'os', 'tz', 'active_installs']
};
var KEYS = {
  DailyStats: ['day'], MonthlyStats: ['month'], ModuleStats: ['month', 'module'], UpdateStats: ['month', 'target'],
  VersionStats: ['month', 'app'], PlatformStats: ['month', 'os', 'tz']
};

var RE = {
  uuid: /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/,
  app: /^[0-9A-Za-z][0-9A-Za-z.+\-]{0,39}$/,
  tz: /^[A-Za-z0-9_+\-]+(\/[A-Za-z0-9_+\-]+){0,2}$/,
  id: /^[a-z0-9]+(-[a-z0-9]+)*$/,
  cls: /^[A-Za-z0-9_.$]{1,100}$/
};
var OSES = ['windows', 'macos', 'linux', 'other'];

// ---------------------------------------------------------------- set up

/** Run once from the editor: creates the sheets. */
function setup() {
  var ss = spreadsheet_();
  Object.keys(SHEETS).forEach(function (name) {
    var sh = ss.getSheetByName(name) || ss.insertSheet(name);
    if (sh.getLastRow() === 0) {
      sh.getRange(1, 1, 1, SHEETS[name].length).setValues([SHEETS[name]]).setFontWeight('bold');
      sh.setFrozenRows(1);
    }
  });
  Logger.log('Sheets are ready. Run installTrigger() once so the aggregates update daily.');
}

/** Run once from the editor: runs aggregate() every day. */
function installTrigger() {
  ScriptApp.getProjectTriggers().forEach(function (t) {
    if (t.getHandlerFunction() === 'aggregate') ScriptApp.deleteTrigger(t);
  });
  ScriptApp.newTrigger('aggregate').timeBased().everyDays(1).atHour(2).create();
}

function spreadsheet_() {
  var id = PropertiesService.getScriptProperties().getProperty('SHEET_ID');
  if (id) return SpreadsheetApp.openById(id);
  var active = SpreadsheetApp.getActiveSpreadsheet();
  if (!active) throw new Error('Set the script property SHEET_ID, or create this script from the spreadsheet (Extensions > Apps Script).');
  return active;
}

function sheet_(name) {
  var sh = spreadsheet_().getSheetByName(name);
  if (!sh) throw new Error('Sheet "' + name + '" is missing. Run setup().');
  return sh;
}

// ---------------------------------------------------------------- web app

function doGet() {
  return json_({ ok: true, service: 'filestudio-statistics' }); // never returns data
}

function doPost(e) {
  try {
    var body = e && e.postData && e.postData.contents ? String(e.postData.contents) : '';
    if (!body || body.length > CONFIG.MAX_BODY) return json_({ ok: false, error: 'bad size' });
    var data;
    try { data = JSON.parse(body); } catch (err) { return json_({ ok: false, error: 'bad json' }); }
    var batch = validateBatch_(data);
    if (!batch) return json_({ ok: false, error: 'bad batch' });
    return json_(store_(batch));
  } catch (err) {
    Logger.log('statistics error: ' + err);
    return json_({ ok: false, error: 'server error' });
  }
}

function json_(o) {
  return ContentService.createTextOutput(JSON.stringify(o)).setMimeType(ContentService.MimeType.JSON);
}

/** Returns a clean batch (only whitelisted, pattern-checked fields) or null if the envelope itself is bad. */
function validateBatch_(d) {
  if (!d || typeof d !== 'object' || d.v !== 1) return null;
  if (typeof d.client !== 'string' || !RE.uuid.test(d.client)) return null;
  if (typeof d.app !== 'string' || !RE.app.test(d.app)) return null;
  if (typeof d.os !== 'string' || OSES.indexOf(d.os) < 0) return null;
  var tz = typeof d.tz === 'string' && d.tz.length <= 50 && RE.tz.test(d.tz) ? d.tz : 'unknown';
  if (!Array.isArray(d.events) || d.events.length > CONFIG.MAX_EVENTS_PER_BATCH) return null;
  var events = [];
  d.events.forEach(function (ev) {
    var c = cleanEvent_(ev);
    if (c) events.push(c);
  });
  return { client: d.client, app: d.app, os: d.os, tz: tz, events: events };
}

function cleanEvent_(ev) {
  if (!ev || typeof ev !== 'object' || typeof ev.type !== 'string') return null;
  var id = ev.id === undefined ? '' : ev.id, value = ev.value === undefined ? '' : ev.value;
  if (typeof id !== 'string' || typeof value !== 'string') return null;
  var okId = id.length <= 64 && RE.id.test(id);
  var good;
  switch (ev.type) {
    case 'start': good = id === '' && value === ''; break;
    case 'module_run': good = okId && ['completed', 'failed', 'cancelled'].indexOf(value) >= 0; break;
    case 'market': good = okId && ['install', 'remove'].indexOf(value) >= 0; break;
    case 'update': good = (id === 'app' || okId) && ['ok', 'failed'].indexOf(value) >= 0; break;
    case 'crash': good = id === '' && RE.cls.test(value); break;
    default: good = false;
  }
  return good ? { type: ev.type, id: id, value: value } : null;
}

function store_(batch) {
  var now = new Date();
  var day = now.toISOString().slice(0, 10);
  var cache = CacheService.getScriptCache();
  var n = batch.events.length;
  if (n === 0) return { ok: true, accepted: 0 };
  var perClient = bump_(cache, 'c:' + batch.client + ':' + day, n);
  var overall = bump_(cache, 'all:' + day, n);
  if (perClient > CONFIG.MAX_EVENTS_PER_CLIENT_PER_DAY || overall > CONFIG.MAX_EVENTS_PER_DAY) {
    return { ok: true, accepted: 0 }; // reported as fine so a well-behaved client clears its queue and does not retry forever
  }
  var received = now.toISOString();
  var rows = batch.events.map(function (ev) {
    return [received, day, batch.client, batch.app, batch.os, batch.tz, ev.type, ev.id, ev.value];
  });
  var lock = LockService.getScriptLock();
  lock.waitLock(20000);
  try {
    var sh = sheet_('RawEvents');
    sh.getRange(sh.getLastRow() + 1, 1, rows.length, SHEETS.RawEvents.length).setValues(rows);
  } finally {
    lock.releaseLock();
  }
  return { ok: true, accepted: rows.length };
}

function bump_(cache, key, by) {
  var cur = parseInt(cache.get(key) || '0', 10) + by;
  cache.put(key, String(cur), 21600);
  return cur;
}

// ---------------------------------------------------------------- aggregation

/** Rebuilds the statistics from RawEvents and deletes raw events older than RETAIN_DAYS. Runs daily from the trigger. */
function aggregate(nowOverride) {
  var now = nowOverride || new Date();
  var lock = LockService.getScriptLock();
  lock.waitLock(60000);
  try {
    var raw = readRaw_();
    var computed = compute_(raw, now);
    Object.keys(computed).forEach(function (name) { upsert_(name, computed[name]); });
    purge_(now);
  } finally {
    lock.releaseLock();
  }
}

function readRaw_() {
  var sh = sheet_('RawEvents');
  var last = sh.getLastRow();
  if (last < 2) return [];
  return sh.getRange(2, 1, last - 1, SHEETS.RawEvents.length).getValues().map(function (v) {
    return { day: String(v[1]), client: String(v[2]), app: String(v[3]), os: String(v[4]), tz: String(v[5]),
      type: String(v[6]), id: String(v[7]), value: String(v[8]) };
  });
}

function addDays_(isoDay, n) {
  var d = new Date(isoDay + 'T00:00:00Z');
  d.setUTCDate(d.getUTCDate() + n);
  return d.toISOString().slice(0, 10);
}

/**
 * Pure function: raw rows in, aggregate rows out.
 * Daily figures come from each day's own events. Monthly figures are unique installations counted over the whole month
 * from the ids themselves; they are never a sum of daily figures (an installation active on 20 days is one, not 20).
 * A month is only rebuilt if all of it is still inside the retention window, so purging never makes an old month wrong.
 */
function compute_(raw, now) {
  var today = now.toISOString().slice(0, 10);
  var oldestKept = addDays_(today, -CONFIG.RETAIN_DAYS);
  var days = {}, months = {};
  function set_(o, k) { return o[k] || (o[k] = {}); }

  raw.forEach(function (r) {
    var month = r.day.slice(0, 7);
    var d = days[r.day] = days[r.day] || { clients: {}, starts: 0, runs: 0, crashes: 0, okU: 0, badU: 0 };
    d.clients[r.client] = true;
    if (r.type === 'start') d.starts++;
    if (r.type === 'module_run') d.runs++;
    if (r.type === 'crash') d.crashes++;
    if (r.type === 'update') { if (r.value === 'ok') d.okU++; else d.badU++; }

    var m = months[month] = months[month] || { clients: {}, days: {}, modules: {}, updates: {}, versions: {}, platforms: {} };
    m.clients[r.client] = true;
    m.days[r.day] = true;
    set_(m.versions, r.app).clients = set_(m.versions, r.app).clients || {};
    m.versions[r.app].clients[r.client] = true;
    if (r.type === 'crash') m.versions[r.app].crashes = (m.versions[r.app].crashes || 0) + 1;
    var pk = r.os + '\u0000' + r.tz;
    m.platforms[pk] = m.platforms[pk] || {};
    m.platforms[pk][r.client] = true;
    if (r.type === 'module_run' || r.type === 'market') {
      var mod = m.modules[r.id] = m.modules[r.id] || { runs: 0, completed: 0, failed: 0, cancelled: 0, users: {}, inst: 0, rem: 0 };
      if (r.type === 'module_run') { mod.runs++; mod[r.value]++; mod.users[r.client] = true; }
      else if (r.value === 'install') mod.inst++; else mod.rem++;
    }
    if (r.type === 'update') {
      var u = m.updates[r.id] = m.updates[r.id] || { ok: 0, failed: 0 };
      if (r.value === 'ok') u.ok++; else u.failed++;
    }
  });

  var out = { DailyStats: [], MonthlyStats: [], ModuleStats: [], UpdateStats: [], VersionStats: [], PlatformStats: [] };
  Object.keys(days).sort().forEach(function (day) {
    if (day < oldestKept) return;
    var d = days[day];
    out.DailyStats.push([day, Object.keys(d.clients).length, d.starts, d.runs, d.crashes, d.okU, d.badU]);
  });
  Object.keys(months).sort().forEach(function (month) {
    if (month + '-01' < oldestKept) return; // part of this month may already be purged
    var m = months[month];
    out.MonthlyStats.push([month, Object.keys(m.clients).length, Object.keys(m.days).length]);
    Object.keys(m.modules).sort().forEach(function (id) {
      var x = m.modules[id];
      out.ModuleStats.push([month, id, x.runs, x.completed, x.failed, x.cancelled, Object.keys(x.users).length, x.inst, x.rem]);
    });
    Object.keys(m.updates).sort().forEach(function (t) { out.UpdateStats.push([month, t, m.updates[t].ok, m.updates[t].failed]); });
    Object.keys(m.versions).sort().forEach(function (v) {
      out.VersionStats.push([month, v, Object.keys(m.versions[v].clients).length, m.versions[v].crashes || 0]);
    });
    Object.keys(m.platforms).sort().forEach(function (p) {
      var parts = p.split('\u0000');
      out.PlatformStats.push([month, parts[0], parts[1], Object.keys(m.platforms[p]).length]);
    });
  });
  return out;
}

function upsert_(name, rows) {
  if (!rows.length) return;
  var sh = sheet_(name);
  var width = SHEETS[name].length, nk = KEYS[name].length;
  var last = sh.getLastRow();
  var index = {};
  if (last >= 2) {
    sh.getRange(2, 1, last - 1, nk).getValues().forEach(function (v, i) { index[v.map(String).join('\u0000')] = i + 2; });
  }
  var append = [];
  rows.forEach(function (row) {
    var key = row.slice(0, nk).map(String).join('\u0000');
    if (index[key]) sh.getRange(index[key], 1, 1, width).setValues([row]);
    else append.push(row);
  });
  if (append.length) sh.getRange(sh.getLastRow() + 1, 1, append.length, width).setValues(append);
}

function purge_(now) {
  var cutoff = addDays_(now.toISOString().slice(0, 10), -CONFIG.RETAIN_DAYS);
  var sh = sheet_('RawEvents');
  var last = sh.getLastRow();
  if (last < 2) return;
  var days = sh.getRange(2, 2, last - 1, 1).getValues();
  var n = 0;
  while (n < days.length && String(days[n][0]) < cutoff) n++; // rows are appended in time order
  if (n > 0) sh.deleteRows(2, n);
}
