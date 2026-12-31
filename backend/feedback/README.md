# Lorekeeper feedback backend

This is the retained Node.js/PostgreSQL scaling alternative for the Lorekeeper
feedback queue. It is inactive for the current small beta; the active
integration is the self-contained Apps Script under
`backend/google-apps-script/`. It is not deployed by the repository build.
Reports require explicit consent,
are validated and sanitized, and are stored in PostgreSQL with attachments in
a private filesystem directory. No client credential or HMAC secret belongs in
the APK.

## Local checks

```sh
npm ci
npm test
npm run check
```

The test suite uses an in-memory store and fake Sheets client; no credentials
are needed.

## Controlled staging preparation

1. Create a private PostgreSQL database and run `sql/001_feedback.sql`, then
   `sql/002_feedback_hardening.sql`, then `sql/003_feedback_canonical.sql` as a
   migration role.
2. Give the runtime role table-level `SELECT`, `INSERT`, `UPDATE`, and `DELETE`
   access only. It must not be a superuser, own the database, or create roles.
3. Create a non-web-served storage directory owned by the service account.
   Startup enforces directory mode `0700`; attachment files are `0600`.
4. Generate a long random `FEEDBACK_HMAC_SECRET` and keep it in the host
   secret store. `FEEDBACK_HMAC_SECRET_PREVIOUS` is only for rotation.
5. Put the listener on `127.0.0.1` behind an HTTPS reverse proxy. Configure
   `FEEDBACK_TRUSTED_PROXY_IPS` with only the proxy source IPs. Set the proxy
   body limit to at least 16 MiB and keep `/metrics` private.
6. Configure Android only with the public HTTPS base URL. No secret belongs in
   Gradle properties or the APK.
7. Use `DEPLOYMENT_STAGING.md` and the files under `deploy/` as reviewed
   templates. They contain placeholders and do not perform host, DNS,
   certificate, database, or spreadsheet operations.

The example environment file documents every setting. Required values are
`FEEDBACK_HMAC_SECRET`, `FEEDBACK_STORAGE_DIR`, and `DATABASE_URL`.

## Limits and abuse controls

The limits are independent: 16 MiB total request body, 512 KiB JSON report
part, three attachments, 5 MiB per attachment, image MIME types only, and
bounded fields. Anonymous submission is intentional for the beta. PostgreSQL
stores a keyed hash of the client identity for durable rate limiting across
restarts and workers; it never stores the full IP in the rate-limit table.
Untrusted forwarded headers are ignored unless the connecting proxy is in the
explicit trusted list.

## Retention and deletion

The default retention policy is 180 days from report creation. `npm run
retention` is intended for a private scheduled job. Deletion first records a
durable tombstone, then removes the private attachment directory and the
PostgreSQL payload. A failed step remains retryable and is not silently marked
complete. Deleted rows produce a Sheets tombstone that scrubs old cell values.
Existing database/filesystem backups can still contain deleted payloads until
their normal expiration; live deletion does not retroactively rewrite backups.
Completed deletion journal records are retained for the bounded
`FEEDBACK_DELETION_TOMBSTONE_DAYS` window. Spreadsheet tombstones remain as
non-sensitive `DELETED` markers because rows cannot safely be removed by
position after sorting; apply any later spreadsheet retention policy through
an approved operator process.

## Sheets export

The PostgreSQL queue is authoritative. Export uses locked, checkpointed rows,
idempotent report IDs, transient retry with bounded backoff, and an in-process
scheduled loop when both Sheets settings are present. `All Reports`, `Bugs`,
`General Feedback`, and `Feature Requests` contain only safe summary columns. Diagnostic
JSON, screenshots, and attachment bytes are never written to cells. A failed
export is retried automatically; operators can run the one-shot command after
fixing credentials or Sheets permissions:

```sh
npm run export:sheets
```

The service account should have access only to the private spreadsheet. Google
API outages leave reports in PostgreSQL and the queue remains pending.
The first exporter run adds only missing tabs and headers, freezes header rows,
applies safe formatting, and refuses incompatible headers without clearing
existing data. `All Reports` is the authoritative management view; type tabs
and dashboards are derived views. Updates use stable Report IDs, preserve
operator columns across retries, and scrub them on deletion tombstones.

## Health, staging validation, and rollback

`/healthz` is liveness only. `/readyz` checks PostgreSQL and returns a generic
`503` when unavailable. `/metrics` requires `ADMIN_METRICS_TOKEN`.

Staging should verify liveness/readiness, valid acceptance, identical retry,
oversized JSON, oversized/non-image attachments, rate limiting and
`Retry-After`, HMAC rotation, authenticated deletion, forced Sheets 429 retry,
and the absence of diagnostics or attachment bytes in Sheets. Also verify
directory/file permissions and the 180-day retention job.

Deploy with `npm ci --omit=dev` under systemd and run retention from a separate
timer. Rollback means stop the service and restore the previous application
package; keep the additive hardening migration until queued exports and
deletions are reconciled. Restore backups only through the approved operator
recovery process.
