-- Which provider handles the payment, and that provider's id for it (e.g. Stripe's pi_...).
-- Both nullable: payments created before provider integration have neither.
-- provider is set when the payment is created (routing decision, then fixed for its lifetime);
-- provider_reference is set once the provider has authorized it.
ALTER TABLE payments
    ADD COLUMN provider           VARCHAR(32),
    ADD COLUMN provider_reference VARCHAR(255);

ALTER TABLE payments
    ADD CONSTRAINT payments_reference_requires_provider CHECK (provider_reference IS NULL OR provider IS NOT NULL);
