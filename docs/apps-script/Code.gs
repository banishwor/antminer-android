/**
 * Antminer Cloud Relay — Google Apps Script endpoint (reference implementation).
 *
 * Implements the wire contract the Android app already speaks:
 *
 *   GET  ?user=<name>
 *     -> { status: "success", user, canView, miners: [ row, ... ] }
 *        Rows owned by <name>, plus rows whose owner granted <name>
 *        view access in the "Grants" sheet. canView lists those owners.
 *
 *   POST { user, mode: "upsert", miners: [ row, ... ] }
 *     -> { status: "success", count }
 *        UPSERT: one row per (user, id) — both matched case-insensitively.
 *        Field-level merge: omitted/blank extended fields preserve the
 *        existing row's non-blank values so a partial/background write
 *        never wipes richer telemetry. lastUpdated is stamped server-side.
 *
 *   POST { user, action: "deleteRows", ids: [ ... ] }
 *     -> { status: "success", count }
 *        Deletes the caller's OWN rows with the given ids (case-insensitive).
 *
 * Sheet layout ("Miners" tab, header row 1) — 26 columns. The first
 * ten are the original v0.1.x layout and NEVER move; the extended
 * telemetry columns (app v0.1.6+) are appended after them:
 *   user | id | nickname | ip | hashrate5s | avgHashrate | maxTemp |
 *   maxFan | status | lastUpdated |
 *   model | firmware | uptimeSec | hwErrors | hashrate30m |
 *   idealHashrate | maxChipTemp | maxPcbTemp | fans | poolUrl |
 *   poolWorker | poolStatus | acceptedShares | rejectedShares |
 *   health | chainsJson
 *
 * Concurrency & safety:
 *   - All writes (upsert/delete/header migration) run under LockService
 *     so concurrent phones/relays cannot duplicate rows or shift indices.
 *   - String cells starting with =, +, -, @ are escaped against formula
 *     injection.
 *   - Text identifier columns (id, nickname, ip, poolWorker, firmware,
 *     model, fans, health) preserve leading zeros / dotted strings.
 *   - chainsJson values over 49,900 chars are guarded so one oversized
 *     cell cannot exceed Sheets' 50,000-char limit and abort the batch.
 *
 * Deploy: paste into the Apps Script project bound to the spreadsheet,
 * then Deploy -> Manage deployments -> Edit -> New version -> Deploy
 * (execute as Me, access: Anyone). Redeploying keeps the same /exec URL.
 */

var MINERS_SHEET = 'Miners';
var GRANTS_SHEET = 'Grants';
var MASTER_USERS = ['Master'];
var MAX_CELL_CHARS = 49900;
var LOCK_TIMEOUT_MS = 30000;
var HEADERS = ['user', 'id', 'nickname', 'ip', 'hashrate5s', 'avgHashrate',
               'maxTemp', 'maxFan', 'status', 'lastUpdated',
               'model', 'firmware', 'uptimeSec', 'hwErrors', 'hashrate30m',
               'idealHashrate', 'maxChipTemp', 'maxPcbTemp', 'fans',
               'poolUrl', 'poolWorker', 'poolStatus', 'acceptedShares',
               'rejectedShares', 'health', 'chainsJson'];

var TEXT_COLUMNS = {
  user: true, id: true, nickname: true, ip: true, model: true,
  firmware: true, fans: true, poolUrl: true, poolWorker: true,
  poolStatus: true, health: true
};

function withLock_(fn) {
  var lock = LockService.getScriptLock();
  lock.waitLock(LOCK_TIMEOUT_MS);
  try {
    return fn();
  } finally {
    lock.releaseLock();
  }
}

function minersSheet_() {
  var ss = SpreadsheetApp.getActiveSpreadsheet();
  var sheet = ss.getSheetByName(MINERS_SHEET);
  if (!sheet) {
    sheet = ss.insertSheet(MINERS_SHEET);
    sheet.appendRow(HEADERS);
    return sheet;
  }
  ensureHeaders_(sheet);
  return sheet;
}

/**
 * Extends the header row to the full HEADERS set, in place: any header
 * cell that is blank gets the header for its position. Existing header
 * text is never overwritten.
 */
function ensureHeaders_(sheet) {
  if (sheet.getLastRow() === 0) {
    sheet.appendRow(HEADERS);
    return;
  }
  var width = Math.max(sheet.getLastColumn(), HEADERS.length);
  var current = sheet.getRange(1, 1, 1, width).getValues()[0];
  var updated = current.slice(0, HEADERS.length);
  var dirty = false;
  for (var c = 0; c < HEADERS.length; c++) {
    var existing = (updated[c] === undefined || updated[c] === null) ? '' : String(updated[c]).trim();
    if (existing === '') {
      updated[c] = HEADERS[c];
      dirty = true;
    }
  }
  if (dirty) {
    sheet.getRange(1, 1, 1, HEADERS.length).setValues([updated]);
  }
}

function readRows_(sheet) {
  var values = sheet.getDataRange().getValues();
  var rows = [];
  for (var i = 1; i < values.length; i++) {
    var r = values[i];
    var row = {};
    for (var c = 0; c < HEADERS.length; c++) {
      var v = c < r.length ? r[c] : '';
      row[HEADERS[c]] = (v === undefined || v === null) ? '' : v;
    }
    row._rowIndex = i + 1; // 1-based sheet row
    rows.push(row);
  }
  return rows;
}

function publicRow_(row) {
  var out = {};
  for (var c = 0; c < HEADERS.length; c++) out[HEADERS[c]] = row[HEADERS[c]];
  return out;
}

function viewableOwners_(user) {
  var ss = SpreadsheetApp.getActiveSpreadsheet();
  var sheet = ss.getSheetByName(GRANTS_SHEET);
  var owners = [];
  var seen = {};
  if (sheet) {
    var values = sheet.getDataRange().getValues();
    for (var i = 1; i < values.length; i++) {
      if (String(values[i][1]).trim().toLowerCase() === user.toLowerCase()) {
        var owner = String(values[i][0]).trim();
        var key = owner.toLowerCase();
        if (owner && !seen[key]) {
          seen[key] = true;
          owners.push(owner);
        }
      }
    }
  }
  return owners;
}

/** Master users can view everyone's miners (see MASTER_USERS). */
function isMaster_(user) {
  var u = user.toLowerCase();
  for (var i = 0; i < MASTER_USERS.length; i++) {
    if (String(MASTER_USERS[i]).trim().toLowerCase() === u) return true;
  }
  return false;
}

function doGet(e) {
  try {
    var user = String((e && e.parameter && e.parameter.user) || '').trim();
    if (!user) return json_({ status: 'error', message: 'user is required' });

    if (isMaster_(user)) {
      var allRows = readRows_(minersSheet_());
      var seenOwners = {};
      var ownersList = [];
      allRows.forEach(function (row) {
        var owner = String(row.user).trim();
        var key = owner.toLowerCase();
        if (owner && key !== user.toLowerCase() && !seenOwners[key]) {
          seenOwners[key] = true;
          ownersList.push(owner);
        }
      });
      return json_({
        status: 'success',
        user: user,
        canView: ownersList.join(','),
        miners: allRows.map(publicRow_)
      });
    }

    var owners = viewableOwners_(user);
    var visible = owners.concat([user]).map(function (s) { return s.toLowerCase(); });
    var miners = readRows_(minersSheet_())
      .filter(function (row) {
        return visible.indexOf(String(row.user).trim().toLowerCase()) >= 0;
      })
      .map(publicRow_);

    return json_({
      status: 'success',
      user: user,
      canView: owners.join(','),
      miners: miners
    });
  } catch (err) {
    return json_({ status: 'error', message: String(err && err.message ? err.message : err) });
  }
}

function doPost(e) {
  try {
    var raw = e && e.postData && e.postData.contents;
    if (!raw) return json_({ status: 'error', message: 'empty request body' });

    var body = JSON.parse(raw);
    var user = String(body.user || '').trim();
    if (!user) return json_({ status: 'error', message: 'user is required' });

    if (body.action === 'deleteRows') {
      if (!Array.isArray(body.ids)) {
        return json_({ status: 'error', message: 'ids must be an array' });
      }
      var deleted = withLock_(function () { return deleteRows_(user, body.ids); });
      return json_({ status: 'success', count: deleted });
    }

    if (!Array.isArray(body.miners)) {
      return json_({ status: 'error', message: 'miners must be an array' });
    }
    var count = withLock_(function () { return upsertRows_(user, body.miners); });
    return json_({ status: 'success', count: count });
  } catch (err) {
    return json_({ status: 'error', message: String(err && err.message ? err.message : err) });
  }
}

/** Normalized case-insensitive row key: "<user>|<id>". */
function rowKey_(user, id) {
  return String(user || '').trim().toLowerCase() + '|' + String(id || '').trim().toLowerCase();
}

/** Payload value, or "" when the client didn't send the field at all. */
function val_(v) {
  return (v === undefined || v === null) ? '' : v;
}

/** True when a value is genuinely present (not null, undefined, or blank string). */
function isPresent_(v) {
  if (v === undefined || v === null) return false;
  if (typeof v === 'string') return v.trim() !== '';
  return true;
}

/**
 * Field-level merge helper: keeps the incoming value when present,
 * otherwise preserves the existing row's value so partial polls never
 * wipe richer telemetry from another writer.
 */
function mergeField_(incoming, existingVal) {
  if (isPresent_(incoming)) return incoming;
  return existingVal !== undefined && existingVal !== null ? existingVal : '';
}

/**
 * Neutralizes Google Sheets formula injection (=, +, -, @) and prevents
 * numeric-looking identifiers (e.g. "001", "1.10") from being coerced to numbers.
 */
function safeCell_(colName, value) {
  if (value === undefined || value === null || value === '') return '';
  if (typeof value === 'string') {
    var s = value;
    if (/^[=+\-@\t\r]/.test(s)) {
      return "'" + s;
    }
    if (TEXT_COLUMNS[colName] && /^[0-9]+(\.[0-9]+)?$/.test(s.trim())) {
      return "'" + s;
    }
    return s;
  }
  if (TEXT_COLUMNS[colName]) {
    var asText = String(value);
    if (/^[=+\-@\t\r]/.test(asText) || /^[0-9]+(\.[0-9]+)?$/.test(asText.trim())) {
      return "'" + asText;
    }
    return asText;
  }
  return value;
}

/** Merge a positive-reading numeric field: treat 0/blank as "unknown" when merging onto a richer row. */
function mergePositive_(incoming, existingVal) {
  var num = Number(incoming);
  if (isPresent_(incoming) && !isNaN(num) && num > 0) return num;
  if (isPresent_(existingVal)) return existingVal;
  return isPresent_(incoming) ? incoming : '';
}

/** One row per (user, id) case-insensitively: field-level merge in place, append when new. */
function upsertRows_(user, miners) {
  var sheet = minersSheet_();
  var rows = readRows_(sheet);
  var byKey = {};
  rows.forEach(function (row) {
    byKey[rowKey_(row.user, row.id)] = row;
  });

  var now = new Date().toISOString();
  var count = 0;
  miners.forEach(function (m) {
    if (!m || typeof m !== 'object') return;
    var id = String(m.id || '').trim();
    if (!id) return; // never write an identity-less row

    var key = rowKey_(user, id);
    var existing = byKey[key];
    var prev = existing || {};

    var incomingChains = val_(m.chainsJson);
    if (typeof incomingChains === 'string' && incomingChains.length > MAX_CELL_CHARS) {
      incomingChains = ''; // guard against 50,000-char Sheets cell limit
    }

    var rec = {
      user: user,
      id: id,
      nickname: mergeField_(m.nickname, prev.nickname),
      ip: mergeField_(m.ip, prev.ip),
      hashrate5s: mergeField_(val_(m.hashrate5s), prev.hashrate5s),
      avgHashrate: mergeField_(val_(m.avgHashrate), prev.avgHashrate),
      maxTemp: mergePositive_(val_(m.maxTemp), prev.maxTemp),
      maxFan: mergePositive_(val_(m.maxFan), prev.maxFan),
      status: mergeField_(m.status, prev.status || 'Online'),
      lastUpdated: now,
      model: mergeField_(m.model, prev.model),
      firmware: mergeField_(m.firmware, prev.firmware),
      uptimeSec: mergeField_(val_(m.uptimeSec), prev.uptimeSec),
      hwErrors: mergeField_(val_(m.hwErrors), prev.hwErrors),
      hashrate30m: mergeField_(val_(m.hashrate30m), prev.hashrate30m),
      idealHashrate: mergeField_(val_(m.idealHashrate), prev.idealHashrate),
      maxChipTemp: mergePositive_(val_(m.maxChipTemp), prev.maxChipTemp),
      maxPcbTemp: mergePositive_(val_(m.maxPcbTemp), prev.maxPcbTemp),
      fans: mergeField_(m.fans, prev.fans),
      poolUrl: mergeField_(m.poolUrl, prev.poolUrl),
      poolWorker: mergeField_(m.poolWorker, prev.poolWorker),
      poolStatus: mergeField_(m.poolStatus, prev.poolStatus),
      acceptedShares: mergeField_(val_(m.acceptedShares), prev.acceptedShares),
      rejectedShares: mergeField_(val_(m.rejectedShares), prev.rejectedShares),
      health: mergeField_(m.health, prev.health),
      chainsJson: mergeField_(incomingChains, prev.chainsJson)
    };

    var values = HEADERS.map(function (h) { return safeCell_(h, rec[h]); });
    if (existing) {
      sheet.getRange(existing._rowIndex, 1, 1, HEADERS.length).setValues([values]);
      rec._rowIndex = existing._rowIndex;
      byKey[key] = rec;
    } else {
      sheet.appendRow(values);
      rec._rowIndex = sheet.getLastRow();
      byKey[key] = rec;
    }
    count++;
  });
  return count;
}

/** Deletes the caller's own rows with the given ids (case-insensitive). Returns rows removed. */
function deleteRows_(user, ids) {
  var sheet = minersSheet_();
  var wanted = {};
  ids.forEach(function (id) {
    var norm = String(id || '').trim().toLowerCase();
    if (norm) wanted[norm] = true;
  });
  var rows = readRows_(sheet);
  var removed = 0;
  // Bottom-up so row indices stay valid while deleting.
  for (var i = rows.length - 1; i >= 0; i--) {
    var row = rows[i];
    if (String(row.user).trim().toLowerCase() === user.toLowerCase() &&
        wanted[String(row.id).trim().toLowerCase()]) {
      sheet.deleteRow(row._rowIndex);
      removed++;
    }
  }
  return removed;
}

function json_(obj) {
  return ContentService
    .createTextOutput(JSON.stringify(obj))
    .setMimeType(ContentService.MimeType.JSON);
}
