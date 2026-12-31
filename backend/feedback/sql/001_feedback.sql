CREATE TABLE IF NOT EXISTS feedback_reports (
    report_id UUID PRIMARY KEY,
    schema_version SMALLINT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    received_at TIMESTAMPTZ NOT NULL,
    report_type TEXT NOT NULL,
    category TEXT NOT NULL,
    subcategory TEXT NOT NULL,
    severity TEXT,
    app_version TEXT NOT NULL,
    payload JSONB NOT NULL,
    payload_fingerprint TEXT NOT NULL,
    status TEXT NOT NULL CHECK (status IN ('ACCEPTED', 'DELETED')),
    attachment_refs JSONB NOT NULL DEFAULT '[]'::jsonb,
    deleted_at TIMESTAMPTZ
);

CREATE INDEX IF NOT EXISTS feedback_reports_created_at_idx
    ON feedback_reports (created_at DESC);

CREATE INDEX IF NOT EXISTS feedback_reports_type_idx
    ON feedback_reports (report_type, created_at DESC);
