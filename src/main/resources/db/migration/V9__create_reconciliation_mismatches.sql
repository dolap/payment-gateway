-- Differences between our payments and a provider's report, found by the reconciliation job.
-- Flag-only: nothing here changes a payment. A human (or a later, deliberate automation) decides.
CREATE TABLE reconciliation_mismatches (
    id                 UUID         PRIMARY KEY,
    provider           VARCHAR(32)  NOT NULL,
    provider_reference VARCHAR(255) NOT NULL,
    payment_id         UUID,                      -- null when we have no such payment
    mismatch_type      VARCHAR(32)  NOT NULL,
    detail             VARCHAR(500) NOT NULL,
    detected_at        TIMESTAMPTZ  NOT NULL,
    resolved_at        TIMESTAMPTZ                -- set when a later run no longer sees it
);

-- One OPEN row per problem: re-running the job over the same mismatch does not pile up duplicates.
CREATE UNIQUE INDEX reconciliation_open_mismatch_uq
    ON reconciliation_mismatches (provider, provider_reference, mismatch_type)
    WHERE resolved_at IS NULL;
