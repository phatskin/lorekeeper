import { createPostgresReportStore } from './store.mjs';
import { loadConfig } from './config.mjs';
import { runSheetsExportOnce } from './export-runner.mjs';
import { GoogleSheetsClient, SheetsExporter } from './sheets.mjs';

const config = loadConfig();
if (!config.sheetsSpreadsheetId || !config.serviceAccountJsonFile) throw new Error('Google Sheets export requires GOOGLE_SHEETS_SPREADSHEET_ID and GOOGLE_SERVICE_ACCOUNT_JSON_FILE');
const store = await createPostgresReportStore(config.databaseUrl);
const exporter = new SheetsExporter({ store, sheetsClient: new GoogleSheetsClient({ spreadsheetId: config.sheetsSpreadsheetId, serviceAccountJsonFile: config.serviceAccountJsonFile }) });
const result = await runSheetsExportOnce({ store, exporter, batchSize: config.exportBatchSize });
console.log(JSON.stringify({ event: 'feedback_sheets_export_completed', ...result }));
