-- Baseline migration: establishes the Flyway history table.
-- Domain tables (payments, idempotency keys, outbox, ...) arrive with their features.
SELECT 1;
