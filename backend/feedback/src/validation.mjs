import crypto from 'node:crypto';

export const SCHEMA_VERSION = 2;
export const LEGACY_SCHEMA_VERSION = 1;
export const MAX_REPORT_BYTES = 512 * 1024;
export const MAX_ATTACHMENT_BYTES = 5 * 1024 * 1024;
export const MAX_ATTACHMENTS = 3;
export const MAX_DIAGNOSTIC_EVENTS = 512;
export const MAX_TEXT_LENGTH = 8_000;
export const MAX_SUMMARY_LENGTH = 120;
export const MAX_DESCRIPTION_LENGTH = 5_000;
export const MAX_STEPS_LENGTH = 3_000;

const REPORT_TYPES = new Set(['BUG', 'FEEDBACK', 'FEATURE']);
const SEVERITIES = new Set(['MINOR', 'MODERATE', 'MAJOR', 'CRITICAL']);
const LEGACY_SEVERITY_MAP = { LOW: 'MINOR', MEDIUM: 'MODERATE', HIGH: 'MAJOR', BLOCKING: 'CRITICAL' };
const FREQUENCIES = new Set(['ONCE', 'RARELY', 'SOMETIMES', 'FREQUENTLY', 'EVERY_TIME']);
const CATEGORIES = new Set(['playback_audio', 'progress_sync', 'plex_connectivity', 'downloads_offline', 'library_collections', 'chapters_bookmarks', 'story_completion', 'sleep_timer', 'interface_navigation', 'performance_battery', 'appearance_themes', 'other']);
const LEGACY_CATEGORY_MAP = { Playback: 'playback_audio', Downloads: 'downloads_offline', 'Plex sync': 'plex_connectivity', Appearance: 'appearance_themes', Navigation: 'interface_navigation' };
const SENSITIVE = /(?:(?:plex[-_ ]?)?token|password|authorization|cookie|secret|api[-_ ]?key)\s*[:=]\s*[^\s,;]+/gi;
const URL = /https?:\/\/[^\s)\]}>"']+/gi;
const PATH = /(?<![A-Za-z0-9])(?:\/(?:[^\s/]+\/)+[^\s]+|[A-Za-z]:\\[^\s]+)/g;

export function validateAndNormalizeReport(input, nowMs = Date.now()) {
  if (!isObject(input)) return failure('payload_must_be_an_object');
  if (![LEGACY_SCHEMA_VERSION, SCHEMA_VERSION].includes(input.schemaVersion)) return failure('unsupported_schema_version');
  if (!/^[0-9a-f]{8}-[0-9a-f-]{27,36}$/i.test(String(input.reportId ?? ''))) return failure('invalid_report_id');
  if (!Number.isSafeInteger(input.createdAtMs)) return failure('invalid_created_at');
  if (input.createdAtMs < nowMs - 90 * 24 * 60 * 60 * 1000 || input.createdAtMs > nowMs + 24 * 60 * 60 * 1000) {
    return failure('created_at_out_of_range');
  }
  if (!REPORT_TYPES.has(input.type)) return failure('invalid_type');
  const legacy = input.schemaVersion === LEGACY_SCHEMA_VERSION;
  const categoryId = CATEGORIES.has(input.category) ? input.category : LEGACY_CATEGORY_MAP[input.category];
  if ((!categoryId && !legacy) || (!legacy && !CATEGORIES.has(input.category))) return failure('category_required');
  if (input.severity != null && !SEVERITIES.has(input.severity) && !(legacy && LEGACY_SEVERITY_MAP[input.severity])) return failure('invalid_severity');
  if (!legacy && input.type === 'BUG' && !FREQUENCIES.has(input.frequency)) return failure('frequency_required');
  if (!legacy && input.type !== 'BUG' && (input.severity != null || input.frequency != null || String(input.stepsToReproduce ?? '').trim() !== '')) return failure('bug_fields_only');
  if (!legacy && !nonEmptyText(input.summary, MAX_SUMMARY_LENGTH)) return failure('summary_required');
  if (!legacy && !nonEmptyText(input.description, MAX_DESCRIPTION_LENGTH)) return failure('description_required');
  if (input.consentGiven !== true) return failure('consent_required');
  if (input.contactEmail != null && String(input.contactEmail).trim() !== '' && !/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(String(input.contactEmail).trim())) return failure('invalid_contact_email');
  if (input.diagnosticsIncluded && !Array.isArray(input.diagnosticEvents)) return failure('invalid_diagnostics');
  if (!Array.isArray(input.attachments) || input.attachments.length > MAX_ATTACHMENTS) return failure('too_many_attachments');

  const normalizedAttachments = input.attachments.map(normalizeAttachment);
  if (normalizedAttachments.some((item) => item.error)) return failure('invalid_attachment_metadata');

  const normalized = {
    schemaVersion: SCHEMA_VERSION,
    reportId: String(input.reportId),
    createdAtMs: input.createdAtMs,
    type: input.type,
    category: categoryId ?? clean(input.category, 80),
    legacyCategory: legacy && (!categoryId || input.category !== categoryId) ? clean(input.category, 80) : null,
    subcategory: optionalText(input.subcategory, 80),
    summary: optionalText(input.summary, MAX_SUMMARY_LENGTH),
    severity: input.severity == null ? null : (SEVERITIES.has(input.severity) ? input.severity : LEGACY_SEVERITY_MAP[input.severity]),
    frequency: FREQUENCIES.has(input.frequency) ? input.frequency : null,
    description: optionalText(input.description, MAX_DESCRIPTION_LENGTH),
    stepsToReproduce: optionalText(input.stepsToReproduce, MAX_STEPS_LENGTH),
    expectedBehavior: optionalText(input.expectedBehavior),
    actualBehavior: optionalText(input.actualBehavior),
    feedbackText: optionalText(input.feedbackText),
    requestedImprovement: optionalText(input.requestedImprovement),
    problemToSolve: optionalText(input.problemToSolve),
    contactEmail: optionalText(input.contactEmail, 254),
    releaseChannel: clean(input.releaseChannel || input.deviceContext?.releaseChannel || 'UNKNOWN', 30) || 'UNKNOWN',
    networkState: clean(input.networkState || input.deviceContext?.networkType || 'UNKNOWN', 30) || 'UNKNOWN',
    playbackSource: clean(input.playbackSource || 'UNKNOWN', 40) || 'UNKNOWN',
    playbackState: clean(input.playbackState || 'UNKNOWN', 40) || 'UNKNOWN',
    plexConnectionState: clean(input.plexConnectionState || 'UNKNOWN', 40) || 'UNKNOWN',
    diagnosticsReference: null,
    deviceContext: normalizeDeviceContext(input.deviceContext),
    usageSummary: normalizeUsageSummary(input.usageSummary),
    diagnosticsIncluded: Boolean(input.diagnosticsIncluded),
    diagnosticWindowHours: clampInteger(input.diagnosticWindowHours, 1, 10, 10),
    diagnosticEvents: input.diagnosticsIncluded ? normalizeDiagnostics(input.diagnosticEvents) : [],
    attachments: normalizedAttachments.map(({ error, ...attachment }) => attachment),
    consentGiven: true,
  };

  if (normalized.diagnosticEvents.length > MAX_DIAGNOSTIC_EVENTS) return failure('too_many_diagnostic_events');
  return { ok: true, report: normalized };
}

export function fingerprintReport(report, attachments = []) {
  const hash = crypto.createHash('sha256');
  hash.update(JSON.stringify(report));
  for (const attachment of attachments) hash.update(attachment.sha256 ?? '');
  return hash.digest('hex');
}

export function sanitizeText(value, maxLength = MAX_TEXT_LENGTH) {
  return String(value ?? '')
    .replace(URL, '[redacted-url]')
    .replace(PATH, '[redacted-path]')
    .replace(SENSITIVE, '[redacted-secret]')
    .replace(/[\u0000-\u0008\u000B\u000C\u000E-\u001F\u007F]/g, ' ')
    .replace(/\s+/g, ' ')
    .trim()
    .slice(0, maxLength);
}

export function safeSheetCell(value) {
  const text = sanitizeText(value, 1_000);
  return /^[=+\-@]/.test(text) ? `'${text}` : text;
}

function normalizeDeviceContext(value) {
  const source = isObject(value) ? value : {};
  return {
    appVersion: clean(source.appVersion, 40),
    buildCode: clampInteger(source.buildCode, 0, 2_147_483_647, 0),
    androidVersion: clean(source.androidVersion, 40),
    apiLevel: clampInteger(source.apiLevel, 0, 999, 0),
    manufacturer: clean(source.manufacturer, 80),
    model: clean(source.model, 120),
    architecture: clean(source.architecture, 40),
    screenConfiguration: clean(source.screenConfiguration, 80),
    windowLayout: clean(source.windowLayout, 40),
    selectedTheme: clean(source.selectedTheme, 40),
    networkType: clean(source.networkType, 30),
    availableStorageCategory: clean(source.availableStorageCategory, 30),
    memoryPressure: clean(source.memoryPressure, 30),
  };
}

function normalizeUsageSummary(value) {
  const source = isObject(value) ? value : {};
  return {
    windowHours: clampInteger(source.windowHours, 1, 10, 10),
    approximate: true,
    activeListeningMinutes: clampInteger(source.activeListeningMinutes, 0, 2_147_483_647, 0),
    listeningSessions: clampInteger(source.listeningSessions, 0, 2_147_483_647, 0),
    pauseResumeActions: clampInteger(source.pauseResumeActions, 0, 2_147_483_647, 0),
    seekOperations: clampInteger(source.seekOperations, 0, 2_147_483_647, 0),
    downloadedPlaybackEvents: clampInteger(source.downloadedPlaybackEvents, 0, 2_147_483_647, 0),
    streamedPlaybackEvents: clampInteger(source.streamedPlaybackEvents, 0, 2_147_483_647, 0),
    offlineEvents: clampInteger(source.offlineEvents, 0, 2_147_483_647, 0),
    backgroundPlaybackEvents: clampInteger(source.backgroundPlaybackEvents, 0, 2_147_483_647, 0),
    featureUse: normalizeCounterMap(source.featureUse),
    errorsByCategory: normalizeCounterMap(source.errorsByCategory),
  };
}

function normalizeDiagnostics(value) {
  if (!Array.isArray(value)) return [];
  return value.slice(0, MAX_DIAGNOSTIC_EVENTS).map((event) => ({
    timestampMs: Number.isSafeInteger(event?.timestampMs) ? event.timestampMs : 0,
    category: clean(event?.category, 40),
    action: clean(event?.action, 80),
    detail: normalizeStringMap(event?.detail, 12, 160),
    correlationRef: optionalText(event?.correlationRef, 80),
  }));
}

function normalizeAttachment(value) {
  const source = isObject(value) ? value : {};
  const sizeBytes = Number.isSafeInteger(source.sizeBytes) ? source.sizeBytes : -1;
  return {
    displayName: clean(source.displayName, 120),
    mimeType: clean(source.mimeType, 100),
    sizeBytes,
    error: !/^image\/[a-z0-9.+-]+$/i.test(String(source.mimeType ?? '')) || sizeBytes < 0 || sizeBytes > MAX_ATTACHMENT_BYTES,
  };
}

function normalizeCounterMap(value) {
  if (!isObject(value)) return {};
  return Object.fromEntries(Object.entries(value).slice(0, 40).map(([key, count]) => [clean(key, 80), clampInteger(count, 0, 2_147_483_647, 0)]));
}

function normalizeStringMap(value, maxEntries, maxLength) {
  if (!isObject(value)) return {};
  return Object.fromEntries(Object.entries(value).slice(0, maxEntries).map(([key, item]) => [clean(key, 40), clean(item, maxLength)]));
}

function optionalText(value, maxLength = MAX_TEXT_LENGTH) {
  return value == null || String(value).trim() === '' ? null : clean(value, maxLength);
}

function nonEmptyText(value, maxLength) {
  return typeof value === 'string' && value.trim().length > 0 && value.length <= maxLength;
}

function clean(value, maxLength) {
  return sanitizeText(value, maxLength);
}

function clampInteger(value, min, max, fallback) {
  const number = Number(value);
  return Number.isSafeInteger(number) ? Math.min(max, Math.max(min, number)) : fallback;
}

function isObject(value) {
  return value != null && typeof value === 'object' && !Array.isArray(value);
}

function failure(error) {
  return { ok: false, error };
}
