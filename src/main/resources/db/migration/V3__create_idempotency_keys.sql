-- One row per Idempotency-Key. The key is the primary key: that unique index is what makes the
-- "claim" in IdempotencyService atomic across concurrent requests.
--
-- A row is claimed and completed inside the SAME transaction as the business operation, so any
-- row visible to other transactions always has its response filled in. The response columns are
-- nullable only because the claim INSERT happens before the response exists.
CREATE TABLE idempotency_keys (
    idempotency_key VARCHAR(255) PRIMARY KEY,
    -- SHA-256 of method + path + canonical body: detects the same key reused for a different request.
    request_hash    VARCHAR(64)  NOT NULL,
    response_status INTEGER,
    response_body   TEXT,
    created_at      TIMESTAMPTZ  NOT NULL,
    completed_at    TIMESTAMPTZ,

    CONSTRAINT idempotency_response_complete CHECK (
        (response_status IS NULL AND response_body IS NULL AND completed_at IS NULL)
        OR (response_status IS NOT NULL AND response_body IS NOT NULL AND completed_at IS NOT NULL))
);

-- Lets a future cleanup job expire old keys cheaply.
CREATE INDEX idempotency_keys_created_at_idx ON idempotency_keys (created_at);
