import { createPostgresReportStore } from './store.mjs';
import { ensureStorageDirectory, loadConfig } from './config.mjs';
import { PrivateAttachmentStore } from './attachments.mjs';
import { createFeedbackServer } from './server.mjs';
import { GoogleSheetsClient, SheetsExporter } from './sheets.mjs';
import { runSheetsExportOnce, startSheetsExportLoop } from './export-runner.mjs';

const config = loadConfig();
ensureStorageDirectory(config);
const store = await createPostgresReportStore(config.databaseUrl);
const server = createFeedbackServer({ config, store, attachmentStore: new PrivateAttachmentStore(config.storageDir) });
let stopExporter = () => {};
if (config.sheetsConfigured) {
  const exporter = new SheetsExporter({ store, sheetsClient: new GoogleSheetsClient({ spreadsheetId: config.sheetsSpreadsheetId, serviceAccountJsonFile: config.serviceAccountJsonFile }) });
  stopExporter = startSheetsExportLoop({ intervalMs: config.sheetsExportIntervalMs, runOnce: () => runSheetsExportOnce({ store, exporter, batchSize: config.exportBatchSize }) });
}
server.listen(config.port, '127.0.0.1', () => console.log(JSON.stringify({ event: 'feedback_backend_started', port: config.port, sheetsExporter: config.sheetsConfigured, sheetsConfigurationError: config.sheetsConfigurationError })));
const shutdown = () => { stopExporter(); server.close(() => process.exit(0)); };
process.once('SIGTERM', shutdown);
process.once('SIGINT', shutdown);
