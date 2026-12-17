-- The retention job deletes old final webhook rows by age.
CREATE INDEX webhook_events_final_processed_idx ON webhook_events (processed_at) WHERE status IN ('APPLIED', 'IGNORED');
