import crypto from 'node:crypto';
import fs from 'node:fs';
import { safeSheetCell } from './validation.mjs';

export const REPORT_COLUMNS = [
  'Report ID', 'Submitted At', 'Report Type', 'Category', 'Summary', 'Description', 'Severity', 'Frequency',
  'Steps to Reproduce', 'Contact Email', 'App Version', 'Build Number', 'Release Channel', 'Device Manufacturer',
  'Device Model', 'Android Version', 'Network State', 'Playback Source', 'Playback State', 'Plex Connection State',
  'Diagnostics Included', 'Diagnostics Reference', 'Screenshot Reference', 'Status', 'Priority', 'Issue Group ID',
  'Assigned To', 'Developer Notes', 'Target Version', 'Resolved Version', 'Last Updated', 'Resolution', 'GitHub Issue',
];
export const REQUIRED_SHEETS = ['All Reports', 'Bugs', 'General Feedback', 'Feature Requests', 'Issue Groups', 'Release Trends', 'Configuration'];
const OPERATOR_COLUMNS_START = 23;
const CONFIGURATION_ROWS = [
  ['Setting', 'Values'],
  ['Report Type', 'BUG, FEEDBACK, FEATURE'],
  ['Category', 'playback_audio, progress_sync, plex_connectivity, downloads_offline, library_collections, chapters_bookmarks, story_completion, sleep_timer, interface_navigation, performance_battery, appearance_themes, other'],
  ['Severity', 'MINOR, MODERATE, MAJOR, CRITICAL'],
  ['Frequency', 'ONCE, RARELY, SOMETIMES, FREQUENTLY, EVERY_TIME'],
  ['Status', 'New, In progress, Resolved, Closed, DELETED'],
  ['Priority', 'Unassigned, Low, Medium, High, Critical'],
  ['Ownership', 'All Reports is the authoritative management view; type tabs and dashboards are derived views.'],
];

export class SheetsExporter {
  constructor({ store, sheetsClient }) {
    this.store = store;
    this.sheets = sheetsClient;
    this.initialized = false;
  }

  async syncReport(record) {
    await this.ensureSchema();
    const row = reportRow(record);
    await upsertByReportId(this.sheets, 'All Reports', row);
    await upsertByReportId(this.sheets, sheetForType(record.payload.type), derivedRow(row));
  }

  async syncDeleted(reportId) {
    await this.ensureSchema();
    const row = Array(REPORT_COLUMNS.length).fill(''); row[0] = safeSheetCell(reportId); row[23] = 'DELETED';
    for (const sheet of ['All Reports', 'Bugs', 'General Feedback', 'Feature Requests']) {
      const values = await this.sheets.getValues(sheet);
      const index = values.slice(1).findIndex((item) => item[0] === reportId);
      if (index >= 0) await this.sheets.updateValues(sheet, `A${index + 2}:${columnName(REPORT_COLUMNS.length)}${index + 2}`, [row]);
      else if (sheet === 'All Reports') await this.sheets.appendValues(sheet, [row]);
    }
  }

  async syncDashboards() {
    await this.ensureSchema();
    const records = await this.store.list();
    const groups = new Map();
    const trends = new Map();
    for (const record of records) {
      const report = record.payload;
      const groupKey = `${report.category} / ${report.subcategory}`;
      const group = groups.get(groupKey) ?? { key: groupKey, bugs: 0, feedback: 0, features: 0, latest: record.receivedAtMs };
      group[report.type.toLowerCase() === 'bug' ? 'bugs' : report.type.toLowerCase() === 'feedback' ? 'feedback' : 'features'] += 1;
      group.latest = Math.max(group.latest, record.receivedAtMs);
      groups.set(groupKey, group);
      const trendKey = `${report.deviceContext.appVersion} / ${new Date(record.createdAtMs).toISOString().slice(0, 7)}`;
      trends.set(trendKey, (trends.get(trendKey) ?? 0) + 1);
    }
    await this.sheets.replaceValues('Issue Groups', [['Group', 'Bugs', 'Feedback', 'Feature requests', 'Latest report'], ...[...groups.values()].map((item) => [safeSheetCell(item.key), item.bugs, item.feedback, item.features, new Date(item.latest).toISOString()])]);
    await this.sheets.replaceValues('Release Trends', [['App version / month', 'Reports'], ...[...trends.entries()].map(([key, count]) => [safeSheetCell(key), count])]);
  }

  async ensureSchema() {
    if (this.initialized) return;
    await this.sheets.ensureSchema?.({ requiredSheets: REQUIRED_SHEETS, reportColumns: REPORT_COLUMNS, configurationRows: CONFIGURATION_ROWS });
    this.initialized = true;
  }
}

export class GoogleSheetsClient {
  constructor({ spreadsheetId, serviceAccountJsonFile, fetchImpl = fetch, sleepImpl = (ms) => new Promise((resolve) => setTimeout(resolve, ms)) }) {
    this.spreadsheetId = spreadsheetId;
    this.serviceAccount = JSON.parse(fs.readFileSync(serviceAccountJsonFile, 'utf8'));
    this.fetch = fetchImpl;
    this.sleep = sleepImpl;
    this.accessToken = null;
    this.accessTokenExpiresAt = 0;
  }

  async getValues(sheet) {
    const result = await this.request(`/values/${encodeURIComponent(sheet)}!A:AG`);
    return result.values ?? [];
  }

  async getMetadata() {
    return this.request('?includeGridData=false');
  }

  async batchUpdate(requests) {
    return this.request(':batchUpdate', { method: 'POST', body: { requests } });
  }

  async ensureSchema({ requiredSheets, reportColumns, configurationRows }) {
    const metadata = await this.getMetadata();
    const current = new Map((metadata.sheets ?? []).map((sheet) => [sheet.properties.title, sheet.properties.sheetId]));
    const missing = requiredSheets.filter((title) => !current.has(title));
    if (missing.length) {
      await this.batchUpdate(missing.map((title) => ({ addSheet: { properties: { title } } })));
    }
    for (const sheet of requiredSheets) {
      const values = await this.getValues(sheet);
      const expected = sheet === 'Configuration' ? configurationRows[0] : (sheet === 'Issue Groups' ? ['Group', 'Bugs', 'Feedback', 'Feature requests', 'Latest report'] : sheet === 'Release Trends' ? ['App version / month', 'Reports'] : reportColumns);
      if (values.length && !sameHeader(values[0], expected)) throw Object.assign(new Error(`incompatible_sheet_schema:${sheet}`), { code: 'incompatible_sheet_schema' });
      if (!values.length) await this.updateValues(sheet, `A1:${columnName(expected.length)}1`, [expected]);
      if (sheet === 'Configuration' && !values.length) await this.updateValues(sheet, `A1:B${configurationRows.length}`, configurationRows);
    }
    const refreshed = await this.getMetadata();
    const ids = new Map((refreshed.sheets ?? []).map((sheet) => [sheet.properties.title, sheet.properties.sheetId]));
    const requests = [];
    for (const title of requiredSheets) {
      const sheetId = ids.get(title);
      if (sheetId == null) continue;
      requests.push({ updateSheetProperties: { properties: { sheetId, gridProperties: { frozenRowCount: 1 } }, fields: 'gridProperties.frozenRowCount' } });
      if (['All Reports', 'Bugs', 'General Feedback', 'Feature Requests'].includes(title)) requests.push({ setBasicFilter: { filter: { range: { sheetId, startRowIndex: 0, startColumnIndex: 0, endColumnIndex: reportColumns.length } } } });
      if (title === 'All Reports') {
        requests.push({ setDataValidation: { range: { sheetId, startRowIndex: 1, startColumnIndex: 23, endColumnIndex: 24 }, rule: { condition: { type: 'ONE_OF_LIST', values: ['New', 'In progress', 'Resolved', 'Closed', 'DELETED'].map((userEnteredValue) => ({ userEnteredValue })) }, showCustomUi: true, strict: true } } });
        requests.push({ setDataValidation: { range: { sheetId, startRowIndex: 1, startColumnIndex: 24, endColumnIndex: 25 }, rule: { condition: { type: 'ONE_OF_LIST', values: ['Unassigned', 'Low', 'Medium', 'High', 'Critical'].map((userEnteredValue) => ({ userEnteredValue })) }, showCustomUi: true, strict: true } } });
      }
      if (['Bugs', 'General Feedback', 'Feature Requests'].includes(title)) requests.push({ addProtectedRange: { protectedRange: { range: { sheetId, startColumnIndex: OPERATOR_COLUMNS_START, endColumnIndex: reportColumns.length }, description: 'Derived view; edit operator columns in All Reports only', warningOnly: false } } });
      requests.push({ repeatCell: { range: { sheetId, startRowIndex: 0, endRowIndex: 1, startColumnIndex: 0, endColumnIndex: Math.max(2, expectedLength(title, reportColumns, configurationRows)) }, cell: { userEnteredFormat: { backgroundColor: { red: 0.20, green: 0.12, blue: 0.32 }, textFormat: { foregroundColor: { red: 1, green: 1, blue: 1 }, bold: true } } }, fields: 'userEnteredFormat(backgroundColor,textFormat)' } });
    }
    if (requests.length) await this.batchUpdate(requests);
  }

  async updateValues(sheet, range, values) {
    return this.request(`/values/${encodeURIComponent(sheet)}!${range}?valueInputOption=RAW`, { method: 'PUT', body: { range: `${sheet}!${range}`, majorDimension: 'ROWS', values } });
  }

  async appendValues(sheet, values) {
    return this.request(`/values/${encodeURIComponent(sheet)}!A:AG:append?valueInputOption=RAW&insertDataOption=INSERT_ROWS`, { method: 'POST', body: { majorDimension: 'ROWS', values } });
  }

  async replaceValues(sheet, values) {
    return this.request(`/values/${encodeURIComponent(sheet)}!A:AG:clear`, { method: 'POST', body: {} }).then(() => this.updateValues(sheet, `A1:AG${Math.max(1, values.length)}`, values));
  }

  async request(path, { method = 'GET', body } = {}) {
    for (let attempt = 0; attempt < 4; attempt += 1) {
      const response = await this.fetch(`https://sheets.googleapis.com/v4/spreadsheets/${this.spreadsheetId}${path}`, {
        method,
        headers: { authorization: `Bearer ${await this.token()}`, 'content-type': 'application/json' },
        body: body == null ? undefined : JSON.stringify(body),
      });
      if (response.ok) return response.json();
      if (response.status === 401 && attempt === 0) { this.accessToken = null; this.accessTokenExpiresAt = 0; continue; }
      if (![408, 429, 500, 502, 503, 504].includes(response.status) || attempt === 3) throw new Error(`sheets_http_${response.status}`);
      const retryAfter = Number(response.headers?.get?.('retry-after') ?? 0);
      await this.sleep(Math.min(60_000, retryAfter > 0 ? retryAfter * 1000 : 500 * (2 ** attempt)));
    }
    throw new Error('sheets_request_exhausted');
  }

  async token() {
    if (this.accessToken && this.accessTokenExpiresAt > Date.now() + 60_000) return this.accessToken;
    const now = Math.floor(Date.now() / 1000);
    const header = base64url(JSON.stringify({ alg: 'RS256', typ: 'JWT' }));
    const claim = base64url(JSON.stringify({ iss: this.serviceAccount.client_email, scope: 'https://www.googleapis.com/auth/spreadsheets', aud: 'https://oauth2.googleapis.com/token', iat: now, exp: now + 3600 }));
    const signer = crypto.createSign('RSA-SHA256');
    signer.update(`${header}.${claim}`);
    const assertion = `${header}.${claim}.${signer.sign(this.serviceAccount.private_key, 'base64url')}`;
    for (let attempt = 0; attempt < 3; attempt += 1) {
      const response = await this.fetch('https://oauth2.googleapis.com/token', { method: 'POST', headers: { 'content-type': 'application/x-www-form-urlencoded' }, body: `grant_type=urn%3Aietf%3Aparams%3Aoauth%3Agrant-type%3Ajwt-bearer&assertion=${encodeURIComponent(assertion)}` });
      if (response.ok) {
        const token = await response.json();
        this.accessToken = token.access_token;
        this.accessTokenExpiresAt = Date.now() + Number(token.expires_in ?? 3600) * 1000;
        return this.accessToken;
      }
      if (![408, 429, 500, 502, 503, 504].includes(response.status) || attempt === 2) throw new Error(`google_token_http_${response.status}`);
      await this.sleep(500 * (2 ** attempt));
    }
    throw new Error('google_token_request_exhausted');
  }
}

async function upsertByReportId(client, sheet, row) {
  const values = await client.getValues(sheet);
  const index = values.slice(1).findIndex((item) => item[0] === row[0]);
  if (index >= 0) return client.updateValues(sheet, `A${index + 2}:${columnName(REPORT_COLUMNS.length)}${index + 2}`, [mergeOperatorColumns(values[index + 1], row)]);
  if (values.length === 0) await client.appendValues(sheet, [REPORT_COLUMNS]);
  return client.appendValues(sheet, [row]);
}

function reportRow(record) {
  const report = record.payload;
  return [
    safeSheetCell(record.reportId), new Date(record.receivedAtMs ?? record.createdAtMs).toISOString(), safeSheetCell(report.type), safeSheetCell(report.category),
    safeSheetCell(report.summary ?? ''), safeSheetCell(report.description ?? ''), safeSheetCell(report.severity ?? ''), safeSheetCell(report.frequency ?? ''),
    safeSheetCell(report.stepsToReproduce ?? ''), safeSheetCell(report.contactEmail ?? ''), safeSheetCell(report.deviceContext.appVersion), report.deviceContext.buildCode,
    safeSheetCell(report.releaseChannel ?? 'UNKNOWN'), safeSheetCell(report.deviceContext.manufacturer), safeSheetCell(report.deviceContext.model), safeSheetCell(report.deviceContext.androidVersion),
    safeSheetCell(report.networkState ?? report.deviceContext.networkType ?? 'UNKNOWN'), safeSheetCell(report.playbackSource ?? 'UNKNOWN'), safeSheetCell(report.playbackState ?? 'UNKNOWN'), safeSheetCell(report.plexConnectionState ?? 'UNKNOWN'),
    report.diagnosticsIncluded ? 'Yes' : 'No', safeSheetCell(report.diagnosticsReference ?? ''), safeSheetCell(record.attachmentRefs.map((item) => item.id).join(', ')), 'New',
    'Unassigned', '', '', '', '', '', '', '', '',
  ];
}

function sheetForType(type) {
  return type === 'BUG' ? 'Bugs' : type === 'FEATURE' ? 'Feature Requests' : 'General Feedback';
}

function mergeOperatorColumns(existing = [], generated) {
  const merged = [...generated];
  for (let index = OPERATOR_COLUMNS_START; index < REPORT_COLUMNS.length; index += 1) {
    if (existing[index] != null && existing[index] !== '') merged[index] = existing[index];
  }
  return merged;
}

function derivedRow(row) {
  const result = [...row];
  for (let index = OPERATOR_COLUMNS_START; index < REPORT_COLUMNS.length; index += 1) result[index] = '';
  return result;
}

function sameHeader(actual = [], expected = []) {
  return expected.every((value, index) => String(actual[index] ?? '') === String(value)) && actual.length >= expected.length;
}

function expectedLength(title, reportColumns, configurationRows) {
  if (title === 'Configuration') return 2;
  if (title === 'Issue Groups') return 5;
  if (title === 'Release Trends') return 2;
  return reportColumns.length;
}

function columnName(number) {
  let value = number; let result = '';
  while (value > 0) { const remainder = (value - 1) % 26; result = String.fromCharCode(65 + remainder) + result; value = Math.floor((value - 1) / 26); }
  return result;
}

function base64url(value) {
  return Buffer.from(value).toString('base64url');
}
