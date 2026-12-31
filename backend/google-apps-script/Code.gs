/** Lorekeeper feedback integration for a spreadsheet-bound Apps Script web app. */
const REPORT_COLUMNS = [
  'Report ID', 'Submitted At', 'Report Type', 'Category', 'Summary', 'Description', 'Severity', 'Frequency',
  'Steps to Reproduce', 'Contact Email', 'App Version', 'Build Number', 'Release Channel', 'Device Manufacturer',
  'Device Model', 'Android Version', 'Network State', 'Playback Source', 'Playback State', 'Plex Connection State',
  'Diagnostics Included', 'Diagnostics Reference', 'Screenshot Reference', 'Status', 'Priority', 'Issue Group ID',
  'Assigned To', 'Developer Notes', 'Target Version', 'Resolved Version', 'Last Updated', 'Resolution', 'GitHub Issue',
];
const REQUIRED_SHEETS = ['All Reports', 'Bugs', 'General Feedback', 'Feature Requests', 'Issue Groups', 'Release Trends', 'Configuration'];
const CATEGORIES = new Set(['playback_audio', 'progress_sync', 'plex_connectivity', 'downloads_offline', 'library_collections', 'chapters_bookmarks', 'story_completion', 'sleep_timer', 'interface_navigation', 'performance_battery', 'appearance_themes', 'other']);
const LEGACY_CATEGORIES = { Playback: 'playback_audio', Downloads: 'downloads_offline', 'Plex sync': 'plex_connectivity', Appearance: 'appearance_themes', Navigation: 'interface_navigation' };
const LEGACY_SEVERITIES = { LOW: 'MINOR', MEDIUM: 'MODERATE', HIGH: 'MAJOR', BLOCKING: 'CRITICAL' };
const TYPES = new Set(['BUG', 'FEEDBACK', 'FEATURE']);
const SEVERITIES = new Set(['MINOR', 'MODERATE', 'MAJOR', 'CRITICAL']);
const FREQUENCIES = new Set(['ONCE', 'RARELY', 'SOMETIMES', 'FREQUENTLY', 'EVERY_TIME']);
const MAX_REPORT_BYTES = 1024 * 1024;
const MAX_REQUEST_BYTES = 25 * 1024 * 1024;
const MAX_ATTACHMENT_BYTES = 5 * 1024 * 1024;
const MAX_ATTACHMENTS = 4;
const MAX_SCREENSHOTS = 3;
const RETENTION_DAYS = 180;
const TOMBSTONE_DAYS = 30;

function doGet() {
  return response_({ ok: true, code: 'READY', service: 'lorekeeper-feedback' });
}

function doPost(event) {
  try {
    const body = parseBody_(event);
    if (body.action === 'delete') return deleteReport_(body);
    if (body.action === 'supplementary_diagnostics') return supplementaryDiagnostics_(body);
    if (body.action !== 'submit') return response_({ ok: false, code: 'INVALID_ACTION', retryable: false });
    return submitReport_(body);
  } catch (error) {
    console.error(JSON.stringify({ event: 'feedback_apps_script_failure', code: String(error && error.message || error).slice(0, 120) }));
    return response_({ ok: false, code: 'RETRYABLE', retryable: true, retryAfterMs: 30000 });
  }
}

/** Run once by the spreadsheet owner before deploying the web app. */
function initializeLorekeeper() {
  const lock = LockService.getScriptLock();
  lock.waitLock(30000);
  try {
    const properties = PropertiesService.getScriptProperties();
    const spreadsheetId = properties.getProperty('SPREADSHEET_ID');
    if (!spreadsheetId) throw new Error('SPREADSHEET_ID_NOT_CONFIGURED');
    if (!properties.getProperty('DELETION_SECRET')) properties.setProperty('DELETION_SECRET', Utilities.getUuid() + Utilities.getUuid());
    const spreadsheet = SpreadsheetApp.openById(spreadsheetId);
    let allReports = spreadsheet.getSheetByName('All Reports');
    const sheet1 = spreadsheet.getSheetByName('Sheet1');
    if (!allReports && sheet1 && headerMatches_(sheet1, REPORT_COLUMNS)) {
      sheet1.setName('All Reports');
      allReports = sheet1;
    }
    REQUIRED_SHEETS.forEach(function (name) {
      const expected = name === 'Configuration' ? ['Setting', 'Values'] : name === 'Issue Groups' ? ['Group', 'Bugs', 'Feedback', 'Feature requests', 'Latest report'] : name === 'Release Trends' ? ['App version / month', 'Reports'] : REPORT_COLUMNS;
      const sheet = spreadsheet.getSheetByName(name) || spreadsheet.insertSheet(name);
      ensureHeader_(sheet, expected);
      formatSheet_(sheet, name);
    });
    const configuration = spreadsheet.getSheetByName('Configuration');
    if (configuration.getLastRow() === 1) configuration.getRange(2, 1, 7, 2).setValues([
      ['Report Type', 'BUG, FEEDBACK, FEATURE'],
      ['Category', 'playback_audio, progress_sync, plex_connectivity, downloads_offline, library_collections, chapters_bookmarks, story_completion, sleep_timer, interface_navigation, performance_battery, appearance_themes, other'],
      ['Severity', 'MINOR, MODERATE, MAJOR, CRITICAL'],
      ['Frequency', 'ONCE, RARELY, SOMETIMES, FREQUENTLY, EVERY_TIME'],
      ['Status', 'New, In progress, Resolved, Closed, DELETED'],
      ['Priority', 'Unassigned, Low, Medium, High, Critical'],
      ['Ownership', 'All Reports is authoritative; other tabs are derived views.'],
    ]);
    let folder;
    const folderId = properties.getProperty('ATTACHMENT_FOLDER_ID');
    if (folderId) {
      try { folder = DriveApp.getFolderById(folderId); } catch (ignored) {}
    }
    if (!folder) {
      folder = DriveApp.createFolder('Lorekeeper Feedback Attachments');
      properties.setProperty('ATTACHMENT_FOLDER_ID', folder.getId());
    }
    return { ok: true, code: 'INITIALIZED', spreadsheetId: spreadsheetId, attachmentFolderId: folder.getId(), sheets: REQUIRED_SHEETS };
  } finally {
    lock.releaseLock();
  }
}

/** Run from a time-driven trigger or manually by the owner. */
function runRetention() {
  const lock = LockService.getScriptLock();
  lock.waitLock(30000);
  try {
    const sheet = spreadsheet_().getSheetByName('All Reports');
    ensureHeader_(sheet, REPORT_COLUMNS);
    const rows = dataRows_(sheet);
    const now = new Date();
    const cutoff = new Date(now.getTime() - RETENTION_DAYS * 86400000);
    const tombstoneCutoff = new Date(now.getTime() - TOMBSTONE_DAYS * 86400000);
    const remove = [];
    rows.forEach(function (row, index) {
      const status = String(row[23] || '');
      const submitted = parseDate_(row[1]);
      const updated = parseDate_(row[30]);
      if (status !== 'DELETED' && submitted && submitted < cutoff) {
        scrubRow_(sheet, index + 2, String(row[0]), now);
        trashReportFolder_(String(row[0]));
        PropertiesService.getScriptProperties().deleteProperty('fingerprint:' + String(row[0]));
      } else if (status === 'DELETED' && updated && updated < tombstoneCutoff) {
        remove.push(index + 2);
        PropertiesService.getScriptProperties().deleteProperty('fingerprint:' + String(row[0]));
      }
    });
    remove.reverse().forEach(function (rowNumber) { sheet.deleteRow(rowNumber); });
    cleanupIncompleteFolders_();
    rebuildViews_();
    return { ok: true, code: 'RETENTION_COMPLETED', scrubbed: rows.length - remove.length, removedTombstones: remove.length };
  } finally {
    lock.releaseLock();
  }
}

function submitReport_(body) {
  const report = body.report;
  const validation = validateReport_(report, body.attachments);
  if (!validation.ok) return response_(validation);
  const normalizedReport = validation.report;
  if (JSON.stringify(normalizedReport).length > MAX_REPORT_BYTES) return response_({ ok: false, code: 'REPORT_TOO_LARGE', retryable: false });
  if (JSON.stringify(body).length > MAX_REQUEST_BYTES) return response_({ ok: false, code: 'REQUEST_TOO_LARGE', retryable: false });
  const lock = LockService.getScriptLock();
  if (!lock.tryLock(30000)) return response_({ ok: false, code: 'RETRYABLE', retryable: true, retryAfterMs: 30000 });
  try {
    const sheet = spreadsheet_().getSheetByName('All Reports');
    if (!sheet || !headerMatches_(sheet, REPORT_COLUMNS)) return response_({ ok: false, code: 'NOT_INITIALIZED', retryable: false });
    const existing = findReportRow_(sheet, normalizedReport.reportId);
    const capability = capabilityFor_(normalizedReport.reportId);
    const fingerprint = validation.fingerprint;
    if (existing) {
      const storedFingerprint = PropertiesService.getScriptProperties().getProperty('fingerprint:' + normalizedReport.reportId);
      if (storedFingerprint && storedFingerprint !== fingerprint) return response_({ ok: false, code: 'REPORT_ID_CONFLICT', retryable: false });
      return response_({ ok: true, code: 'ACCEPTED', reportId: normalizedReport.reportId, status: 'ACCEPTED', capability: capability, duplicate: true });
    }
    const cache = CacheService.getScriptCache();
    const lastSubmission = Number(cache.get('lorekeeper_last_submission_ms') || 0);
    if (Date.now() - lastSubmission < 1000) return response_({ ok: false, code: 'RETRYABLE', retryable: true, retryAfterMs: 1000 });
    cache.put('lorekeeper_last_submission_ms', String(Date.now()), 5);

    const folder = folder_().createFolder(normalizedReport.reportId);
    const screenshotIds = [];
    let diagnosticArchiveId = '';
    (body.attachments || []).forEach(function (attachment) {
      // Android sends standard RFC 4648 base64, not the web-safe alphabet.
      const bytes = Utilities.base64Decode(String(attachment.base64 || ''));
      const blob = Utilities.newBlob(bytes, attachment.mimeType, safeFileName_(attachment.displayName));
      const fileId = folder.createFile(blob).getId();
      if (String(attachment.mimeType || '').toLowerCase() === 'application/zip') diagnosticArchiveId = fileId;
      else screenshotIds.push(fileId);
    });
    let diagnosticsReference = '';
    if (normalizedReport.diagnosticsIncluded) {
      if (diagnosticArchiveId) {
        diagnosticsReference = driveFileUrl_(diagnosticArchiveId);
      } else {
        const diagnostics = { schemaVersion: 1, reportId: normalizedReport.reportId, diagnosticWindowHours: normalizedReport.diagnosticWindowHours, events: sanitizeValue_(normalizedReport.diagnosticEvents || []), usageSummary: sanitizeValue_(normalizedReport.usageSummary || {}) };
        diagnosticsReference = driveFileUrl_(folder.createFile(Utilities.newBlob(JSON.stringify(diagnostics), 'application/json', 'diagnostics.json')).getId());
      }
    }
    const row = reportRow_(normalizedReport, screenshotIds, diagnosticsReference);
    sheet.getRange(sheet.getLastRow() + 1, 1, 1, REPORT_COLUMNS.length).setValues([row]);
    PropertiesService.getScriptProperties().setProperty('fingerprint:' + normalizedReport.reportId, fingerprint);
    rebuildViews_();
    return response_({ ok: true, code: 'ACCEPTED', reportId: normalizedReport.reportId, status: 'ACCEPTED', capability: capability, duplicate: false });
  } finally {
    lock.releaseLock();
  }
}

function deleteReport_(body) {
  const reportId = String(body.reportId || '');
  if (!isUuid_(reportId) || !constantTimeEqual_(String(body.capability || ''), capabilityFor_(reportId))) return response_({ ok: false, code: 'NOT_FOUND', retryable: false });
  const lock = LockService.getScriptLock();
  if (!lock.tryLock(30000)) return response_({ ok: false, code: 'RETRYABLE', retryable: true, retryAfterMs: 30000 });
  try {
    const sheet = spreadsheet_().getSheetByName('All Reports');
    const found = findReportRow_(sheet, reportId);
    if (!found) return response_({ ok: true, code: 'DELETED', reportId: reportId, status: 'DELETED', alreadyDeleted: true });
    scrubRow_(sheet, found.rowNumber, reportId, new Date());
    trashReportFolder_(reportId);
    PropertiesService.getScriptProperties().deleteProperty('fingerprint:' + reportId);
    rebuildViews_();
    return response_({ ok: true, code: 'DELETED', reportId: reportId, status: 'DELETED' });
  } finally {
    lock.releaseLock();
  }
}

/** Adds the separately consented 10-hour archive to an existing report. */
function supplementaryDiagnostics_(body) {
  const reportId = String(body.reportId || '');
  if (!isUuid_(reportId) || !constantTimeEqual_(String(body.capability || ''), capabilityFor_(reportId))) return response_({ ok: false, code: 'NOT_FOUND', retryable: false });
  const attachment = body.attachment || {};
  const mime = String(attachment.mimeType || '').toLowerCase();
  if (mime !== 'application/zip' || safeFileName_(attachment.displayName) !== 'diagnostics-10h.zip') return response_({ ok: false, code: 'INVALID_SUPPLEMENTARY_ATTACHMENT', retryable: false });
  if (!String(attachment.base64 || '').length || String(attachment.base64).length > Math.ceil(MAX_ATTACHMENT_BYTES * 4 / 3) + 1000) return response_({ ok: false, code: 'ATTACHMENT_TOO_LARGE', retryable: false });
  const bytes = Utilities.base64Decode(String(attachment.base64));
  if (bytes.length > MAX_ATTACHMENT_BYTES || Number(attachment.sizeBytes) !== bytes.length || !zipSignatureMatches_(bytes)) return response_({ ok: false, code: 'INVALID_DIAGNOSTIC_ARCHIVE', retryable: false });
  const lock = LockService.getScriptLock();
  if (!lock.tryLock(30000)) return response_({ ok: false, code: 'RETRYABLE', retryable: true, retryAfterMs: 30000 });
  try {
    const sheet = spreadsheet_().getSheetByName('All Reports');
    const found = findReportRow_(sheet, reportId);
    if (!found) return response_({ ok: false, code: 'NOT_FOUND', retryable: false });
    const row = sheet.getRange(found.rowNumber, 1, 1, REPORT_COLUMNS.length).getValues()[0];
    if (String(row[23] || '') === 'DELETED') return response_({ ok: false, code: 'REPORT_DELETED', retryable: false });
    const folders = folder_().getFoldersByName(reportId);
    if (!folders.hasNext()) return response_({ ok: false, code: 'REPORT_ATTACHMENTS_GONE', retryable: false });
    const folder = folders.next();
    const digest = base64Url_(Utilities.computeDigest(Utilities.DigestAlgorithm.SHA_256, bytes));
    const existingFiles = folder.getFilesByName('diagnostics-10h.zip');
    if (existingFiles.hasNext()) {
      const existing = existingFiles.next();
      const existingDigest = base64Url_(Utilities.computeDigest(Utilities.DigestAlgorithm.SHA_256, existing.getBlob().getBytes()));
      if (existingDigest !== digest) return response_({ ok: false, code: 'SUPPLEMENTARY_ATTACHMENT_CONFLICT', retryable: false });
      return response_({ ok: true, code: 'ACCEPTED', reportId: reportId, status: 'ACCEPTED', duplicate: true });
    }
    const file = folder.createFile(Utilities.newBlob(bytes, 'application/zip', 'diagnostics-10h.zip'));
    const references = String(row[21] || '').split(' | ').filter(function (value) { return value; });
    const reference = driveFileUrl_(file.getId());
    if (references.indexOf(reference) < 0) references.push(reference);
    sheet.getRange(found.rowNumber, 22).setValue(safeReferenceCell_(references.join(' | ')));
    return response_({ ok: true, code: 'ACCEPTED', reportId: reportId, status: 'ACCEPTED', duplicate: false });
  } finally {
    lock.releaseLock();
  }
}

function validateReport_(report, attachments) {
  if (!report || typeof report !== 'object' || Array.isArray(report)) return { ok: false, code: 'INVALID_REPORT', retryable: false };
  if (!isUuid_(String(report.reportId || ''))) return { ok: false, code: 'INVALID_REPORT_ID', retryable: false };
  if (![1, 2].includes(Number(report.schemaVersion)) || !TYPES.has(String(report.type))) return { ok: false, code: 'INVALID_SCHEMA', retryable: false };
  const legacy = Number(report.schemaVersion) === 1;
  const bug = String(report.type) === 'BUG';
  const categoryValue = nullLike_(report.category);
  const severityValue = nullLike_(report.severity);
  const frequencyValue = nullLike_(report.frequency);
  const stepsValue = nullLike_(report.stepsToReproduce);
  const contactEmail = nullLike_(report.contactEmail);
  const category = CATEGORIES.has(categoryValue) ? categoryValue : LEGACY_CATEGORIES[categoryValue];
  if ((legacy || bug) && !category) return { ok: false, code: 'INVALID_CATEGORY', retryable: false };
  if (report.consentGiven !== true) return { ok: false, code: 'CONSENT_REQUIRED', retryable: false };
  if (!legacy && (!text_(report.summary, 120) || !text_(report.description, 5000))) return { ok: false, code: 'REQUIRED_FIELD_MISSING', retryable: false };
  // Bug context is optional in the simplified Android form. Validate values when present.
  if (!legacy && String(report.type) === 'BUG' && severityValue && !SEVERITIES.has(severityValue) && !LEGACY_SEVERITIES[severityValue]) return { ok: false, code: 'INVALID_SEVERITY', retryable: false };
  if (!legacy && String(report.type) === 'BUG' && frequencyValue && !FREQUENCIES.has(frequencyValue)) return { ok: false, code: 'INVALID_FREQUENCY', retryable: false };
  if (!legacy && String(report.type) !== 'BUG' && (severityValue || frequencyValue || stepsValue)) return { ok: false, code: 'BUG_FIELDS_ONLY', retryable: false };
  if (contactEmail && !/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(contactEmail)) return { ok: false, code: 'INVALID_CONTACT_EMAIL', retryable: false };
  if (report.diagnosticsIncluded && !Array.isArray(report.diagnosticEvents)) return { ok: false, code: 'INVALID_DIAGNOSTICS', retryable: false };
  const parts = Array.isArray(attachments) ? attachments : [];
  if (parts.length > MAX_ATTACHMENTS) return { ok: false, code: 'TOO_MANY_ATTACHMENTS', retryable: false };
  let screenshotCount = 0;
  let diagnosticArchiveCount = 0;
  for (let index = 0; index < parts.length; index += 1) {
    const part = parts[index] || {};
    const mime = String(part.mimeType || '').toLowerCase();
    if (!/^image\/[a-z0-9.+-]+$/i.test(mime) && mime !== 'application/zip') return { ok: false, code: 'UNSUPPORTED_ATTACHMENT_TYPE', retryable: false };
    if (mime === 'application/zip' && !report.diagnosticsIncluded) return { ok: false, code: 'DIAGNOSTIC_ATTACHMENT_REQUIRES_DIAGNOSTICS', retryable: false };
    if (mime === 'application/zip') diagnosticArchiveCount += 1; else screenshotCount += 1;
    if (screenshotCount > MAX_SCREENSHOTS) return { ok: false, code: 'TOO_MANY_SCREENSHOTS', retryable: false };
    if (diagnosticArchiveCount > 1) return { ok: false, code: 'TOO_MANY_DIAGNOSTIC_ARCHIVES', retryable: false };
    if (!String(part.base64 || '').length || String(part.base64).length > Math.ceil(MAX_ATTACHMENT_BYTES * 4 / 3) + 1000) return { ok: false, code: 'ATTACHMENT_TOO_LARGE', retryable: false };
    const bytes = Utilities.base64Decode(String(part.base64));
    const validContent = mime === 'application/zip' ? zipSignatureMatches_(bytes) : imageSignatureMatches_(mime, bytes);
    if (bytes.length > MAX_ATTACHMENT_BYTES || Number(part.sizeBytes) !== bytes.length || !validContent) return { ok: false, code: mime === 'application/zip' ? 'INVALID_DIAGNOSTIC_ARCHIVE' : 'INVALID_IMAGE_CONTENT', retryable: false };
  }
  if (!Array.isArray(report.attachments) || report.attachments.length !== parts.length) return { ok: false, code: 'ATTACHMENT_COUNT_MISMATCH', retryable: false };
  const normalized = JSON.parse(JSON.stringify(report));
  normalized.schemaVersion = 2;
  normalized.category = bug ? (category || '') : '';
  normalized.severity = bug ? (SEVERITIES.has(severityValue) ? severityValue : (LEGACY_SEVERITIES[severityValue] || null)) : null;
  normalized.frequency = bug ? (FREQUENCIES.has(frequencyValue) ? frequencyValue : null) : null;
  normalized.stepsToReproduce = bug ? stepsValue || null : null;
  normalized.contactEmail = contactEmail || '';
  normalized.summary = text_(report.summary, 120) ? String(report.summary).trim() : String(report.summary || report.feedbackText || report.requestedImprovement || report.problemToSolve || '').slice(0, 120);
  normalized.description = text_(report.description, 5000) ? String(report.description).trim() : String(report.description || report.actualBehavior || report.feedbackText || report.problemToSolve || 'Audio application feedback').slice(0, 5000);
  normalized.attachments = Array.isArray(report.attachments) ? report.attachments : [];
  return { ok: true, report: normalized, fingerprint: fingerprint_(normalized, parts) };
}

function nullLike_(value) {
  if (value === null || value === undefined) return '';
  const text = String(value).trim();
  return text && text.toLowerCase() !== 'null' ? text : '';
}

function reportRow_(report, attachmentIds, diagnosticsReference) {
  const context = report.deviceContext || {};
  return [
    safeCell_(report.reportId), new Date().toISOString(), safeCell_(report.type), safeCell_(report.category), safeCell_(report.summary), safeCell_(report.description), safeCell_(report.severity), safeCell_(report.frequency),
    safeCell_(report.stepsToReproduce), safeCell_(report.contactEmail), safeCell_(context.appVersion), Number(context.buildCode || 0), safeCell_(report.releaseChannel || 'UNKNOWN'), safeCell_(context.manufacturer), safeCell_(context.model), safeCell_(context.androidVersion),
    safeCell_(report.networkState || context.networkType || 'UNKNOWN'), safeCell_(report.playbackSource || 'UNKNOWN'), safeCell_(report.playbackState || 'UNKNOWN'), safeCell_(report.plexConnectionState || 'UNKNOWN'), report.diagnosticsIncluded ? 'Yes' : 'No', safeReferenceCell_(diagnosticsReference), safeCell_(attachmentIds.join(', ')), 'New', 'Unassigned', '', '', '', '', '', '', '', '',
  ];
}

function rebuildViews_() {
  const spreadsheet = spreadsheet_();
  const all = spreadsheet.getSheetByName('All Reports');
  const rows = dataRows_(all).filter(function (row) { return row[0] && row[23] !== 'DELETED'; });
  ['Bugs', 'General Feedback', 'Feature Requests'].forEach(function (name) {
    const sheet = spreadsheet.getSheetByName(name);
    if (!sheet) return;
    clearData_(sheet);
    const expectedType = name === 'Bugs' ? 'BUG' : name === 'Feature Requests' ? 'FEATURE' : 'FEEDBACK';
    const derived = rows.filter(function (row) { return row[2] === expectedType; }).map(function (row) { const copy = row.slice(); for (let i = 23; i < copy.length; i += 1) copy[i] = ''; return copy; });
    if (derived.length) sheet.getRange(2, 1, derived.length, REPORT_COLUMNS.length).setValues(derived);
  });
  const groups = {};
  const trends = {};
  rows.forEach(function (row) {
    const group = String(row[3] || '') + ' / ' + String(row[4] || '');
    if (!groups[group]) groups[group] = { bugs: 0, feedback: 0, features: 0, latest: row[1] };
    if (row[2] === 'BUG') groups[group].bugs += 1; else if (row[2] === 'FEEDBACK') groups[group].feedback += 1; else groups[group].features += 1;
    const version = String(row[10] || 'UNKNOWN') + ' / ' + String(row[1] || '').slice(0, 7);
    trends[version] = (trends[version] || 0) + 1;
  });
  const issueSheet = spreadsheet.getSheetByName('Issue Groups');
  clearData_(issueSheet);
  const groupRows = Object.keys(groups).map(function (key) { const item = groups[key]; return [safeCell_(key), item.bugs, item.feedback, item.features, item.latest]; });
  if (groupRows.length) issueSheet.getRange(2, 1, groupRows.length, 5).setValues(groupRows);
  const trendSheet = spreadsheet.getSheetByName('Release Trends');
  clearData_(trendSheet);
  const trendRows = Object.keys(trends).map(function (key) { return [safeCell_(key), trends[key]]; });
  if (trendRows.length) trendSheet.getRange(2, 1, trendRows.length, 2).setValues(trendRows);
}

function scrubRow_(sheet, rowNumber, reportId, now) {
  const row = Array(REPORT_COLUMNS.length).fill('');
  row[0] = safeCell_(reportId);
  row[23] = 'DELETED';
  row[30] = now.toISOString();
  sheet.getRange(rowNumber, 1, 1, REPORT_COLUMNS.length).setValues([row]);
}

function formatSheet_(sheet, name) {
  sheet.setFrozenRows(1);
  const header = sheet.getRange(1, 1, 1, sheet.getLastColumn());
  header.setBackground('#35165c').setFontColor('#fffaf0').setFontWeight('bold');
  if (!sheet.getFilter() && sheet.getLastColumn() > 0) sheet.getRange(1, 1, Math.max(sheet.getLastRow(), 1), sheet.getLastColumn()).createFilter();
  if (name === 'All Reports') {
    const rows = Math.max(sheet.getMaxRows() - 1, 1);
    sheet.getRange(2, 24, rows, 1).setDataValidation(SpreadsheetApp.newDataValidation().requireValueInList(['New', 'In progress', 'Resolved', 'Closed', 'DELETED'], true).setAllowInvalid(false).build());
    sheet.getRange(2, 25, rows, 1).setDataValidation(SpreadsheetApp.newDataValidation().requireValueInList(['Unassigned', 'Low', 'Medium', 'High', 'Critical'], true).setAllowInvalid(false).build());
  }
}

function ensureHeader_(sheet, expected) {
  if (sheet.getLastRow() === 0) sheet.getRange(1, 1, 1, expected.length).setValues([expected]);
  else if (!headerMatches_(sheet, expected)) throw new Error('incompatible_sheet_schema:' + sheet.getName());
}

function headerMatches_(sheet, expected) {
  if (sheet.getLastRow() === 0) return true;
  const actual = sheet.getRange(1, 1, 1, expected.length).getValues()[0];
  return expected.every(function (value, index) { return String(actual[index] || '') === value; });
}

function findReportRow_(sheet, reportId) {
  if (!sheet || sheet.getLastRow() < 2) return null;
  const ids = sheet.getRange(2, 1, sheet.getLastRow() - 1, 1).getValues();
  for (let i = 0; i < ids.length; i += 1) if (String(ids[i][0]) === reportId) return { rowNumber: i + 2 };
  return null;
}

function dataRows_(sheet) {
  return sheet && sheet.getLastRow() > 1 ? sheet.getRange(2, 1, sheet.getLastRow() - 1, Math.max(sheet.getLastColumn(), REPORT_COLUMNS.length)).getValues().map(function (row) { return row.slice(0, REPORT_COLUMNS.length); }) : [];
}

function clearData_(sheet) {
  if (sheet && sheet.getLastRow() > 1) sheet.getRange(2, 1, sheet.getLastRow() - 1, sheet.getLastColumn()).clearContent();
}

function cleanupIncompleteFolders_() {
  const root = folder_();
  const valid = new Set(dataRows_(spreadsheet_().getSheetByName('All Reports')).map(function (row) { return String(row[0]); }));
  const folders = root.getFolders();
  const cutoff = Date.now() - 86400000;
  while (folders.hasNext()) {
    const folder = folders.next();
    if (!valid.has(folder.getName()) && folder.getDateCreated().getTime() < cutoff) folder.setTrashed(true);
  }
}

function trashReportFolder_(reportId) {
  const folders = folder_().getFoldersByName(reportId);
  while (folders.hasNext()) folders.next().setTrashed(true);
}

function configuredSpreadsheetId_() {
  const id = PropertiesService.getScriptProperties().getProperty('SPREADSHEET_ID');
  if (!id) throw new Error('NOT_INITIALIZED');
  return id;
}
function spreadsheet_() { return SpreadsheetApp.openById(configuredSpreadsheetId_()); }
function folder_() { const id = PropertiesService.getScriptProperties().getProperty('ATTACHMENT_FOLDER_ID'); if (!id) throw new Error('NOT_INITIALIZED'); return DriveApp.getFolderById(id); }
function capabilityFor_(reportId) { const secret = PropertiesService.getScriptProperties().getProperty('DELETION_SECRET'); if (!secret) throw new Error('NOT_INITIALIZED'); return base64Url_(Utilities.computeHmacSha256Signature('lorekeeper-feedback:' + reportId, secret)); }
function parseBody_(event) { if (!event || !event.postData || !event.postData.contents) throw new Error('INVALID_BODY'); if (event.postData.contents.length > MAX_REQUEST_BYTES) throw new Error('REQUEST_TOO_LARGE'); return JSON.parse(event.postData.contents); }
function response_(value) { return ContentService.createTextOutput(JSON.stringify(value)).setMimeType(ContentService.MimeType.JSON); }
function isUuid_(value) { return /^[0-9a-f]{8}-[0-9a-f-]{27,36}$/i.test(value); }
function text_(value, max) { return value != null && String(value).trim() && String(value).length <= max; }
function safeCell_(value) { const text = sanitizeText_(value, 1000); return /^[=+\-@]/.test(text) ? "'" + text : text; }
// This is an internally generated, private Drive URL. Do not run it through
// user-content URL redaction, but retain formula-injection protection.
function safeReferenceCell_(value) { const text = String(value == null ? '' : value).replace(/[\u0000-\u001f\u007f]/g, ' ').trim().slice(0, 1000); return /^[=+\-@]/.test(text) ? "'" + text : text; }
function sanitizeText_(value, max) { return String(value == null ? '' : value).replace(/https?:\/\/[^\s)\]}>'"]+/gi, '[redacted-url]').replace(/(?:(?:plex[-_ ]?)?token|password|authorization|cookie|secret|api[-_ ]?key)\s*[:=]\s*[^\s,;]+/gi, '[redacted-secret]').replace(/[\u0000-\u001f\u007f]/g, ' ').replace(/\s+/g, ' ').trim().slice(0, max || 1000); }
function sanitizeValue_(value) { if (Array.isArray(value)) return value.map(sanitizeValue_); if (value && typeof value === 'object') { const result = {}; Object.keys(value).slice(0, 40).forEach(function (key) { result[sanitizeText_(key, 80)] = sanitizeValue_(value[key]); }); return result; } return typeof value === 'string' ? sanitizeText_(value, 1000) : value; }
function safeFileName_(value) { return sanitizeText_(value, 100).replace(/[^A-Za-z0-9._-]/g, '_') || 'attachment'; }
function driveFileUrl_(fileId) { return 'https://drive.google.com/file/d/' + encodeURIComponent(fileId) + '/view'; }
function parseDate_(value) { const date = value instanceof Date ? value : new Date(value); return isNaN(date.getTime()) ? null : date; }
function base64Url_(bytes) { return Utilities.base64EncodeWebSafe(bytes).replace(/=+$/, ''); }
function constantTimeEqual_(a, b) { if (a.length !== b.length) return false; let result = 0; for (let i = 0; i < a.length; i += 1) result |= a.charCodeAt(i) ^ b.charCodeAt(i); return result === 0; }
function imageSignatureMatches_(mime, bytes) { const lower = mime.toLowerCase().split(';')[0]; if (lower === 'image/png') return bytes.slice(0, 8).map(byte_).join(',') === '137,80,78,71,13,10,26,10'; if (lower === 'image/jpeg' || lower === 'image/jpg') return byte_(bytes[0]) === 255 && byte_(bytes[1]) === 216 && byte_(bytes[2]) === 255; if (lower === 'image/gif') return String.fromCharCode.apply(null, bytes.slice(0, 6).map(byte_)) === 'GIF87a' || String.fromCharCode.apply(null, bytes.slice(0, 6).map(byte_)) === 'GIF89a'; if (lower === 'image/webp') return String.fromCharCode.apply(null, bytes.slice(0, 4).map(byte_)) === 'RIFF' && String.fromCharCode.apply(null, bytes.slice(8, 12).map(byte_)) === 'WEBP'; return false; }
function zipSignatureMatches_(bytes) { return bytes.length >= 4 && byte_(bytes[0]) === 80 && byte_(bytes[1]) === 75 && (byte_(bytes[2]) === 3 || byte_(bytes[2]) === 5 || byte_(bytes[2]) === 7) && (byte_(bytes[3]) === 4 || byte_(bytes[3]) === 6 || byte_(bytes[3]) === 8); }
function byte_(value) { const number = Number(value || 0); return number < 0 ? number + 256 : number; }
function fingerprint_(report, attachments) { const input = JSON.stringify(report) + (attachments || []).map(function (part) { return String(part.base64 || ''); }).join('|'); return base64Url_(Utilities.computeDigest(Utilities.DigestAlgorithm.SHA_256, input)); }
