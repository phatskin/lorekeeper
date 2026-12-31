import crypto from 'node:crypto';

export class InMemoryReportStore {
  constructor() { this.records = new Map(); this.deletions = new Map(); this.exportQueue = new Map(); this.rateLimits = new Map(); this.exportControl = { lastSuccessAt: null, lastError: null }; }
  async ready() { return true; }
  async accept(record) {
    const existing = this.records.get(record.reportId);
    if (existing) return { created: false, record: structuredClone(existing) };
    const stored = structuredClone({ ...record, payloadFingerprint: record.fingerprint, status: 'ACCEPTED' });
    this.records.set(record.reportId, stored);
    this.exportQueue.set(record.reportId, { reportId: record.reportId, desiredStatus: 'ACCEPTED', payloadFingerprint: record.fingerprint, attemptCount: 0, nextAttemptAt: Date.now(), exportedAt: null, lastError: null });
    return { created: true, record: structuredClone(stored) };
  }
  async get(reportId) { const record = this.records.get(reportId); return record?.status === 'ACCEPTED' ? structuredClone(record) : null; }
  async find(reportId) { const record = this.records.get(reportId); return record ? structuredClone(record) : null; }
  async list() { return [...this.records.values()].filter((record) => record.status === 'ACCEPTED').map((record) => structuredClone(record)); }
  async requestDeletion(reportId) {
    const record = this.records.get(reportId); const journal = this.deletions.get(reportId);
    if (!record && !journal) return false;
    if (record) record.status = 'DELETED';
    this.deletions.set(reportId, { reportId, requestedAtMs: journal?.requestedAtMs ?? Date.now(), completedAtMs: null, attempts: journal?.attempts ?? 0, lastError: null });
    this.exportQueue.set(reportId, { reportId, desiredStatus: 'DELETED', payloadFingerprint: null, attemptCount: 0, nextAttemptAt: Date.now(), exportedAt: null, lastError: null });
    return true;
  }
  async finalizeDeletion(reportId) { const journal = this.deletions.get(reportId); if (!journal) return false; this.records.delete(reportId); journal.completedAtMs = Date.now(); journal.lastError = null; return true; }
  async recordDeletionFailure(reportId, error) { const journal = this.deletions.get(reportId) ?? { reportId, requestedAtMs: Date.now(), completedAtMs: null, attempts: 0 }; journal.attempts += 1; journal.lastError = String(error?.message ?? error).slice(0, 500); this.deletions.set(reportId, journal); }
  async listRetentionCandidates(cutoffMs) { return [...this.records.values()].filter((record) => record.createdAtMs < cutoffMs).map((record) => structuredClone(record)); }
  async listPendingDeletions() { return [...this.deletions.values()].filter((item) => !item.completedAtMs).map((item) => structuredClone(item)); }
  async claimExportQueue(workerId, limit, nowMs = Date.now()) {
    const claimed = [];
    for (const item of this.exportQueue.values()) {
      if (claimed.length >= limit || item.exportedAt || item.nextAttemptAt > nowMs || (item.lockedUntil && item.lockedUntil > nowMs)) continue;
      item.lockedBy = workerId; item.lockedUntil = nowMs + 60_000;
      claimed.push({ ...structuredClone(item), record: item.desiredStatus === 'ACCEPTED' ? structuredClone(this.records.get(item.reportId)) : null });
    }
    return claimed;
  }
  async markExportSuccess(reportId) { const item = this.exportQueue.get(reportId); if (!item) return; if (item.desiredStatus === 'DELETED') this.exportQueue.delete(reportId); else { item.exportedAt = Date.now(); item.lastError = null; item.lockedBy = null; item.lockedUntil = null; } }
  async markExportFailure(reportId, error, delayMs) { const item = this.exportQueue.get(reportId); if (item) { item.attemptCount += 1; item.nextAttemptAt = Date.now() + delayMs; item.lastError = String(error?.message ?? error).slice(0, 500); item.lockedBy = null; item.lockedUntil = null; } }
  async discardExport(reportId) { this.exportQueue.delete(reportId); }
  async setExporterControl({ error = null, success = false } = {}) { if (success) this.exportControl.lastSuccessAt = Date.now(); this.exportControl.lastError = error; }
  async exporterHealth() { const everSucceeded = Boolean(this.exportControl.lastSuccessAt); return { ok: everSucceeded && !this.exportControl.lastError, configured: true, everSucceeded, lastSuccessAt: this.exportControl.lastSuccessAt, lastError: this.exportControl.lastError ?? (everSucceeded ? null : 'no_successful_export') }; }
  async renewExportClaim(reportId, workerId, leaseMs = 60_000) {
    const item = this.exportQueue.get(reportId);
    if (!item || item.lockedBy !== workerId) return false;
    item.lockedUntil = Date.now() + leaseMs;
    return true;
  }
  async allowRateLimit(key, limit, windowMs, nowMs = Date.now()) { const item = this.rateLimits.get(key); if (!item || nowMs - item.startedAt >= windowMs) this.rateLimits.set(key, { startedAt: nowMs, count: 1, lastSeenAt: nowMs }); else { item.count += 1; item.lastSeenAt = nowMs; } return this.rateLimits.get(key).count <= limit; }
  async cleanupRateLimits(beforeMs) { for (const [key, value] of this.rateLimits) if (value.lastSeenAt < beforeMs) this.rateLimits.delete(key); }
  async cleanupExportQueue(beforeMs) { for (const [key, value] of this.exportQueue) if (value.exportedAt && value.exportedAt < beforeMs) this.exportQueue.delete(key); }
  async cleanupDeletionJournal(beforeMs) { for (const [key, value] of this.deletions) if (value.completedAtMs && value.completedAtMs < beforeMs) this.deletions.delete(key); }
}

export async function createPostgresReportStore(databaseUrl) { const { Pool } = await import('pg'); return new PostgresReportStore(new Pool({ connectionString: databaseUrl, max: 5 })); }

class PostgresReportStore {
  constructor(pool) { this.pool = pool; }
  async ready() { await this.pool.query('SELECT 1'); return true; }
  async accept(record) {
    const client = await this.pool.connect();
    try {
      await client.query('BEGIN');
      const inserted = await client.query(`INSERT INTO feedback_reports
        (report_id,schema_version,canonical_schema_version,canonical_category_id,canonical_summary,canonical_frequency,release_channel,created_at,received_at,report_type,category,subcategory,severity,app_version,payload,payload_fingerprint,status,attachment_refs)
        VALUES($1,$2,$2,$13,$14,$15,$16,to_timestamp($3/1000.0),to_timestamp($4/1000.0),$5,$6,$7,$8,$9,$10::jsonb,$11,'ACCEPTED',$12::jsonb)
        ON CONFLICT(report_id) DO NOTHING RETURNING report_id`, [record.reportId, record.payload.schemaVersion, record.payload.createdAtMs, record.receivedAtMs, record.payload.type, record.payload.category, record.payload.subcategory, record.payload.severity, record.payload.deviceContext.appVersion, JSON.stringify(record.payload), record.fingerprint, JSON.stringify(record.attachmentRefs), record.payload.category, record.payload.summary, record.payload.frequency, record.payload.releaseChannel]);
      const result = await client.query(reportSelect('report_id=$1'), [record.reportId]);
      if (inserted.rowCount === 1) await client.query(`INSERT INTO feedback_export_queue(report_id,desired_status,payload_fingerprint,next_attempt_at,updated_at) VALUES($1,'ACCEPTED',$2,NOW(),NOW())
        ON CONFLICT(report_id) DO UPDATE SET desired_status='ACCEPTED',payload_fingerprint=EXCLUDED.payload_fingerprint,
        exported_at=CASE WHEN feedback_export_queue.payload_fingerprint IS DISTINCT FROM EXCLUDED.payload_fingerprint THEN NULL ELSE feedback_export_queue.exported_at END,
        next_attempt_at=NOW(),updated_at=NOW(),last_error=NULL`, [record.reportId, record.fingerprint]);
      await client.query('COMMIT'); return { created: inserted.rowCount === 1, record: fromRow(result.rows[0]) };
    } catch (error) { await client.query('ROLLBACK'); throw error; } finally { client.release(); }
  }
  async get(reportId) { const result = await this.pool.query(reportSelect("report_id=$1 AND status='ACCEPTED'"), [reportId]); return result.rowCount ? fromRow(result.rows[0]) : null; }
  async find(reportId) { const result = await this.pool.query(reportSelect('report_id=$1'), [reportId]); return result.rowCount ? fromRow(result.rows[0]) : null; }
  async list() { const result = await this.pool.query(`${reportSelect("status='ACCEPTED")} ORDER BY created_at DESC`); return result.rows.map(fromRow); }
  async requestDeletion(reportId) {
    const client = await this.pool.connect();
    try {
      await client.query('BEGIN');
      const found = await client.query('SELECT report_id FROM feedback_reports WHERE report_id=$1 FOR UPDATE', [reportId]);
      const journal = await client.query('SELECT report_id FROM feedback_report_deletions WHERE report_id=$1', [reportId]);
      if (!found.rowCount && !journal.rowCount) { await client.query('ROLLBACK'); return false; }
      await client.query(`INSERT INTO feedback_report_deletions(report_id) VALUES($1) ON CONFLICT(report_id) DO UPDATE SET attempts=feedback_report_deletions.attempts+1,last_error=NULL`, [reportId]);
      await client.query(`UPDATE feedback_reports SET status='DELETED',deleted_at=COALESCE(deleted_at,NOW()) WHERE report_id=$1`, [reportId]);
      await client.query(`INSERT INTO feedback_export_queue(report_id,desired_status,next_attempt_at,updated_at) VALUES($1,'DELETED',NOW(),NOW()) ON CONFLICT(report_id) DO UPDATE SET desired_status='DELETED',payload_fingerprint=NULL,exported_at=NULL,next_attempt_at=NOW(),updated_at=NOW(),last_error=NULL`, [reportId]);
      await client.query('COMMIT'); return true;
    } catch (error) { await client.query('ROLLBACK'); throw error; } finally { client.release(); }
  }
  async finalizeDeletion(reportId) {
    const client = await this.pool.connect();
    try { await client.query('BEGIN'); const result = await client.query("DELETE FROM feedback_reports WHERE report_id=$1 AND status='DELETED'", [reportId]); await client.query('UPDATE feedback_report_deletions SET completed_at=NOW(),last_error=NULL WHERE report_id=$1', [reportId]); await client.query('COMMIT'); return result.rowCount > 0; }
    catch (error) { await client.query('ROLLBACK'); throw error; } finally { client.release(); }
  }
  async recordDeletionFailure(reportId, error) { await this.pool.query('UPDATE feedback_report_deletions SET attempts=attempts+1,last_error=$2 WHERE report_id=$1', [reportId, String(error?.message ?? error).slice(0, 500)]); }
  async listRetentionCandidates(cutoffMs) { const result = await this.pool.query(`${reportSelect('created_at < to_timestamp($1/1000.0)')}`, [cutoffMs]); return result.rows.map(fromRow); }
  async listPendingDeletions() { const result = await this.pool.query('SELECT report_id,EXTRACT(EPOCH FROM requested_at)*1000 AS requested_at_ms,attempts,last_error FROM feedback_report_deletions WHERE completed_at IS NULL'); return result.rows.map((row) => ({ reportId: row.report_id, requestedAtMs: Number(row.requested_at_ms), attempts: row.attempts, lastError: row.last_error })); }
  async claimExportQueue(workerId, limit, nowMs = Date.now()) {
    const client = await this.pool.connect();
    try {
      await client.query('BEGIN'); const result = await client.query(`SELECT report_id,desired_status,attempt_count FROM feedback_export_queue WHERE exported_at IS NULL AND next_attempt_at<=to_timestamp($1/1000.0) AND (locked_until IS NULL OR locked_until<NOW()) ORDER BY next_attempt_at,updated_at LIMIT $2 FOR UPDATE SKIP LOCKED`, [nowMs, limit]); const entries = [];
      for (const row of result.rows) { await client.query("UPDATE feedback_export_queue SET locked_by=$2,locked_until=NOW()+INTERVAL '60 seconds',updated_at=NOW() WHERE report_id=$1", [row.report_id, workerId]); const record = row.desired_status === 'ACCEPTED' ? (await client.query(reportSelect('report_id=$1'), [row.report_id])).rows[0] : null; entries.push({ reportId: row.report_id, desiredStatus: row.desired_status, attemptCount: row.attempt_count, record: record ? fromRow(record) : null }); }
      await client.query('COMMIT'); return entries;
    } catch (error) { await client.query('ROLLBACK'); throw error; } finally { client.release(); }
  }
  async markExportSuccess(reportId) { await this.pool.query(`WITH item AS (SELECT desired_status FROM feedback_export_queue WHERE report_id=$1) DELETE FROM feedback_export_queue WHERE report_id=$1 AND (SELECT desired_status FROM item)='DELETED'`, [reportId]); await this.pool.query("UPDATE feedback_export_queue SET exported_at=NOW(),last_error=NULL,locked_by=NULL,locked_until=NULL,updated_at=NOW() WHERE report_id=$1 AND desired_status<>'DELETED'", [reportId]); }
  async markExportFailure(reportId, error, delayMs) { await this.pool.query("UPDATE feedback_export_queue SET attempt_count=attempt_count+1,next_attempt_at=NOW()+($2::double precision/1000)*INTERVAL '1 second',last_error=$3,locked_by=NULL,locked_until=NULL,updated_at=NOW() WHERE report_id=$1", [reportId, delayMs, String(error?.message ?? error).slice(0, 500)]); }
  async renewExportClaim(reportId, workerId, leaseMs = 60_000) { const result = await this.pool.query("UPDATE feedback_export_queue SET locked_until=NOW()+($3::double precision/1000)*INTERVAL '1 second',updated_at=NOW() WHERE report_id=$1 AND locked_by=$2 AND exported_at IS NULL", [reportId, workerId, leaseMs]); return result.rowCount === 1; }
  async discardExport(reportId) { await this.pool.query('DELETE FROM feedback_export_queue WHERE report_id=$1', [reportId]); }
  async setExporterControl({ error = null, success = false } = {}) { await this.pool.query('UPDATE feedback_export_control SET last_run_at=NOW(),last_success_at=CASE WHEN $1 THEN NOW() ELSE last_success_at END,last_error=$2,updated_at=NOW() WHERE singleton_id=1', [success, error ? String(error).slice(0, 500) : null]); }
  async exporterHealth() { const result = await this.pool.query('SELECT last_success_at,last_error FROM feedback_export_control WHERE singleton_id=1'); const row = result.rows[0]; const everSucceeded = Boolean(row?.last_success_at); return { ok: everSucceeded && !row?.last_error, configured: true, everSucceeded, lastSuccessAt: row?.last_success_at ?? null, lastError: row?.last_error ?? (everSucceeded ? null : 'no_successful_export') }; }
  async allowRateLimit(key, limit, windowMs) { const result = await this.pool.query(`INSERT INTO feedback_rate_limits(key_hash,window_started_at,request_count,last_seen_at) VALUES($1,NOW(),1,NOW()) ON CONFLICT(key_hash) DO UPDATE SET window_started_at=CASE WHEN EXTRACT(EPOCH FROM(NOW()-feedback_rate_limits.window_started_at))*1000 >= $3 THEN NOW() ELSE feedback_rate_limits.window_started_at END,request_count=CASE WHEN EXTRACT(EPOCH FROM(NOW()-feedback_rate_limits.window_started_at))*1000 >= $3 THEN 1 ELSE feedback_rate_limits.request_count+1 END,last_seen_at=NOW() RETURNING request_count <= $2 AS allowed`, [key, limit, windowMs]); return result.rows[0].allowed; }
  async cleanupRateLimits(beforeMs) { await this.pool.query('DELETE FROM feedback_rate_limits WHERE last_seen_at<to_timestamp($1/1000.0)', [beforeMs]); }
  async cleanupExportQueue(beforeMs) { await this.pool.query('DELETE FROM feedback_export_queue WHERE exported_at IS NOT NULL AND updated_at<to_timestamp($1/1000.0)', [beforeMs]); }
  async cleanupDeletionJournal(beforeMs) { await this.pool.query('DELETE FROM feedback_report_deletions WHERE completed_at IS NOT NULL AND completed_at<to_timestamp($1/1000.0)', [beforeMs]); }
}

function reportSelect(where) { return `SELECT report_id,schema_version,EXTRACT(EPOCH FROM created_at)*1000 AS created_at_ms,EXTRACT(EPOCH FROM received_at)*1000 AS received_at_ms,report_type,category,subcategory,severity,app_version,payload,payload_fingerprint,status,attachment_refs FROM feedback_reports WHERE ${where}`; }
function fromRow(row) { return { reportId: row.report_id, createdAtMs: Number(row.created_at_ms), receivedAtMs: Number(row.received_at_ms), payload: row.payload, payloadFingerprint: row.payload_fingerprint, status: row.status, attachmentRefs: row.attachment_refs ?? [] }; }
export function reportFingerprint(record) { return crypto.createHash('sha256').update(JSON.stringify(record.payload)).digest('hex'); }
