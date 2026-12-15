/**
 * FileStudio Marketplace backend (version 1) - Google Apps Script web app.
 *
 * - Publishers register with an email and password, submit module metadata and see analytics.
 * - Admins ban, mark risky, deactivate or approve modules and ban publishers.
 * - FileStudio reads GET ?action=catalog (public fields only; the sheet itself stays private) and
 *   reports downloads/ratings with GET ?action=track and ?action=rate.
 *
 * Security is deliberately basic in this first version (see README.md, "Known limits").
 * Setup: see README.md. Run setup() once from the editor, then makeAdmin('you@example.com') after registering.
 */

var CONFIG = {
  // false: new modules, and changed packages, wait in "pending" until an admin approves them.
  AUTO_APPROVE: false,
  SESSION_DAYS: 7,
  MAX_FAILED_LOGINS: 5,
  LOCK_MINUTES: 15,
  PASSWORD_ROUNDS: 1000,
  MAX_MODULES_PER_PUBLISHER: 50,
  CATEGORIES: ['File tools', 'Organize', 'Scan and analyze', 'Archives', 'Cleanup', 'Network', 'Developer', 'Other']
};

var SHEETS = {
  Users: ['id', 'email', 'displayName', 'passHash', 'salt', 'role', 'status', 'statusReason', 'createdAt', 'lastLogin', 'failed', 'lockedUntil'],
  Sessions: ['tokenHash', 'userId', 'expires'],
  Modules: ['id', 'ownerId', 'name', 'version', 'description', 'category', 'iconUrl', 'homepageUrl', 'license', 'changelog',
    'minimumShellVersion', 'tags', 'packages', 'status', 'statusReason', 'hidden', 'downloads', 'ratingSum', 'ratingCount', 'createdAt', 'updatedAt'],
  Ratings: ['moduleId', 'clientId', 'stars', 'time'],
  Events: ['time', 'moduleId', 'type', 'clientId'],
  AuditLog: ['time', 'adminId', 'action', 'target', 'detail']
};

// ---------------------------------------------------------------- setup

function setup() {
  var ss = spreadsheet_();
  Object.keys(SHEETS).forEach(function (name) {
    var sh = ss.getSheetByName(name) || ss.insertSheet(name);
    var header = SHEETS[name];
    sh.getRange(1, 1, 1, header.length).setValues([header]).setFontWeight('bold');
    sh.setFrozenRows(1);
  });
  var first = ss.getSheetByName('Sheet1');
  if (first && ss.getSheets().length > 1 && first.getLastRow() === 0) ss.deleteSheet(first);
  Logger.log('Sheets are ready.');
}

/** Run from the editor after the person has registered: makeAdmin('you@example.com'). */
function makeAdmin(email) {
  var u = findUserByEmail_(email);
  if (!u) throw new Error('No user with that email. Register first.');
  update_('Users', u._row, { role: 'admin' });
  Logger.log(email + ' is now an admin.');
}

function spreadsheet_() {
  var id = PropertiesService.getScriptProperties().getProperty('SHEET_ID');
  if (id) return SpreadsheetApp.openById(id);
  var active = SpreadsheetApp.getActiveSpreadsheet();
  if (!active) throw new Error('Set the script property SHEET_ID, or create this script from the spreadsheet (Extensions > Apps Script).');
  return active;
}

// ---------------------------------------------------------------- sheet helpers

function sheet_(name) {
  var sh = spreadsheet_().getSheetByName(name);
  if (!sh) throw new Error('Sheet "' + name + '" is missing. Run setup().');
  return sh;
}

function rows_(name) {
  var sh = sheet_(name);
  var last = sh.getLastRow();
  if (last < 2) return [];
  var header = SHEETS[name];
  var values = sh.getRange(2, 1, last - 1, header.length).getValues();
  return values.map(function (v, i) {
    var o = { _row: i + 2 };
    header.forEach(function (h, c) { o[h] = v[c]; });
    return o;
  });
}

function append_(name, obj) {
  sheet_(name).appendRow(SHEETS[name].map(function (h) { return obj[h] === undefined ? '' : obj[h]; }));
}

function update_(name, row, fields) {
  var header = SHEETS[name];
  var sh = sheet_(name);
  Object.keys(fields).forEach(function (k) {
    var c = header.indexOf(k);
    if (c >= 0) sh.getRange(row, c + 1).setValue(fields[k]);
  });
}

function withLock_(fn) {
  var lock = LockService.getScriptLock();
  lock.waitLock(20000);
  try { return fn(); } finally { lock.releaseLock(); }
}

function now_() { return new Date().toISOString(); }

function findUserByEmail_(email) {
  email = String(email || '').trim().toLowerCase();
  var all = rows_('Users');
  for (var i = 0; i < all.length; i++) if (String(all[i].email).toLowerCase() === email) return all[i];
  return null;
}

function findUserById_(id) {
  var all = rows_('Users');
  for (var i = 0; i < all.length; i++) if (all[i].id === id) return all[i];
  return null;
}

function findModule_(id) {
  var all = rows_('Modules');
  for (var i = 0; i < all.length; i++) if (all[i].id === id) return all[i];
  return null;
}

// ---------------------------------------------------------------- crypto and sessions

function hex_(bytes) {
  return bytes.map(function (b) { return ('0' + (b & 0xff).toString(16)).slice(-2); }).join('');
}

function sha256_(text) {
  return hex_(Utilities.computeDigest(Utilities.DigestAlgorithm.SHA_256, text, Utilities.Charset.UTF_8));
}

function hashPassword_(password, salt) {
  var h = salt + password;
  for (var i = 0; i < CONFIG.PASSWORD_ROUNDS; i++) h = sha256_(h + salt + password);
  return h;
}

function randomToken_() { return Utilities.getUuid().replace(/-/g, '') + Utilities.getUuid().replace(/-/g, ''); }

function constantEquals_(a, b) {
  a = String(a); b = String(b);
  if (a.length !== b.length) return false;
  var r = 0;
  for (var i = 0; i < a.length; i++) r |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return r === 0;
}

function newSession_(user) {
  var token = randomToken_();
  append_('Sessions', { tokenHash: sha256_(token), userId: user.id, expires: new Date(Date.now() + CONFIG.SESSION_DAYS * 86400000).toISOString() });
  return token;
}

function auth_(token, needAdmin) {
  if (!token) throw new Error('Please sign in.');
  var h = sha256_(String(token));
  var s = rows_('Sessions');
  for (var i = 0; i < s.length; i++) {
    if (constantEquals_(s[i].tokenHash, h)) {
      if (new Date(s[i].expires).getTime() < Date.now()) throw new Error('Your session expired. Please sign in again.');
      var user = findUserById_(s[i].userId);
      if (!user) throw new Error('Please sign in.');
      if (user.status === 'banned') throw new Error('This account has been banned' + (user.statusReason ? ': ' + user.statusReason : '.'));
      if (needAdmin && user.role !== 'admin') throw new Error('Administrators only.');
      return user;
    }
  }
  throw new Error('Please sign in.');
}

function publicUser_(u) {
  return { id: u.id, email: u.email, displayName: u.displayName, role: u.role, status: u.status };
}

// ---------------------------------------------------------------- web app entry points

function doGet(e) {
  var p = (e && e.parameter) || {};
  switch (p.action) {
    case 'catalog': return json_(catalog_());
    case 'track': return json_(track_(p.id, p.client));
    case 'rate': return json_(rate_(p.id, p.client, p.stars));
    case 'ping': return json_({ ok: true, schema_version: 1 });
  }
  return HtmlService.createHtmlOutputFromFile('Index')
    .setTitle('FileStudio Marketplace')
    .addMetaTag('viewport', 'width=device-width, initial-scale=1')
    .setXFrameOptionsMode(HtmlService.XFrameOptionsMode.DEFAULT);
}

function json_(obj) {
  return ContentService.createTextOutput(JSON.stringify(obj)).setMimeType(ContentService.MimeType.JSON);
}

/** Wraps every function the page calls so errors reach it as text, never as a stack trace. */
function call_(fn) {
  try { return { ok: true, data: fn() }; } catch (err) { return { ok: false, error: String(err && err.message ? err.message : err) }; }
}

// ---------------------------------------------------------------- public catalog

function catalog_() {
  var cache = CacheService.getScriptCache();
  var cached = cache.get('catalog');
  if (cached) return JSON.parse(cached);
  var users = {};
  rows_('Users').forEach(function (u) { users[u.id] = u; });
  var out = [];
  rows_('Modules').forEach(function (m) {
    var owner = users[m.ownerId];
    if (!owner || m.hidden === true || m.hidden === 'TRUE') return;
    var status = m.status, reason = m.statusReason;
    if (status === 'pending' || status === 'deactivated') return;
    if (owner.status === 'banned') { status = 'banned'; reason = 'The publisher was banned.'; }
    var blocked = status === 'banned' || status === 'risky';
    out.push({
      id: m.id, name: m.name, version: m.version, description: m.description, category: m.category,
      publisher: owner.displayName, iconUrl: m.iconUrl || '', homepageUrl: m.homepageUrl || '', license: m.license || '',
      changelog: m.changelog || '', minimumShellVersion: m.minimumShellVersion || '', tags: m.tags ? String(m.tags).split(',') : [],
      packages: blocked ? [] : parseJson_(m.packages, []),
      downloads: Number(m.downloads) || 0,
      rating: Number(m.ratingCount) > 0 ? Math.round((Number(m.ratingSum) / Number(m.ratingCount)) * 10) / 10 : 0,
      ratingCount: Number(m.ratingCount) || 0,
      status: status, statusReason: reason || '', updatedAt: m.updatedAt
    });
  });
  var result = { schema_version: 1, generated: now_(), modules: out };
  var text = JSON.stringify(result);
  if (text.length < 90000) cache.put('catalog', text, 300);
  return result;
}

function clearCatalogCache_() { CacheService.getScriptCache().remove('catalog'); }

function parseJson_(text, fallback) {
  try { return JSON.parse(text); } catch (e) { return fallback; }
}

function validClient_(c) { return /^[A-Za-z0-9-]{16,64}$/.test(String(c || '')); }

function track_(id, client) {
  if (!validClient_(client) || !/^[a-z0-9-]{3,64}$/.test(String(id || ''))) return { ok: false };
  var cache = CacheService.getScriptCache();
  var key = 'dl:' + id + ':' + client;
  if (cache.get(key)) return { ok: true, counted: false };
  return withLock_(function () {
    var m = findModule_(id);
    if (!m || m.status === 'banned' || m.status === 'pending') return { ok: false };
    update_('Modules', m._row, { downloads: (Number(m.downloads) || 0) + 1 });
    append_('Events', { time: now_(), moduleId: id, type: 'download', clientId: client });
    cache.put(key, '1', 21600);
    clearCatalogCache_();
    return { ok: true, counted: true };
  });
}

function rate_(id, client, stars) {
  stars = Number(stars);
  if (!validClient_(client) || !(stars >= 1 && stars <= 5) || stars % 1 !== 0) return { ok: false };
  return withLock_(function () {
    var m = findModule_(id);
    if (!m || m.status !== 'active') return { ok: false };
    var ratings = rows_('Ratings');
    var found = null;
    for (var i = 0; i < ratings.length; i++) if (ratings[i].moduleId === id && ratings[i].clientId === client) found = ratings[i];
    var sum = Number(m.ratingSum) || 0, count = Number(m.ratingCount) || 0;
    if (found) {
      sum += stars - Number(found.stars);
      update_('Ratings', found._row, { stars: stars, time: now_() });
    } else {
      sum += stars; count += 1;
      append_('Ratings', { moduleId: id, clientId: client, stars: stars, time: now_() });
    }
    update_('Modules', m._row, { ratingSum: sum, ratingCount: count });
    clearCatalogCache_();
    return { ok: true };
  });
}

// ---------------------------------------------------------------- accounts (called from the page)

function api_register(email, password, displayName) {
  return call_(function () {
    email = String(email || '').trim().toLowerCase();
    displayName = String(displayName || '').trim();
    if (!/^[^@\s]{1,64}@[^@\s]{1,255}\.[^@\s]{2,}$/.test(email) || email.length > 254) throw new Error('Enter a valid email address.');
    if (String(password || '').length < 8 || String(password).length > 200) throw new Error('The password needs at least 8 characters.');
    if (displayName.length < 2 || displayName.length > 40) throw new Error('The publisher name needs 2 to 40 characters.');
    return withLock_(function () {
      if (findUserByEmail_(email)) throw new Error('That email is already registered.');
      var taken = rows_('Users').some(function (u) { return String(u.displayName).toLowerCase() === displayName.toLowerCase(); });
      if (taken) throw new Error('That publisher name is already used.');
      var salt = randomToken_().slice(0, 32);
      var user = { id: 'u' + Utilities.getUuid().replace(/-/g, '').slice(0, 16), email: email, displayName: displayName,
        passHash: hashPassword_(password, salt), salt: salt, role: 'publisher', status: 'active', statusReason: '',
        createdAt: now_(), lastLogin: now_(), failed: 0, lockedUntil: '' };
      append_('Users', user);
      return { token: newSession_(user), user: publicUser_(user) };
    });
  });
}

function api_login(email, password) {
  return call_(function () {
    return withLock_(function () {
      var u = findUserByEmail_(email);
      var generic = 'The email or password is not right.';
      if (!u) throw new Error(generic);
      if (u.lockedUntil && new Date(u.lockedUntil).getTime() > Date.now()) throw new Error('Too many wrong passwords. Try again in a few minutes.');
      if (!constantEquals_(hashPassword_(String(password || ''), u.salt), u.passHash)) {
        var failed = (Number(u.failed) || 0) + 1;
        var f = { failed: failed };
        if (failed >= CONFIG.MAX_FAILED_LOGINS) { f.failed = 0; f.lockedUntil = new Date(Date.now() + CONFIG.LOCK_MINUTES * 60000).toISOString(); }
        update_('Users', u._row, f);
        throw new Error(generic);
      }
      if (u.status === 'banned') throw new Error('This account has been banned' + (u.statusReason ? ': ' + u.statusReason : '.'));
      update_('Users', u._row, { failed: 0, lockedUntil: '', lastLogin: now_() });
      return { token: newSession_(u), user: publicUser_(u) };
    });
  });
}

function api_logout(token) {
  return call_(function () {
    var h = sha256_(String(token || ''));
    withLock_(function () {
      rows_('Sessions').forEach(function (s) { if (s.tokenHash === h) update_('Sessions', s._row, { expires: new Date(0).toISOString() }); });
    });
    return true;
  });
}

function api_me(token) { return call_(function () { return publicUser_(auth_(token)); }); }

// ---------------------------------------------------------------- publisher

function toModuleView_(m, owner) {
  return {
    id: m.id, name: m.name, version: m.version, description: m.description, category: m.category, iconUrl: m.iconUrl,
    homepageUrl: m.homepageUrl, license: m.license, changelog: m.changelog, minimumShellVersion: m.minimumShellVersion,
    tags: m.tags, packages: parseJson_(m.packages, []), status: m.status, statusReason: m.statusReason,
    hidden: m.hidden === true || m.hidden === 'TRUE', downloads: Number(m.downloads) || 0,
    rating: Number(m.ratingCount) > 0 ? Math.round((Number(m.ratingSum) / Number(m.ratingCount)) * 10) / 10 : 0,
    ratingCount: Number(m.ratingCount) || 0, createdAt: m.createdAt, updatedAt: m.updatedAt,
    publisher: owner ? owner.displayName : '', ownerEmail: owner ? owner.email : ''
  };
}

function api_myModules(token) {
  return call_(function () {
    var u = auth_(token);
    return rows_('Modules').filter(function (m) { return m.ownerId === u.id; }).map(function (m) { return toModuleView_(m, u); });
  });
}

function versionParts_(v) { return String(v).split('.').map(Number); }
function versionCompare_(a, b) {
  var x = versionParts_(a), y = versionParts_(b);
  for (var i = 0; i < 3; i++) if (x[i] !== y[i]) return x[i] < y[i] ? -1 : 1;
  return 0;
}

function httpsUrl_(value, label, required) {
  value = String(value || '').trim();
  if (!value) { if (required) throw new Error(label + ' is required.'); return ''; }
  if (!/^https:\/\/[^\s"'<>]{4,500}$/.test(value)) throw new Error(label + ' must be an https:// address.');
  return value;
}

function validateModule_(input) {
  var m = {};
  m.id = String(input.id || '').trim().toLowerCase();
  if (!/^[a-z0-9]+(-[a-z0-9]+)*$/.test(m.id) || m.id.length < 3 || m.id.length > 64) throw new Error('The module id must be 3 to 64 characters: lowercase letters and digits separated by single dashes. It must match the id in module.json.');
  m.name = String(input.name || '').trim();
  if (m.name.length < 2 || m.name.length > 60) throw new Error('The name needs 2 to 60 characters.');
  m.version = String(input.version || '').trim();
  if (!/^(0|[1-9]\d{0,5})\.(0|[1-9]\d{0,5})\.(0|[1-9]\d{0,5})$/.test(m.version)) throw new Error('The version must look like 1.2.3.');
  m.description = String(input.description || '').trim();
  if (m.description.length < 10 || m.description.length > 1000) throw new Error('The description needs 10 to 1000 characters.');
  m.category = String(input.category || '').trim();
  if (CONFIG.CATEGORIES.indexOf(m.category) < 0) throw new Error('Choose a category.');
  m.iconUrl = httpsUrl_(input.iconUrl, 'The icon address', false);
  m.homepageUrl = httpsUrl_(input.homepageUrl, 'The website address', false);
  m.license = String(input.license || '').trim().slice(0, 60);
  m.changelog = String(input.changelog || '').trim().slice(0, 1000);
  m.minimumShellVersion = String(input.minimumShellVersion || '').trim();
  if (m.minimumShellVersion && !/^\d{1,6}\.\d{1,6}\.\d{1,6}$/.test(m.minimumShellVersion)) throw new Error('The minimum FileStudio version must look like 3.0.0.');
  m.tags = String(input.tags || '').split(',').map(function (t) { return t.trim().toLowerCase(); }).filter(function (t) { return /^[a-z0-9 -]{1,24}$/.test(t); }).slice(0, 8).join(',');
  var pk = input.packages;
  if (!Array.isArray(pk) || pk.length < 1 || pk.length > 6) throw new Error('Add at least one download (one per system).');
  var seen = {};
  m.packages = pk.map(function (p) {
    var os = String(p.os || ''), arch = String(p.arch || 'any');
    if (['windows', 'linux', 'macos'].indexOf(os) < 0) throw new Error('Unknown system "' + os + '".');
    if (['amd64', 'arm64', 'any'].indexOf(arch) < 0) throw new Error('Unknown architecture "' + arch + '".');
    if (seen[os + '/' + arch]) throw new Error('Two downloads for ' + os + '/' + arch + '.');
    seen[os + '/' + arch] = true;
    var sha = String(p.sha256 || '').trim().toLowerCase();
    if (!/^[0-9a-f]{64}$/.test(sha)) throw new Error('The SHA-256 for ' + os + ' must be 64 hex characters.');
    var size = Number(p.size) || 0;
    if (size < 0 || size > 536870912) throw new Error('The size for ' + os + ' is not valid.');
    return { os: os, arch: arch, url: httpsUrl_(p.url, 'The download address for ' + os, true), sha256: sha, size: size };
  });
  return m;
}

function api_saveModule(token, input) {
  return call_(function () {
    var u = auth_(token);
    var v = validateModule_(input || {});
    return withLock_(function () {
      var existing = findModule_(v.id);
      var fields = { name: v.name, version: v.version, description: v.description, category: v.category, iconUrl: v.iconUrl,
        homepageUrl: v.homepageUrl, license: v.license, changelog: v.changelog, minimumShellVersion: v.minimumShellVersion,
        tags: v.tags, packages: JSON.stringify(v.packages), updatedAt: now_() };
      if (existing) {
        if (existing.ownerId !== u.id) throw new Error('That module id belongs to another publisher.');
        if (versionCompare_(v.version, existing.version) < 0) throw new Error('The version cannot go down (currently ' + existing.version + ').');
        if ((existing.status === 'active') && !CONFIG.AUTO_APPROVE && existing.packages !== fields.packages) fields.status = 'pending';
        update_('Modules', existing._row, fields);
      } else {
        var mine = rows_('Modules').filter(function (m) { return m.ownerId === u.id; }).length;
        if (mine >= CONFIG.MAX_MODULES_PER_PUBLISHER) throw new Error('You reached the limit of ' + CONFIG.MAX_MODULES_PER_PUBLISHER + ' modules.');
        fields.id = v.id; fields.ownerId = u.id; fields.status = CONFIG.AUTO_APPROVE ? 'active' : 'pending';
        fields.statusReason = ''; fields.hidden = false; fields.downloads = 0; fields.ratingSum = 0; fields.ratingCount = 0; fields.createdAt = now_();
        append_('Modules', fields);
      }
      clearCatalogCache_();
      return toModuleView_(findModule_(v.id), u);
    });
  });
}

function api_setHidden(token, id, hidden) {
  return call_(function () {
    var u = auth_(token);
    return withLock_(function () {
      var m = findModule_(id);
      if (!m || m.ownerId !== u.id) throw new Error('Module not found.');
      update_('Modules', m._row, { hidden: hidden === true });
      clearCatalogCache_();
      return true;
    });
  });
}

function api_analytics(token) {
  return call_(function () {
    var u = auth_(token);
    var mine = rows_('Modules').filter(function (m) { return m.ownerId === u.id; });
    var ids = {};
    mine.forEach(function (m) { ids[m.id] = true; });
    var days = [], index = {};
    for (var i = 29; i >= 0; i--) {
      var d = new Date(Date.now() - i * 86400000).toISOString().slice(0, 10);
      index[d] = days.length; days.push({ day: d, downloads: 0 });
    }
    var per = {};
    rows_('Events').forEach(function (ev) {
      if (!ids[ev.moduleId] || ev.type !== 'download') return;
      var day = new Date(ev.time).toISOString().slice(0, 10);
      if (index[day] !== undefined) {
        days[index[day]].downloads++;
        per[ev.moduleId] = (per[ev.moduleId] || 0) + 1;
      }
    });
    var totalDownloads = 0, ratingSum = 0, ratingCount = 0;
    var table = mine.map(function (m) {
      totalDownloads += Number(m.downloads) || 0; ratingSum += Number(m.ratingSum) || 0; ratingCount += Number(m.ratingCount) || 0;
      return { id: m.id, name: m.name, status: m.status, downloads: Number(m.downloads) || 0, last30: per[m.id] || 0,
        rating: Number(m.ratingCount) > 0 ? Math.round(Number(m.ratingSum) / Number(m.ratingCount) * 10) / 10 : 0, ratingCount: Number(m.ratingCount) || 0 };
    });
    return { totalDownloads: totalDownloads, modules: mine.length, averageRating: ratingCount ? Math.round(ratingSum / ratingCount * 10) / 10 : 0,
      ratingCount: ratingCount, days: days, table: table };
  });
}

// ---------------------------------------------------------------- admin

function audit_(admin, action, target, detail) {
  append_('AuditLog', { time: now_(), adminId: admin.id, action: action, target: target, detail: detail || '' });
}

function api_adminOverview(token) {
  return call_(function () {
    auth_(token, true);
    var users = rows_('Users'), mods = rows_('Modules');
    var count = function (list, key, value) { return list.filter(function (x) { return x[key] === value; }).length; };
    return {
      users: users.length, bannedUsers: count(users, 'status', 'banned'), modules: mods.length,
      pending: count(mods, 'status', 'pending'), active: count(mods, 'status', 'active'), risky: count(mods, 'status', 'risky'),
      banned: count(mods, 'status', 'banned'), deactivated: count(mods, 'status', 'deactivated'),
      downloads: mods.reduce(function (s, m) { return s + (Number(m.downloads) || 0); }, 0),
      autoApprove: CONFIG.AUTO_APPROVE
    };
  });
}

function api_adminModules(token) {
  return call_(function () {
    auth_(token, true);
    var users = {};
    rows_('Users').forEach(function (u) { users[u.id] = u; });
    return rows_('Modules').map(function (m) { return toModuleView_(m, users[m.ownerId]); });
  });
}

function api_adminSetModuleStatus(token, id, status, reason) {
  return call_(function () {
    var admin = auth_(token, true);
    if (['pending', 'active', 'risky', 'banned', 'deactivated'].indexOf(status) < 0) throw new Error('Unknown status.');
    reason = String(reason || '').trim().slice(0, 300);
    if ((status === 'risky' || status === 'banned') && !reason) throw new Error('Give a reason; it is shown to users.');
    return withLock_(function () {
      var m = findModule_(id);
      if (!m) throw new Error('Module not found.');
      update_('Modules', m._row, { status: status, statusReason: reason });
      audit_(admin, 'module ' + status, id, reason);
      clearCatalogCache_();
      return true;
    });
  });
}

function api_adminUsers(token) {
  return call_(function () {
    auth_(token, true);
    var mods = rows_('Modules');
    return rows_('Users').map(function (u) {
      return { id: u.id, email: u.email, displayName: u.displayName, role: u.role, status: u.status, statusReason: u.statusReason,
        createdAt: u.createdAt, lastLogin: u.lastLogin, modules: mods.filter(function (m) { return m.ownerId === u.id; }).length };
    });
  });
}

function api_adminSetUserStatus(token, userId, status, reason) {
  return call_(function () {
    var admin = auth_(token, true);
    if (['active', 'banned'].indexOf(status) < 0) throw new Error('Unknown status.');
    reason = String(reason || '').trim().slice(0, 300);
    if (status === 'banned' && !reason) throw new Error('Give a reason.');
    return withLock_(function () {
      var u = findUserById_(userId);
      if (!u) throw new Error('User not found.');
      if (u.role === 'admin') throw new Error('Administrators cannot be banned here.');
      update_('Users', u._row, { status: status, statusReason: reason });
      audit_(admin, 'user ' + status, u.email, reason);
      clearCatalogCache_();
      return true;
    });
  });
}

function api_adminLog(token) {
  return call_(function () {
    auth_(token, true);
    return rows_('AuditLog').slice(-200).reverse();
  });
}
