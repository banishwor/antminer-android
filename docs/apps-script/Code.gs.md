# Google Apps Script (`Code.gs`) — Reference Copy (Pending PR Review)

> **Do not deploy until PR #1 review & merge approval.**

### Changes in this revision
- **Clear-to-unknown telemetry restored**: Omitted or blank telemetry fields are written as `""` (unknown) rather than preserving stale values under a fresh `lastUpdated` timestamp.
- **Plain-text formatting via `setNumberFormat('@')`**: Text columns (`user`, `id`, `nickname`, `ip`, `status`, `model`, `firmware`, `fans`, `poolUrl`, `poolWorker`, `poolStatus`, `health`) are formatted as `'@'` before `setValues()` so `"1101"`, `"1.10"`, and `"001"` round-trip verbatim without storing a literal apostrophe.
- **Formula-injection escaping kept**: Strings starting with `=`, `+`, `-`, `@`, `\t`, or `\r` are escaped with `'`.
- **Concurrency & safety kept**: `LockService`, `try/catch` JSON error responses, input validation (`Array.isArray`), case-insensitive `(user, id)` keys, and `chainsJson` 49,900-char limit guard.
- **No authentication required**: Kept open for now as requested.

```javascript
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
    for (var c = 0; c < HEADERS.length; c++) {
      var v = c < r.length ? r[c] : '';
      row[HEADERS[c]] = (v === undefined || v === null) ? '' : v;
    }
    row._rowIndex = i + 1;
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

function rowKey_(user, id) {
  return String(user || '').trim().toLowerCase() + '|' + String(id || '').trim().toLowerCase();
}

function val_(v) {
  return (v === undefined || v === null) ? '' : v;
}

function sanitizeFormula_(value) {
  if (typeof value === 'string' && /^[=+\-@\t\r]/.test(value)) {
    return "'" + value;
  }
  return value;
}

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
    if (!id) return;

    var chainsJson = val_(m.chainsJson);
    if (typeof chainsJson === 'string' && chainsJson.length > MAX_CELL_CHARS) {
      chainsJson = '';
    }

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
    formatTextCells_(sheet, targetRow);
    sheet.getRange(targetRow, 1, 1, HEADERS.length).setValues([values]);
    count++;
  });
  return count;
}

function deleteRows_(user, ids) {
  var sheet = minersSheet_();
  var wanted = {};
  ids.forEach(function (id) {
    var norm = String(id || '').trim().toLowerCase();
    if (norm) wanted[norm] = true;
  });
  var rows = readRows_(sheet);
  var removed = 0;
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
```
