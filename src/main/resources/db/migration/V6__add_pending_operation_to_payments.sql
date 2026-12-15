-- A capture or refund that has been reserved but not yet confirmed by the provider.
--
-- The gateway calls the provider with no database transaction open, so two requests with different
-- idempotency keys could otherwise both pass the local checks and both reach the provider (two refunds
-- of 600 on a 1000 payment, say). Reserving the operation in the short claim transaction lets exactly
-- one provider-affecting operation be outstanding per payment; the others are told to retry.
-- Cleared when the provider's answer is applied.
ALTER TABLE payments ADD COLUMN pending_operation VARCHAR(16);

ALTER TABLE payments
    ADD CONSTRAINT payments_pending_operation_valid
        CHECK (pending_operation IS NULL OR pending_operation IN ('CAPTURE', 'REFUND'));
