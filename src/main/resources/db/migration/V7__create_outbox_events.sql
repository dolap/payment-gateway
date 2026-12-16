-- Transactional outbox: a payment event is inserted in the SAME transaction as the state change it
-- describes, so the two commit or roll back together (no dual write). A relay publishes the rows
-- afterwards, at least once, and marks them published.
CREATE TABLE outbox_events (
    id           UUID         PRIMARY KEY,   -- the event id consumers deduplicate on
    -- Publication order. Events of ONE payment are written under that payment's row lock, so for a
    -- payment seq order is commit order. Across payments there is no ordering promise.
    seq          BIGSERIAL    NOT NULL UNIQUE,
    aggregate_id UUID         NOT NULL,
    event_type   VARCHAR(64)  NOT NULL,
    payload      TEXT         NOT NULL,
    created_at   TIMESTAMPTZ  NOT NULL,
    published_at TIMESTAMPTZ,
    attempts     INTEGER      NOT NULL DEFAULT 0,
    last_error   VARCHAR(500)
);

-- The relay only ever reads the unpublished tail, so index just that.
CREATE INDEX outbox_events_unpublished_idx ON outbox_events (seq) WHERE published_at IS NULL;
CREATE INDEX outbox_events_aggregate_idx ON outbox_events (aggregate_id, seq);
