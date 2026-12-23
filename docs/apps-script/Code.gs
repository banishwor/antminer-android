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
 *        A write replaces the existing row for that machine id — omitted
 *        telemetry fields are written as "" (clear-to-unknown) so stale
 *        temps/fans/health/chains never look current under a fresh
 *        lastUpdated timestamp. lastUpdated is stamped here, server-side.
 *
 *   POST { user, action: "deleteRows", ids: [ ... ] }
 *     -> { status: "success", count }
 *        Deletes the caller's OWN rows with the given ids (case-insensitive).
 *        The app uses this to heal legacy duplicates: rows a machine
 *        accumulated under a per-device profile UUID in app versions
 *        before v0.1.5, and old worker rows after a tap-to-rename.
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
 * Packed columns (single-cell encodings the client decodes):
 *   fans       comma-separated RPMs in fan order, e.g. "5910,5880,2400"
 *   health     4 chars, 1 = healthy / 0 = not, order: hashrate,
 *              network, fans, temperature — e.g. "1101"
 *   chainsJson compact JSON array, one object per hash board:
 *              {"i","rate","ideal","freq","asics","status","chipMax",
 *               "chipMin","pcbMax","pcbMin","hw"}
 * An empty cell always means "unknown" (the miner didn't report it, or
 * the row was written by an older app version).
 *
 * Header migration: a live sheet created by an older script version
 * has only the original 10 headers. On every request this script
 * fills in any MISSING header cells with the full header set (it never
 * overwrites, moves or deletes an existing header or data cell), and
 * reads tolerate short rows — a row with only 10 cells reads its
 * extended fields as "" (unknown). Existing data is never disturbed.
 *
 * Optional "Grants" tab (header row 1): owner | viewer
 *   A row means: <viewer> may see <owner>'s miners in Remote View.
 *
 * Master users (MASTER_USERS below, default: "Master") can view
 * EVERYONE's miners in Remote View — no Grants rows needed.
 *
 * Concurrency & safety:
 *   - All writes (upsert/delete/header migration) run under LockService
 *     so concurrent phones/relays cannot duplicate rows or shift indices.
 *   - Text columns (id, health, firmware, etc.) are formatted with
 *     setNumberFormat('@') BEFORE writing so values like "1101" and
 *     "1.10" round-trip verbatim without storing a literal apostrophe.
 *   - String cells starting with =, +, -, @, tab, or CR are escaped
 *     against Google Sheets formula injection.
 *   - chainsJson values over 49,900 chars are cleared to "" so one
 *     oversized cell cannot exceed Sheets' 50,000-char limit and abort
 *     the batch.
 *
 * Deploy: paste into the Apps Script project bound to the spreadsheet,
 * then Deploy -> Web app (execute as Me, access: Anyone). The app talks
 * to the /exec URL; redeploying a new version keeps the same URL.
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

// 1-based column indices that must preserve exact text ("001", "1.10", "1101").
var TEXT_COLUMN_INDICES = [1, 2, 3, 4, 9, 11, 12, 19, 20, 21, 22, 25];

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
 * text is never overwritten — the original ten columns keep their
 * positions, so a pre-v0.1.6 sheet migrates by gaining columns 11–26.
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

/** Ensures text identifier/packed columns on a target row use plain-text format ('@'). */
function formatTextCells_(sheet, rowIndex) {
  for (var i = 0; i < TEXT_COLUMN_INDICES.length; i++) {
    sheet.getRange(rowIndex, TEXT_COLUMN_INDICES[i]).setNumberFormat('@');
  }
}

function readRows_(sheet) {
  var values = sheet.getDataRange().getValues();
  var rows = [];
  for (var i = 1; i < values.length; i++) {
    var r = values[i];
    var row = {};
    // Short rows (written before the extended columns existed) read
    // their missing trailing cells as "" — unknown, never an error.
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

/**
 * Escapes Google Sheets formula-injection prefixes (=, +, -, @, tab, CR)
 * ONLY. Plain text identifiers like "1101" or "1.10" are preserved verbatim
 * by setting setNumberFormat('@') on those columns before writing — never
 * by prepending a literal apostrophe that setValues() would store as data.
 */
function sanitizeFormula_(value) {
  if (typeof value === 'string' && /^[=+\-@\t\r]/.test(value)) {
    return "'" + value;
  }
  return value;
}

/**
 * One row per (user, id) matched case-insensitively: replace in place,
 * append only when new. Omitted/blank telemetry fields are cleared to ""
 * (unknown) rather than keeping stale values under a fresh lastUpdated.
 */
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

    var chainsJson = val_(m.chainsJson);
    if (typeof chainsJson === 'string' && chainsJson.length > MAX_CELL_CHARS) {
      chainsJson = ''; // guard against 50,000-char Sheets cell limit
    }

    // Fields the client omits (unknown readings, or a pre-v0.1.6 client)
    // are written as "" — the cell is cleared to "unknown" rather than
    // keeping a stale value from an earlier, richer write.
    var rec = {
      user: user,
      id: id,
      nickname: m.nickname || '',
      ip: m.ip || '',
      hashrate5s: val_(m.hashrate5s),
      avgHashrate: val_(m.avgHashrate),
      maxTemp: val_(m.maxTemp),
      maxFan: val_(m.maxFan),
      status: m.status || 'Online',
      lastUpdated: now,
      model: m.model || '',
      firmware: m.firmware || '',
      uptimeSec: val_(m.uptimeSec),
      hwErrors: val_(m.hwErrors),
      hashrate30m: val_(m.hashrate30m),
      idealHashrate: val_(m.idealHashrate),
      maxChipTemp: val_(m.maxChipTemp),
      maxPcbTemp: val_(m.maxPcbTemp),
      fans: m.fans || '',
      poolUrl: m.poolUrl || '',
      poolWorker: m.poolWorker || '',
      poolStatus: m.poolStatus || '',
      acceptedShares: val_(m.acceptedShares),
      rejectedShares: val_(m.rejectedShares),
      health: m.health || '',
      chainsJson: chainsJson
    };

    var values = HEADERS.map(function (h) { return sanitizeFormula_(rec[h]); });
    var key = rowKey_(user, id);
    var existing = byKey[key];
    var targetRow;
    if (existing) {
      targetRow = existing._rowIndex;
    } else {
      targetRow = Math.max(sheet.getLastRow() + 1, 2);
      byKey[key] = { _rowIndex: targetRow };
    }
    // Set plain-text format ('@') BEFORE setValues so "1101" (health),
    // "1.10" (firmware), and "001" (id) round-trip verbatim without
    // numeric coercion or a literal leading apostrophe.
    formatTextCells_(sheet, targetRow);
    sheet.getRange(targetRow, 1, 1, HEADERS.length).setValues([values]);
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
