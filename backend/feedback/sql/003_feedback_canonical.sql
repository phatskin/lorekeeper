-- B3.36D.2 canonical report fields. Existing payloads remain intact for auditability.
ALTER TABLE feedback_reports ADD COLUMN IF NOT EXISTS canonical_schema_version SMALLINT;
ALTER TABLE feedback_reports ADD COLUMN IF NOT EXISTS canonical_category_id TEXT;
ALTER TABLE feedback_reports ADD COLUMN IF NOT EXISTS canonical_summary TEXT;
ALTER TABLE feedback_reports ADD COLUMN IF NOT EXISTS canonical_frequency TEXT;
ALTER TABLE feedback_reports ADD COLUMN IF NOT EXISTS release_channel TEXT;
ALTER TABLE feedback_reports ALTER COLUMN subcategory DROP NOT NULL;

UPDATE feedback_reports
SET canonical_schema_version = schema_version
WHERE canonical_schema_version IS NULL;

CREATE INDEX IF NOT EXISTS feedback_reports_canonical_category_idx
  ON feedback_reports(canonical_category_id);
