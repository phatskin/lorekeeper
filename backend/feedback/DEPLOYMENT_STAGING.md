# Lorekeeper feedback staging procedure

This document is preparation only. It does not connect to a host, create a
credential, change DNS, or deploy a service.

## Required host shape

Use an Ubuntu VPS with a dedicated `lorekeeper-feedback` Unix account, local
PostgreSQL, and an HTTPS reverse proxy. Choose and verify a stable public name
before configuring Android; `feedback.example.invalid` in the examples is only
a placeholder. The Node service must remain bound to `127.0.0.1`.

Create `/var/lib/lorekeeper-feedback/attachments` owned by the service user and
mode `0700`. Keep it outside the web root. The service creates report files at
`0600`; proxy and application logs must not contain report bodies, capabilities,
email addresses, IP addresses, or attachment paths.

## Environment and secrets

Install the environment file at `/etc/lorekeeper-feedback/backend.env`, owned by
root and readable only by the service account (`0640`, root group or a dedicated
secret-reader group). Use the names in `.env.example`:

`FEEDBACK_HMAC_SECRET`, `FEEDBACK_HMAC_SECRET_PREVIOUS`, `FEEDBACK_STORAGE_DIR`,
`DATABASE_URL`, `ADMIN_METRICS_TOKEN`, `FEEDBACK_RATE_LIMIT`,
`FEEDBACK_RATE_WINDOW_MS`, `FEEDBACK_MAX_BODY_BYTES`, `FEEDBACK_RETENTION_DAYS`,
`FEEDBACK_DELETION_TOMBSTONE_DAYS`, `FEEDBACK_TRUSTED_PROXY_IPS`,
`GOOGLE_SHEETS_SPREADSHEET_ID`, `GOOGLE_SERVICE_ACCOUNT_JSON_FILE`,
`GOOGLE_SHEETS_EXPORT_INTERVAL_MS`, and `GOOGLE_SHEETS_EXPORT_BATCH_SIZE`.

The Google service-account JSON is installed separately at a root-owned path,
mode `0640`, readable by the service account only. Never place it in the APK,
repository, environment output, logs, or support bundles. Configure both Google
variables or neither; a partial configuration is reported as unavailable and
must block staging sign-off.

## Database and migrations

1. Create a dedicated database and restricted runtime role using the reviewed
   `deploy/postgresql-setup.sql.example` procedure.
2. From the release directory, run `npm ci --omit=dev`.
3. Run `sql/001_feedback.sql`, `sql/002_feedback_hardening.sql`, and
   `sql/003_feedback_canonical.sql` with a migration role in that order.
4. Grant the runtime role only schema usage and the required table/sequence
   `SELECT`, `INSERT`, `UPDATE`, and `DELETE` privileges. Do not grant role
   creation, database creation, superuser, or schema ownership.
5. Verify that PostgreSQL is reachable only locally or through the approved
   private network, and that backups are encrypted and access-controlled.

## Service and proxy

Install the example systemd service and daily retention timer as root, replacing
only the reviewed release path and environment path. Run `systemctl daemon-reload`
and enable/start only during an approved staging window. The reverse proxy must
enforce HTTPS, redirect HTTP, set a 16 MiB request limit, preserve the client
address only from the proxy, and keep `/metrics` and `/exporterz` off the public
Internet. Set `FEEDBACK_TRUSTED_PROXY_IPS` to the exact proxy address(es), never
to an unrestricted range.

## Google Sheets staging

Use a dedicated staging spreadsheet and service account. Grant the service
account access only to that spreadsheet. Run the exporter against the staging
ID after validating the schema with a fake client and reviewing the planned
initialization. Initialization adds missing tabs and headers, freezes the first
row, applies the approved formatting, and refuses incompatible headers without
clearing existing content. All Reports is authoritative; type tabs and
dashboards are derived. Do not use the production spreadsheet for a smoke test.

## Acceptance and rollback

Exercise `/healthz`, `/readyz`, authenticated exporter health, valid and invalid
submissions, duplicate and conflicting report IDs, image signature validation,
rate limiting through the configured proxy, offline Android retry, authenticated
remote deletion, retention, attachment orphan cleanup, Google 429/5xx retry,
concurrent exporters, sorting, and manual operator-column edits. Confirm no
diagnostic JSON, screenshot bytes, or personal deletion data reaches Sheets.

Rollback is: stop the new service, restore the previous application release,
leave additive migrations in place, and keep PostgreSQL/attachment backups
untouched. Reconcile pending queue and deletion records before removing any
new code. Deletion from live storage cannot remove content already present in
expired backups; enforce backup expiration and document restore access.
