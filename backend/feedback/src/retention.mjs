import { PrivateAttachmentStore } from './attachments.mjs';
import { loadConfig } from './config.mjs';
import { createPostgresReportStore } from './store.mjs';

export async function runRetention({ config, store, attachments, now = Date.now, logger = console }) {
  const cutoff = now() - config.retentionDays * 24 * 60 * 60 * 1000;
  let deleted = 0; let failures = 0;
  const candidates = [...await store.listRetentionCandidates(cutoff), ...await store.listPendingDeletions()];
  const ids = new Set([
    ...candidates.map((item) => item.reportId),
    ...(await store.list()).map((item) => item.reportId),
    ...(await store.listPendingDeletions()).map((item) => item.reportId),
  ]);
  for (const item of candidates) {
    try {
      if (!await store.requestDeletion(item.reportId)) continue;
      await attachments.remove(item.reportId);
      await store.finalizeDeletion(item.reportId);
      if (!config.sheetsSpreadsheetId || !config.serviceAccountJsonFile) await store.discardExport?.(item.reportId);
      deleted += 1;
    } catch (error) {
      failures += 1;
      await store.recordDeletionFailure?.(item.reportId, error);
      logger.error?.(JSON.stringify({ event: 'feedback_retention_delete_failed', reportId: item.reportId, error: String(error?.message ?? error).slice(0, 160) }));
    }
  }
  for (const reportId of await attachments.listReportIds()) {
    if (ids.has(reportId)) continue;
    try { await attachments.remove(reportId); deleted += 1; } catch { failures += 1; }
  }
  await attachments.cleanupStaging?.(24 * 60 * 60 * 1000, now());
  await store.cleanupRateLimits?.(now() - config.rateWindowMs * 2);
  await store.cleanupExportQueue?.(cutoff);
  await store.cleanupDeletionJournal?.(now() - (config.deletionTombstoneDays ?? 30) * 24 * 60 * 60 * 1000);
  const result = { event: 'feedback_retention_completed', retentionDays: config.retentionDays, deleted, failures };
  logger.info?.(JSON.stringify(result));
  if (failures) throw new Error(`retention_failed_${failures}`);
  return result;
}

if (import.meta.url === `file://${process.argv[1]}`) {
  const config = loadConfig();
  const store = await createPostgresReportStore(config.databaseUrl);
  const attachments = new PrivateAttachmentStore(config.storageDir);
  try { await runRetention({ config, store, attachments }); } finally { await store.pool?.end?.(); }
}
