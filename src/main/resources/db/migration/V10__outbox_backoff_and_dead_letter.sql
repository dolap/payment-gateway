-- A failing event no longer blocks the queue forever:
--   * every failure schedules the next attempt later (exponential backoff): next_attempt_at
--   * after the configured maximum number of attempts the event is DEAD (dead_at): the relay skips it
--     and carries on, and it stays in the table for a human to inspect and re-drive.
-- An event is therefore pending (published_at and dead_at NULL), published, or dead.
ALTER TABLE outbox_events
    ADD COLUMN next_attempt_at TIMESTAMPTZ,
    ADD COLUMN dead_at         TIMESTAMPTZ;

ALTER TABLE outbox_events
    ADD CONSTRAINT outbox_not_published_and_dead CHECK (published_at IS NULL OR dead_at IS NULL);

DROP INDEX outbox_events_unpublished_idx;
CREATE INDEX outbox_events_pending_idx ON outbox_events (seq) WHERE published_at IS NULL AND dead_at IS NULL;
-- Retention cleanup deletes published rows by age.
CREATE INDEX outbox_events_published_at_idx ON outbox_events (published_at) WHERE published_at IS NOT NULL;
