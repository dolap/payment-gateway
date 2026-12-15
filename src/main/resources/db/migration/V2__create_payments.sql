CREATE TABLE payments (
    id             UUID         PRIMARY KEY,
    status         VARCHAR(32)  NOT NULL,
    amount_minor   BIGINT       NOT NULL,
    currency       VARCHAR(3)   NOT NULL,
    refunded_minor BIGINT       NOT NULL DEFAULT 0,
    failure_reason VARCHAR(255),
    version        BIGINT       NOT NULL,
    created_at     TIMESTAMPTZ  NOT NULL,
    updated_at     TIMESTAMPTZ  NOT NULL,

    -- The database is the last line of defence: it refuses states the domain model would never produce.
    CONSTRAINT payments_status_valid CHECK (status IN
        ('CREATED', 'AUTHORIZED', 'CAPTURED', 'PARTIALLY_REFUNDED', 'REFUNDED', 'FAILED', 'CANCELED')),
    CONSTRAINT payments_amount_positive CHECK (amount_minor > 0),
    CONSTRAINT payments_currency_iso_format CHECK (currency ~ '^[A-Z]{3}$'),
    -- Refund totals must agree with the status.
    CONSTRAINT payments_refund_consistent_with_status CHECK (
        (status = 'PARTIALLY_REFUNDED' AND refunded_minor > 0 AND refunded_minor < amount_minor)
        OR (status = 'REFUNDED' AND refunded_minor = amount_minor)
        OR (status NOT IN ('PARTIALLY_REFUNDED', 'REFUNDED') AND refunded_minor = 0)),
    CONSTRAINT payments_failure_reason_only_when_failed CHECK (failure_reason IS NULL OR status = 'FAILED')
);
