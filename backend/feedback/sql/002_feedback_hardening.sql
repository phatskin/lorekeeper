CREATE TABLE IF NOT EXISTS feedback_report_deletions (
    report_id UUID PRIMARY KEY,
    requested_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    completed_at TIMESTAMPTZ,
    attempts INTEGER NOT NULL DEFAULT 0,
    last_error TEXT
);

CREATE TABLE IF NOT EXISTS feedback_export_queue (
    report_id UUID PRIMARY KEY,
    desired_status TEXT NOT NULL CHECK (desired_status IN ('ACCEPTED', 'DELETED')),
    payload_fingerprint TEXT,
    attempt_count INTEGER NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    locked_by TEXT,
    locked_until TIMESTAMPTZ,
    exported_at TIMESTAMPTZ,
    last_error TEXT,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS feedback_export_queue_due_idx
    ON feedback_export_queue (next_attempt_at, updated_at)
    WHERE exported_at IS NULL;

CREATE TABLE IF NOT EXISTS feedback_export_control (
    singleton_id SMALLINT PRIMARY KEY CHECK (singleton_id = 1),
    last_run_at TIMESTAMPTZ,
    last_success_at TIMESTAMPTZ,
    last_error TEXT,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

INSERT INTO feedback_export_control (singleton_id)
VALUES (1)
ON CONFLICT (singleton_id) DO NOTHING;

CREATE TABLE IF NOT EXISTS feedback_rate_limits (
    key_hash TEXT PRIMARY KEY,
    window_started_at TIMESTAMPTZ NOT NULL,
    request_count INTEGER NOT NULL,
    last_seen_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX IF NOT EXISTS feedback_rate_limits_last_seen_idx
    ON feedback_rate_limits (last_seen_at);

INSERT INTO feedback_export_queue (report_id, desired_status, payload_fingerprint, updated_at)
SELECT report_id, status, payload_fingerprint, NOW()
FROM feedback_reports
ON CONFLICT (report_id) DO NOTHING;
