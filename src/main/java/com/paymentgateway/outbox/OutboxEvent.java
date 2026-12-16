package com.paymentgateway.outbox;

import java.time.Instant;
import java.util.UUID;

/**
 * One row of the outbox, as handed to the publisher.
 *
 * @param id unique and stable across redeliveries: consumers deduplicate on it
 * @param payload JSON, free of card data and tokens
 */
public record OutboxEvent(UUID id, UUID aggregateId, String type, String payload, Instant createdAt) {}
