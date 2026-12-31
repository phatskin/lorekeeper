# Private feedback API contract

The base URL is the private HTTPS origin configured at Android build time.
The Android transport refuses cleartext URLs.

## `POST /api/v1/reports`

Send `multipart/form-data` with one `report` JSON part and zero to three
`attachment_N` image parts. `reportId` is the idempotency key;
`Idempotency-Key`, when present, must equal it. The server accepts canonical
`schemaVersion: 2` reports and remains compatible with queued `schemaVersion: 1`
reports, explicit consent, bounded diagnostics/text, a 16 MiB total
body, a 512 KiB report part, and 5 MiB per image attachment.

Schema v2 requires the approved category ID, summary, description, and for bug
reports severity plus frequency. The server generates receipt timestamps and
diagnostic references; client-supplied receipt values are ignored. `201 Created` is the first acceptance. `200 OK` means an identical retry was
already accepted. `409` means the report ID was reused with different content.
`429` is retryable and may include `Retry-After`. Other validation `4xx`
responses are permanent client failures; `5xx` and transport interruptions are
retryable.

```json
{"reportId":"uuid","status":"ACCEPTED","capability":"opaque-capability"}
```

## `GET /api/v1/reports/{id}/status`

Requires `Authorization: Bearer <capability>`. Unauthorized and unknown IDs
both return `404`.

## `DELETE /api/v1/reports/{id}`

Requires the same per-report capability. The service records a durable
deletion, removes the live PostgreSQL payload and private attachment directory,
and queues a Sheets deletion tombstone. It returns `204` when cleanup is
complete. A failed cleanup remains retryable. Unauthorized and unknown IDs
return `404`.

## Operational endpoints

- `GET /healthz` is liveness and returns no internal details.
- `GET /readyz` checks PostgreSQL readiness and returns generic `503` on
  database failure.
- `GET /exporterz` is a token-protected optional Sheets health check.
- `GET /metrics` requires the server-only `ADMIN_METRICS_TOKEN`.
