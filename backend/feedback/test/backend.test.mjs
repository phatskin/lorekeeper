import assert from 'node:assert/strict';
import { EventEmitter } from 'node:events';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import { PrivateAttachmentStore } from '../src/attachments.mjs';
import { SlidingWindowRateLimiter } from '../src/rate-limit.mjs';
import { handleRequest } from '../src/server.mjs';
import { InMemoryReportStore } from '../src/store.mjs';
import { GoogleSheetsClient, REPORT_COLUMNS, SheetsExporter } from '../src/sheets.mjs';
import { runSheetsExportOnce } from '../src/export-runner.mjs';
import { runRetention } from '../src/retention.mjs';
import { safeSheetCell, validateAndNormalizeReport } from '../src/validation.mjs';

test('accepts an end-to-end multipart report, deduplicates retries, protects status, and deletes attachments', async (t) => {
  const root = await fs.mkdtemp(path.join(os.tmpdir(), 'lorekeeper-feedback-'));
  const store = new InMemoryReportStore();
  const deps = {
    config: { storageDir: root, hmacSecret: 'server-test-secret', metricsToken: 'metrics', maxBodyBytes: 1024 * 1024, rateLimit: 20, rateWindowMs: 60_000 },
    store,
    attachmentStore: new PrivateAttachmentStore(root),
    rateLimiter: new SlidingWindowRateLimiter({ limit: 20, windowMs: 60_000 }),
    metrics: { accepted: 0, duplicate: 0, rejected: 0, rateLimited: 0, failures: 0, deleted: 0 },
    logger: { info() {}, error() {} },
    now: () => Date.now(),
  };
  const base = 'http://test.local';
  t.after(async () => { await fs.rm(root, { recursive: true, force: true }); });

  const report = fixtureReport();
  const first = await submit(deps, base, report);
  assert.equal(first.status, 201);
  const accepted = first.body;
  assert.equal(accepted.reportId, report.reportId);
  assert.equal(accepted.status, 'ACCEPTED');
  assert.ok(accepted.capability);

  const retry = await submit(deps, base, report);
  assert.equal(retry.status, 200);
  assert.equal(retry.body.capability, accepted.capability);

  const unauthorized = await callApi(deps, 'GET', `/api/v1/reports/${report.reportId}/status`);
  assert.equal(unauthorized.status, 404);
  const status = await callApi(deps, 'GET', `/api/v1/reports/${report.reportId}/status`, { authorization: `Bearer ${accepted.capability}` });
  assert.equal(status.status, 200);
  assert.equal(status.body.status, 'ACCEPTED');

  const invalidDelete = await callApi(deps, 'DELETE', `/api/v1/reports/${report.reportId}`);
  assert.equal(invalidDelete.status, 404);
  const deleted = await callApi(deps, 'DELETE', `/api/v1/reports/${report.reportId}`, { authorization: `Bearer ${accepted.capability}` });
  assert.equal(deleted.status, 204);
  assert.equal(await store.get(report.reportId), null);
  const filesAfterDelete = await fs.readdir(path.join(root, report.reportId)).catch(() => []);
  assert.equal(filesAfterDelete.length, 0);
});

test('duplicate report retries do not remove the accepted attachment directory', async (t) => {
  const root = await fs.mkdtemp(path.join(os.tmpdir(), 'lorekeeper-feedback-'));
  const store = new InMemoryReportStore();
  const deps = { config: { storageDir: root, hmacSecret: 'secret', maxBodyBytes: 2 * 1024 * 1024, rateLimit: 20, rateWindowMs: 60_000 }, store, attachmentStore: new PrivateAttachmentStore(root), rateLimiter: new SlidingWindowRateLimiter({ limit: 20, windowMs: 60_000 }), metrics: { accepted: 0, duplicate: 0, rejected: 0, rateLimited: 0, failures: 0, deleted: 0 }, logger: { info() {}, error() {} }, now: () => Date.now() };
  t.after(() => fs.rm(root, { recursive: true, force: true }));
  const report = fixtureReport({ reportId: '77777777-7777-4777-8777-777777777777' });
  assert.equal((await submit(deps, 'http://test.local', report)).status, 201);
  const before = await fs.readdir(path.join(root, report.reportId));
  assert.equal((await submit(deps, 'http://test.local', report)).status, 200);
  assert.deepEqual(await fs.readdir(path.join(root, report.reportId)), before);
});

test('rejects invalid and oversized submissions and applies rate limiting', async (t) => {
  const root = await fs.mkdtemp(path.join(os.tmpdir(), 'lorekeeper-feedback-'));
  const deps = {
    config: { storageDir: root, hmacSecret: 'secret', metricsToken: '', maxBodyBytes: 100, rateLimit: 1, rateWindowMs: 60_000 },
    store: new InMemoryReportStore(), attachmentStore: new PrivateAttachmentStore(root), rateLimiter: new SlidingWindowRateLimiter({ limit: 1, windowMs: 60_000 }), metrics: { accepted: 0, duplicate: 0, rejected: 0, rateLimited: 0, failures: 0, deleted: 0 }, logger: { info() {}, error() {} }, now: () => Date.now(),
  };
  const base = 'http://test.local';
  t.after(async () => { await fs.rm(root, { recursive: true, force: true }); });
  const tooLarge = await callApi(deps, 'POST', '/api/v1/reports', { 'content-type': 'application/json' }, Buffer.from(JSON.stringify({ padding: 'x'.repeat(500) })));
  assert.equal(tooLarge.status, 413);

  const valid = await submit(deps, base, fixtureReport());
  assert.equal(valid.status, 429);
});

test('normalizes secrets, private URLs, and spreadsheet formulas', () => {
  const result = validateAndNormalizeReport(fixtureReport({ description: 'Visit https://private.example and token=abc123' }));
  assert.equal(result.ok, true);
  assert.match(result.report.description, /\[redacted-url\]/);
  assert.match(result.report.description, /\[redacted-secret\]/);
  assert.equal(safeSheetCell('=HYPERLINK("https://bad")'), "'=HYPERLINK(\"[redacted-url]\")");
});

test('accepts the canonical v2 form and generates no client receipt timestamp', () => {
  const result = validateAndNormalizeReport(fixtureReport({
    schemaVersion: 2,
    category: 'playback_audio',
    summary: 'Audio stops',
    description: 'The current chapter stops after seeking.',
    severity: 'MAJOR',
    frequency: 'SOMETIMES',
    serverReceiptAtMs: 1,
  }));
  assert.equal(result.ok, true);
  assert.equal(result.report.schemaVersion, 2);
  assert.equal(result.report.category, 'playback_audio');
  assert.equal(result.report.frequency, 'SOMETIMES');
  assert.equal(Object.hasOwn(result.report, 'serverReceiptAtMs'), false);
});

test('keeps legacy category text when it cannot be normalized', () => {
  const result = validateAndNormalizeReport(fixtureReport({ schemaVersion: 1, category: 'Accessibility' }));
  assert.equal(result.ok, true);
  assert.equal(result.report.category, 'Accessibility');
  assert.equal(result.report.legacyCategory, 'Accessibility');
});

test('rejects canonical bug reports without frequency or bounded summary', () => {
  const result = validateAndNormalizeReport(fixtureReport({ schemaVersion: 2, category: 'other', severity: 'MAJOR', summary: 'x'.repeat(121), description: 'Description', frequency: null }));
  assert.equal(result.ok, false);
  assert.equal(result.error, 'frequency_required');
});

test('concurrent accepts produce one authoritative report', async () => {
  const store = new InMemoryReportStore();
  const report = fixtureReport();
  const normalized = validateAndNormalizeReport(report).report;
  const record = { reportId: report.reportId, receivedAtMs: Date.now(), payload: normalized, attachmentRefs: [], fingerprint: 'same' };
  const results = await Promise.all(Array.from({ length: 8 }, () => store.accept(record)));
  assert.equal(results.filter((item) => item.created).length, 1);
  assert.equal((await store.list()).length, 1);
});

test('Sheets export is idempotent and keeps diagnostics out of cells', async () => {
  const rows = new Map();
  const fakeSheets = {
    async getValues(sheet) { return rows.get(sheet) ?? []; },
    async appendValues(sheet, values) { rows.set(sheet, [...(rows.get(sheet) ?? []), ...values]); },
    async updateValues(sheet, range, values) {
      const index = Number(range.match(/A(\d+)/)?.[1] ?? 1) - 1;
      const current = rows.get(sheet) ?? [];
      current.splice(index, values.length, ...values);
      rows.set(sheet, current);
    },
    async replaceValues(sheet, values) { rows.set(sheet, values); },
  };
  const store = new InMemoryReportStore();
  const report = fixtureReport();
  const normalized = validateAndNormalizeReport(report).report;
  const record = { reportId: report.reportId, createdAtMs: report.createdAtMs, receivedAtMs: Date.now(), payload: normalized, attachmentRefs: [{ id: 'private-file-id' }], status: 'ACCEPTED', fingerprint: 'same' };
  await store.accept(record);
  const exporter = new SheetsExporter({ store, sheetsClient: fakeSheets });
  await exporter.syncReport((await store.get(report.reportId)));
  await exporter.syncReport((await store.get(report.reportId)));
  assert.equal(rows.get('All Reports').length, 2);
  assert.equal(rows.get('Bugs').length, 2);
  assert.equal(JSON.stringify(rows).includes('PLAYBACK_ERROR'), false);
  await exporter.syncDashboards();
  assert.equal(rows.get('Issue Groups').length, 2);
});

test('retention hard-deletes old reports but preserves live reports and attachments', async () => {
  const root = await fs.mkdtemp(path.join(os.tmpdir(), 'lorekeeper-feedback-'));
  const attachments = new PrivateAttachmentStore(root);
  const store = new InMemoryReportStore();
  const old = fixtureReport({ reportId: '22222222-2222-4222-8222-222222222222', createdAtMs: 1 });
  const live = fixtureReport({ reportId: '33333333-3333-4333-8333-333333333333', createdAtMs: Date.now() });
  for (const report of [old, live]) {
    const normalized = validateAndNormalizeReport(report).report;
    await store.accept({ reportId: report.reportId, createdAtMs: report.createdAtMs, receivedAtMs: Date.now(), payload: normalized, attachmentRefs: [], fingerprint: report.reportId });
    await fs.mkdir(path.join(root, report.reportId), { recursive: true });
    await fs.writeFile(path.join(root, report.reportId, 'attachment'), 'private');
  }
  await runRetention({ config: { retentionDays: 1, rateWindowMs: 60_000 }, store, attachments, now: () => Date.now(), logger: { info() {}, error() {} } });
  assert.equal(await store.get(old.reportId), null);
  assert.ok(await store.get(live.reportId));
  await assert.rejects(fs.access(path.join(root, old.reportId)));
  await fs.access(path.join(root, live.reportId, 'attachment'));
  await fs.rm(root, { recursive: true, force: true });
});

test('trusted proxy model ignores spoofed forwarded addresses', async () => {
  const root = await fs.mkdtemp(path.join(os.tmpdir(), 'lorekeeper-feedback-'));
  const store = new InMemoryReportStore();
  const deps = {
    config: { storageDir: root, hmacSecret: 'secret', metricsToken: '', maxBodyBytes: 2 * 1024 * 1024, rateLimit: 1, rateWindowMs: 60_000, trustedProxyIps: ['10.0.0.1'] },
    store, attachmentStore: new PrivateAttachmentStore(root), metrics: { accepted: 0, duplicate: 0, rejected: 0, rateLimited: 0, failures: 0, deleted: 0 }, logger: { info() {}, error() {} }, now: () => Date.now(),
  };
  const first = await submit(deps, 'http://test.local', fixtureReport({ reportId: '44444444-4444-4444-8444-444444444444' }));
  assert.equal(first.status, 201);
  const second = await submitWithHeaders(deps, fixtureReport({ reportId: '55555555-5555-4555-8555-555555555555' }), { 'x-forwarded-for': '203.0.113.9' });
  assert.equal(second.status, 429);
  await fs.rm(root, { recursive: true, force: true });
});

test('export queue retries without duplicating a report row', async () => {
  const store = new InMemoryReportStore();
  const normalized = validateAndNormalizeReport(fixtureReport({ reportId: '66666666-6666-4666-8666-666666666666' })).report;
  await store.accept({ reportId: normalized.reportId, createdAtMs: normalized.createdAtMs, receivedAtMs: Date.now(), payload: normalized, attachmentRefs: [], fingerprint: 'queue' });
  let calls = 0;
  const exporter = { async syncReport() { calls += 1; }, async syncDeleted() {}, async syncDashboards() {} };
  const first = await runSheetsExportOnce({ store, exporter, batchSize: 10, logger: { error() {} } });
  const second = await runSheetsExportOnce({ store, exporter, batchSize: 10, logger: { error() {} } });
  assert.equal(first.processed, 1);
  assert.equal(second.processed, 0);
  assert.equal(calls, 1);
});

test('export health is not green before the first successful export', async () => {
  const store = new InMemoryReportStore();
  assert.equal((await store.exporterHealth()).ok, false);
  await runSheetsExportOnce({ store, exporter: { async syncDashboards() {} }, batchSize: 10, logger: { error() {} } });
  assert.equal((await store.exporterHealth()).ok, true);
});

test('spreadsheet initialization adds only missing schema and rejects incompatible headers', async () => {
  const calls = [];
  const values = new Map([['All Reports', []], ['Bugs', []], ['General Feedback', []], ['Feature Requests', []], ['Issue Groups', []], ['Release Trends', []], ['Configuration', []]]);
  const fake = {
    async getMetadata() { return { sheets: [...values.keys()].map((title, index) => ({ properties: { title, sheetId: index + 1 } })) }; },
    async batchUpdate(requests) { calls.push(requests); },
    async getValues(sheet) { return values.get(sheet) ?? []; },
    async updateValues(sheet, range, rows) { values.set(sheet, rows); },
  };
  await GoogleSheetsClient.prototype.ensureSchema.call(fake, { requiredSheets: ['All Reports'], reportColumns: REPORT_COLUMNS, configurationRows: [['Setting', 'Values']] });
  assert.ok(calls.length > 0);
  values.set('All Reports', [['Wrong', ...REPORT_COLUMNS.slice(1)]]);
  await assert.rejects(() => GoogleSheetsClient.prototype.ensureSchema.call({ ...fake, getMetadata: fake.getMetadata }, { requiredSheets: ['All Reports'], reportColumns: REPORT_COLUMNS, configurationRows: [['Setting', 'Values']] }), /incompatible_sheet_schema/);
});

function fixtureReport(overrides = {}) {
  return {
    schemaVersion: 1,
    reportId: '11111111-1111-4111-8111-111111111111',
    createdAtMs: Date.now(),
    type: 'BUG',
    category: 'Playback',
    subcategory: 'Audio',
    severity: 'HIGH',
    description: 'Audio stopped',
    stepsToReproduce: 'Press play',
    expectedBehavior: 'Audio plays',
    actualBehavior: 'Audio stops',
    feedbackText: null,
    requestedImprovement: null,
    problemToSolve: null,
    contactEmail: null,
    deviceContext: { appVersion: '0.62.4', buildCode: 67, androidVersion: '14', apiLevel: 34, manufacturer: 'Example', model: 'Example Phone', architecture: 'arm64-v8a', screenConfiguration: '1080x2400@3', windowLayout: 'COMPACT', selectedTheme: 'graphite', networkType: 'WIFI', availableStorageCategory: 'HIGH', memoryPressure: 'NORMAL' },
    usageSummary: { windowHours: 10, approximate: true, activeListeningMinutes: 3, listeningSessions: 1, pauseResumeActions: 2, seekOperations: 0, downloadedPlaybackEvents: 0, streamedPlaybackEvents: 1, offlineEvents: 0, backgroundPlaybackEvents: 0, featureUse: {}, errorsByCategory: {} },
    diagnosticsIncluded: true,
    diagnosticWindowHours: 10,
    diagnosticEvents: [{ timestampMs: Date.now(), category: 'ERROR', action: 'PLAYBACK_ERROR', detail: { token: 'should-not-survive' } }],
    attachments: [{ displayName: 'screen.png', mimeType: 'image/png', sizeBytes: 8 }],
    consentGiven: true,
    summary: 'Audio stopped',
    frequency: 'SOMETIMES',
    ...overrides,
  };
}

async function submit(deps, base, report) {
  const boundary = 'lorekeeper-test-boundary';
  const body = multipart(boundary, report);
  return callApi(deps, 'POST', `${base}/api/v1/reports`, { 'content-type': `multipart/form-data; boundary=${boundary}` }, body);
}

async function submitWithHeaders(deps, report, headers) {
  const boundary = 'lorekeeper-test-boundary';
  return callApi(deps, 'POST', '/api/v1/reports', { 'content-type': `multipart/form-data; boundary=${boundary}`, ...headers }, multipart(boundary, report));
}

function multipart(boundary, report) {
  return Buffer.concat([
    Buffer.from(`--${boundary}\r\nContent-Disposition: form-data; name="report"\r\nContent-Type: application/json\r\n\r\n${JSON.stringify(report)}\r\n`),
    Buffer.from(`--${boundary}\r\nContent-Disposition: form-data; name="attachment_0"; filename="screen.png"\r\nContent-Type: image/png\r\n\r\n`),
    Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]),
    Buffer.from(`\r\n--${boundary}--\r\n`),
  ]);
}

function callApi(deps, method, url, headers = {}, body = Buffer.alloc(0)) {
  const request = new EventEmitter();
  request.method = method;
  request.url = url;
  request.headers = { host: 'test.local', ...headers };
  request.socket = { remoteAddress: '127.0.0.1' };
  request.destroy = () => {};
  const response = {
    status: null,
    headers: null,
    body: null,
    writeHead(status, responseHeaders) { this.status = status; this.headers = responseHeaders; },
    end(value = '') { this.body = value ? JSON.parse(value) : null; },
  };
  const result = handleRequest(request, response, deps);
  setImmediate(() => {
    if (body.length) request.emit('data', body);
    request.emit('end');
  });
  return result.then(() => response);
}
