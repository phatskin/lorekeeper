import crypto from 'node:crypto';
import http from 'node:http';
import { PrivateAttachmentStore, imageSignatureMatches } from './attachments.mjs';
import { SlidingWindowRateLimiter } from './rate-limit.mjs';
import { MAX_ATTACHMENTS, MAX_ATTACHMENT_BYTES, MAX_REPORT_BYTES, fingerprintReport, validateAndNormalizeReport } from './validation.mjs';

export function createFeedbackServer({ config, store, attachmentStore = new PrivateAttachmentStore(config.storageDir), rateLimiter = new SlidingWindowRateLimiter({ limit: config.rateLimit, windowMs: config.rateWindowMs }), now = () => Date.now(), logger = console }) {
  const metrics = { accepted: 0, duplicate: 0, rejected: 0, rateLimited: 0, failures: 0, deleted: 0 };
  return http.createServer((request, response) => handleRequest(request, response, { config, store, attachmentStore, rateLimiter, now, logger, metrics }));
}

export async function handleRequest(request, response, deps) {
  const started = deps.now();
  const requestId = crypto.randomUUID();
  const route = new URL(request.url ?? '/', `http://${request.headers.host ?? 'localhost'}`).pathname;
  const finish = (status, body = null, headers = {}) => {
    const payload = body == null ? '' : JSON.stringify(body);
    response.writeHead(status, { 'content-type': 'application/json; charset=utf-8', 'cache-control': 'no-store', ...headers });
    response.end(payload);
    deps.logger.info?.(JSON.stringify({ event: 'feedback_request', requestId, method: request.method, route, status, durationMs: deps.now() - started }));
  };

  try {
    if (request.method === 'GET' && route === '/healthz') return finish(200, { ok: true });
    if (request.method === 'GET' && route === '/readyz') {
      try { await deps.store.ready?.(); return finish(200, { ok: true }); }
      catch { return finish(503, { ok: false }); }
    }
    if (request.method === 'GET' && route === '/exporterz') {
      if (!deps.config.metricsToken || request.headers.authorization !== `Bearer ${deps.config.metricsToken}`) return finish(401, { error: 'unauthorized' });
      if (!deps.config.sheetsConfigured) return finish(503, { ok: false, configured: false, reason: deps.config.sheetsConfigurationError ?? 'not_configured' });
      const health = await deps.store.exporterHealth?.() ?? { ok: true };
      return finish(health.ok ? 200 : 503, { ok: Boolean(health.ok), configured: true, everSucceeded: Boolean(health.everSucceeded), lastSuccessAt: health.lastSuccessAt ?? null, reason: health.lastError ?? null });
    }
    if (request.method === 'GET' && route === '/metrics') {
      if (!deps.config.metricsToken || request.headers.authorization !== `Bearer ${deps.config.metricsToken}`) return finish(401, { error: 'unauthorized' });
      return finish(200, deps.metrics);
    }

    const reportMatch = route.match(/^\/api\/v1\/reports\/([^/]+)(?:\/status)?$/);
    if (request.method === 'POST' && route === '/api/v1/reports') return await acceptReport(request, finish, deps);
    if (reportMatch && request.method === 'GET' && route.endsWith('/status')) return await statusReport(reportMatch[1], request, finish, deps);
    if (reportMatch && request.method === 'DELETE' && !route.endsWith('/status')) return await deleteReport(reportMatch[1], request, finish, deps);
    return finish(404, { error: 'not_found' });
  } catch (error) {
    if (error?.code === 'request_too_large') return finish(413, { error: 'request_too_large' });
    deps.metrics.failures += 1;
    deps.logger.error?.(JSON.stringify({ event: 'feedback_failure', requestId, route, error: String(error?.code ?? error?.message ?? 'internal_error').slice(0, 120) }));
    return finish(500, { error: 'internal_error' });
  }
}

async function acceptReport(request, finish, deps) {
  const key = clientKey(request, deps.config);
  const allowed = deps.store.allowRateLimit
    ? await deps.store.allowRateLimit(rateLimitKey(key, deps.config.hmacSecret), deps.config.rateLimit, deps.config.rateWindowMs)
    : deps.rateLimiter.allow(key);
  if (!allowed) {
    deps.metrics.rateLimited += 1;
    return finish(429, { error: 'rate_limited' }, { 'retry-after': '3600' });
  }
  const body = await readBody(request, deps.config.maxBodyBytes);
  let parsed;
  try {
    parsed = parseSubmission(body, request.headers['content-type']);
  } catch {
    deps.metrics.rejected += 1;
    return finish(400, { error: 'invalid_submission_encoding' });
  }
  if (!parsed.report) {
    deps.metrics.rejected += 1;
    return finish(400, { error: 'report_json_required' });
  }
  if (parsed.reportBytes > MAX_REPORT_BYTES) return finish(413, { error: 'report_too_large' });
  if (parsed.attachments.length > MAX_ATTACHMENTS) return finish(400, { error: 'too_many_attachments' });
  if (parsed.attachments.some((part) => part.data.length > MAX_ATTACHMENT_BYTES)) return finish(413, { error: 'attachment_too_large' });
  if (parsed.attachments.some((part) => !String(part.mimeType).toLowerCase().startsWith('image/'))) return finish(400, { error: 'unsupported_attachment_type' });
  if (parsed.attachments.some((part) => !imageSignatureMatches(part.mimeType, part.data))) return finish(400, { error: 'invalid_image_content' });
  const validation = validateAndNormalizeReport(parsed.report, deps.now());
  if (!validation.ok) {
    deps.metrics.rejected += 1;
    return finish(400, { error: validation.error });
  }
  if (validation.report.diagnosticsIncluded) validation.report.diagnosticsReference = `diagnostics:${validation.report.reportId}`;
  if (request.headers['idempotency-key'] && request.headers['idempotency-key'] !== validation.report.reportId) return finish(400, { error: 'idempotency_key_mismatch' });
  if (parsed.attachments.length !== validation.report.attachments.length) return finish(400, { error: 'attachment_count_mismatch' });
  if (parsed.attachments.some((part, index) => part.data.length !== validation.report.attachments[index].sizeBytes)) return finish(400, { error: 'attachment_size_mismatch' });

  const incomingAttachmentHashes = parsed.attachments.map((part) => ({ sha256: crypto.createHash('sha256').update(part.data).digest('hex') }));
  const incomingFingerprint = fingerprintReport(validation.report, incomingAttachmentHashes);
  const existing = await deps.store.find?.(validation.report.reportId);
  if (existing) {
    if (existing.payloadFingerprint && existing.payloadFingerprint !== incomingFingerprint) {
      deps.metrics.rejected += 1;
      return finish(409, { error: 'report_id_conflict' });
    }
    deps.metrics.duplicate += 1;
    return finish(200, acceptedResponse(existing, deps.config.hmacSecret));
  }

  const stagingId = crypto.randomUUID();
  const saved = await deps.attachmentStore.save(validation.report.reportId, parsed.attachments, stagingId);
  const record = {
    reportId: validation.report.reportId,
    receivedAtMs: deps.now(),
    payload: validation.report,
    attachmentRefs: saved.map(({ id, mimeType, sizeBytes, sha256 }) => ({ id, mimeType, sizeBytes, sha256 })),
  };
  record.fingerprint = fingerprintReport(validation.report, saved);
  let accepted;
  try {
    accepted = await deps.store.accept(record);
  } catch (error) {
    await deps.attachmentStore.removeStaging?.(stagingId);
    throw error;
  }
  if (!accepted.created) {
    await deps.attachmentStore.removeStaging?.(stagingId);
    if (accepted.record.payloadFingerprint && accepted.record.payloadFingerprint !== record.fingerprint) {
      deps.metrics.rejected += 1;
      return finish(409, { error: 'report_id_conflict' });
    }
    deps.metrics.duplicate += 1;
  } else {
    try {
      await deps.attachmentStore.promote?.(stagingId, validation.report.reportId);
    } catch (error) {
      await deps.store.requestDeletion?.(validation.report.reportId);
      await deps.store.finalizeDeletion?.(validation.report.reportId);
      await deps.attachmentStore.removeStaging?.(stagingId);
      throw error;
    }
    deps.metrics.accepted += 1;
  }
  return finish(accepted.created ? 201 : 200, acceptedResponse(accepted.record, deps.config.hmacSecret));
}

async function statusReport(reportId, request, finish, deps) {
  const report = await deps.store.get(reportId);
  if (!report || !authorized(request, reportId, deps.config)) return finish(404, { error: 'not_found' });
  return finish(200, { reportId, status: report.status, receivedAtMs: report.receivedAtMs });
}

async function deleteReport(reportId, request, finish, deps) {
  if (!authorized(request, reportId, deps.config)) return finish(404, { error: 'not_found' });
  const requested = await (deps.store.requestDeletion ? deps.store.requestDeletion(reportId) : deps.store.remove(reportId));
  if (!requested) return finish(404, { error: 'not_found' });
  try {
    await deps.attachmentStore.remove(reportId);
    await (deps.store.finalizeDeletion ? deps.store.finalizeDeletion(reportId) : Promise.resolve());
    if (!deps.config.sheetsSpreadsheetId || !deps.config.serviceAccountJsonFile) await deps.store.discardExport?.(reportId);
    deps.metrics.deleted += 1;
  } catch (error) {
    await deps.store.recordDeletionFailure?.(reportId, error);
    throw error;
  }
  return finish(204, null, { 'content-length': '0' });
}

function acceptedResponse(record, secret) {
  return { reportId: record.reportId, status: record.status, capability: capabilityFor(secret, record.reportId) };
}

export function capabilityFor(secret, reportId) {
  return crypto.createHmac('sha256', secret).update(`lorekeeper-feedback:${reportId}`).digest('base64url');
}

function authorized(request, reportId, config) {
  const value = request.headers.authorization;
  if (typeof value !== 'string') return false;
  return [config.hmacSecret, config.previousHmacSecret].filter(Boolean).some((secret) => {
    const expected = `Bearer ${capabilityFor(secret, reportId)}`;
    return value.length === expected.length && crypto.timingSafeEqual(Buffer.from(value), Buffer.from(expected));
  });
}

function parseSubmission(body, contentType = '') {
  if (contentType.startsWith('application/json')) {
    return { report: JSON.parse(body.toString('utf8')), attachments: [], reportBytes: body.length };
  }
  const boundaryMatch = contentType.match(/boundary=(?:"([^"]+)"|([^;]+))/i);
  if (!boundaryMatch) return { report: null, attachments: [] };
  const boundary = Buffer.from(`--${boundaryMatch[1] ?? boundaryMatch[2]}`);
  const parts = [];
  let offset = 0;
  while (true) {
    const start = body.indexOf(boundary, offset);
    if (start < 0) break;
    const contentStart = start + boundary.length;
    if (body.slice(contentStart, contentStart + 2).equals(Buffer.from('--'))) break;
    const headerStart = contentStart + 2;
    const headerEnd = body.indexOf(Buffer.from('\r\n\r\n'), headerStart);
    if (headerEnd < 0) break;
    const headers = body.slice(headerStart, headerEnd).toString('utf8');
    const dataStart = headerEnd + 4;
    const nextBoundary = body.indexOf(boundary, dataStart);
    if (nextBoundary < 0) break;
    const dataEnd = nextBoundary - 2;
    const data = body.subarray(dataStart, dataEnd);
    const disposition = headers.match(/content-disposition:\s*form-data;\s*name="([^"]+)"(?:;\s*filename="([^"]*)")?/i);
    const mimeType = headers.match(/content-type:\s*([^\r\n]+)/i)?.[1]?.trim() ?? 'application/octet-stream';
    if (disposition?.[1] === 'report') parts.push({ name: 'report', data });
    else if (disposition?.[1]?.startsWith('attachment_')) parts.push({ name: disposition[1], filename: disposition[2], mimeType, data });
    offset = nextBoundary;
  }
  const reportPart = parts.find((part) => part.name === 'report');
  return { report: reportPart ? JSON.parse(reportPart.data.toString('utf8')) : null, attachments: parts.filter((part) => part.name !== 'report'), reportBytes: reportPart?.data.length ?? 0 };
}

function readBody(request, maxBytes) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let size = 0;
    request.on('data', (chunk) => {
      size += chunk.length;
      if (size > maxBytes) {
        reject(Object.assign(new Error('request_too_large'), { code: 'request_too_large' }));
        request.destroy();
        return;
      }
      chunks.push(chunk);
    });
    request.on('end', () => resolve(Buffer.concat(chunks)));
    request.on('error', reject);
  });
}

function clientKey(request, config = {}) {
  const remote = request.socket?.remoteAddress || 'unknown';
  const trusted = (config.trustedProxyIps ?? ['127.0.0.1', '::1']).includes(remote);
  if (trusted) {
    const forwarded = String(request.headers['x-forwarded-for'] ?? '').split(',')[0].trim();
    return forwarded || String(request.headers['x-real-ip'] ?? '').trim() || remote;
  }
  return remote;
}

function rateLimitKey(value, secret) {
  return crypto.createHmac('sha256', secret).update(`rate-limit:${value}`).digest('hex');
}
