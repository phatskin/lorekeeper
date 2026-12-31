import crypto from 'node:crypto';

export async function runSheetsExportOnce({ store, exporter, batchSize = 25, logger = console, workerId = crypto.randomUUID() }) {
  await store.setExporterControl?.({ error: null });
  try {
    const entries = await store.claimExportQueue(workerId, batchSize);
    let failures = 0;
    for (const entry of entries) {
      const heartbeat = setInterval(() => { void store.renewExportClaim?.(entry.reportId, workerId); }, 20_000);
      try {
        if (entry.desiredStatus === 'DELETED') await exporter.syncDeleted(entry.reportId);
        else if (entry.record) await exporter.syncReport(entry.record);
        await store.markExportSuccess(entry.reportId);
      } catch (error) {
        const delay = Math.min(24 * 60 * 60 * 1000, 1_000 * (2 ** Math.min(entry.attemptCount ?? 0, 10)));
        await store.markExportFailure(entry.reportId, error, delay);
        failures += 1;
        logger.error?.(JSON.stringify({ event: 'feedback_sheets_export_failed', reportId: entry.reportId, error: String(error?.message ?? error).slice(0, 160) }));
      } finally {
        clearInterval(heartbeat);
      }
    }
    await exporter.syncDashboards();
    await store.setExporterControl?.(failures ? { error: `${failures}_report_exports_failed` } : { success: true });
    return { processed: entries.length, failures };
  } catch (error) { await store.setExporterControl?.({ error: String(error?.message ?? error) }); throw error; }
}

export function startSheetsExportLoop({ intervalMs, runOnce, logger = console }) {
  let running = false; let stopped = false;
  const tick = async () => { if (stopped || running) return; running = true; try { await runOnce(); } catch (error) { logger.error?.(JSON.stringify({ event: 'feedback_sheets_export_cycle_failed', error: String(error?.message ?? error).slice(0, 160) })); } finally { running = false; } };
  void tick();
  const timer = setInterval(tick, intervalMs);
  return () => { stopped = true; clearInterval(timer); };
}
