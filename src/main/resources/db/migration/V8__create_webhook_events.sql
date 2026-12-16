-- Every webhook delivery that passed signature verification, keyed by (provider, event id). The primary
-- key is the deduplication: the INSERT of a redelivered event conflicts, atomically, even when two
-- deliveries race.
CREATE TABLE webhook_events (
    provider          VARCHAR(32)  NOT NULL,
    event_id          VARCHAR(255) NOT NULL,
    event_type        VARCHAR(64)  NOT NULL,
    payment_reference VARCHAR(255) NOT NULL,
    failure_code      VARCHAR(100),
    occurred_at       TIMESTAMPTZ  NOT NULL,   -- the provider's clock; orders parked events
    payload           TEXT         NOT NULL,   -- as received, for audit
    -- PARKED: cannot be applied yet (payment unknown); retried by the replayer.
    -- APPLIED / IGNORED: final. EXPIRED: parked for longer than the TTL, needs a human.
    status            VARCHAR(16)  NOT NULL,
    detail            VARCHAR(255),
    received_at       TIMESTAMPTZ  NOT NULL,
    processed_at      TIMESTAMPTZ,

    PRIMARY KEY (provider, event_id),
    CONSTRAINT webhook_events_status_valid CHECK (status IN ('PARKED', 'APPLIED', 'IGNORED', 'EXPIRED'))
);

CREATE INDEX webhook_events_parked_idx ON webhook_events (occurred_at) WHERE status = 'PARKED';

-- Webhooks identify the payment by the provider's reference.
CREATE INDEX payments_provider_reference_idx ON payments (provider, provider_reference);
