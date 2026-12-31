import fs from 'node:fs';
import { MAX_REPORT_BYTES } from './validation.mjs';

export function loadConfig(env = process.env) {
  const required = ['FEEDBACK_HMAC_SECRET', 'FEEDBACK_STORAGE_DIR', 'DATABASE_URL'];
  const missing = required.filter((name) => !String(env[name] ?? '').trim());
  if (missing.length > 0) {
    throw new Error(`Missing required backend configuration: ${missing.join(', ')}`);
  }

  const maxBodyBytes = numberEnv(env.FEEDBACK_MAX_BODY_BYTES, 16 * 1024 * 1024);
  if (maxBodyBytes < MAX_REPORT_BYTES) {
    throw new Error(`FEEDBACK_MAX_BODY_BYTES must be at least ${MAX_REPORT_BYTES}`);
  }
  return {
    port: numberEnv(env.PORT, 8080),
    hmacSecret: String(env.FEEDBACK_HMAC_SECRET),
    previousHmacSecret: String(env.FEEDBACK_HMAC_SECRET_PREVIOUS ?? '').trim(),
    storageDir: String(env.FEEDBACK_STORAGE_DIR),
    databaseUrl: String(env.DATABASE_URL),
    metricsToken: String(env.ADMIN_METRICS_TOKEN ?? '').trim(),
    rateLimit: numberEnv(env.FEEDBACK_RATE_LIMIT, 20),
    rateWindowMs: numberEnv(env.FEEDBACK_RATE_WINDOW_MS, 60 * 60 * 1000),
    maxBodyBytes,
    retentionDays: numberEnv(env.FEEDBACK_RETENTION_DAYS, 180),
    sheetsSpreadsheetId: String(env.GOOGLE_SHEETS_SPREADSHEET_ID ?? '').trim(),
    serviceAccountJsonFile: String(env.GOOGLE_SERVICE_ACCOUNT_JSON_FILE ?? '').trim(),
    sheetsExportIntervalMs: numberEnv(env.GOOGLE_SHEETS_EXPORT_INTERVAL_MS, 5 * 60 * 1000),
    exportBatchSize: numberEnv(env.GOOGLE_SHEETS_EXPORT_BATCH_SIZE, 25),
    deletionTombstoneDays: numberEnv(env.FEEDBACK_DELETION_TOMBSTONE_DAYS, 30),
    sheetsConfigured: Boolean(String(env.GOOGLE_SHEETS_SPREADSHEET_ID ?? '').trim() && String(env.GOOGLE_SERVICE_ACCOUNT_JSON_FILE ?? '').trim()),
    sheetsConfigurationError: (Boolean(String(env.GOOGLE_SHEETS_SPREADSHEET_ID ?? '').trim()) !== Boolean(String(env.GOOGLE_SERVICE_ACCOUNT_JSON_FILE ?? '').trim())) ? 'incomplete_google_sheets_configuration' : null,
    trustedProxyIps: String(env.FEEDBACK_TRUSTED_PROXY_IPS ?? '127.0.0.1,::1')
      .split(',')
      .map((value) => value.trim())
      .filter(Boolean),
  };
}

export function ensureStorageDirectory(config) {
  fs.mkdirSync(config.storageDir, { recursive: true, mode: 0o700 });
  fs.chmodSync(config.storageDir, 0o700);
}

function numberEnv(value, fallback) {
  const number = Number.parseInt(String(value ?? ''), 10);
  return Number.isFinite(number) && number > 0 ? number : fallback;
}
