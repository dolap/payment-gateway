-- Idempotency keys become a committed, three-phase record instead of a row that only exists inside
-- one long transaction:
--
--   1. claim      short tx: insert the key as IN_PROGRESS with a lease (locked_until)
--   2. work       no tx:    call the external provider
--   3. complete   short tx: store the response, mark COMPLETED
--
-- A request that finds the key IN_PROGRESS with an unexpired lease gets 409. If the lease has expired
-- the previous attempt is presumed dead and the key is taken over (attempt + 1), reusing resource_id.
ALTER TABLE idempotency_keys
    ADD COLUMN status       VARCHAR(16) NOT NULL DEFAULT 'COMPLETED', -- rows written before this migration are complete
    ADD COLUMN locked_until TIMESTAMPTZ,
    -- Fencing token: incremented on every takeover. Completion only succeeds for the attempt that
    -- still owns the key, so a stalled old attempt can never overwrite a newer one.
    ADD COLUMN attempt      INTEGER     NOT NULL DEFAULT 1,
    -- The durable thing the first attempt created (the payment id), so a takeover resumes it instead
    -- of creating a second one.
    ADD COLUMN resource_id  UUID;

ALTER TABLE idempotency_keys ALTER COLUMN status DROP DEFAULT;

ALTER TABLE idempotency_keys DROP CONSTRAINT idempotency_response_complete;

ALTER TABLE idempotency_keys
    ADD CONSTRAINT idempotency_state_consistent CHECK (
        (status = 'IN_PROGRESS'
            AND response_status IS NULL AND response_body IS NULL AND completed_at IS NULL
            AND locked_until IS NOT NULL)
        OR
        (status = 'COMPLETED'
            AND response_status IS NOT NULL AND response_body IS NOT NULL AND completed_at IS NOT NULL
            AND locked_until IS NULL));
