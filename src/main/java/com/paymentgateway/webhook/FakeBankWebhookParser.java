package com.paymentgateway.webhook;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;

/**
 * <pre>
 * {"id":"evt_1","type":"payment.captured","created":"2026-12-16T10:00:00Z",
 *  "data":{"paymentReference":"fb_...","failureCode":"..."}}
 * </pre>
 *
 * Unknown fields are ignored, so the provider can add some without breaking us.
 */
final class FakeBankWebhookParser {

    private FakeBankWebhookParser() {}

    static WebhookEvent parse(ObjectMapper mapper, byte[] body) {
        JsonNode root;
        try {
            root = mapper.readTree(body);
        } catch (IOException e) {
            throw new InvalidWebhookPayloadException("Body is not valid JSON");
        }
        if (root == null || !root.isObject()) {
            throw new InvalidWebhookPayloadException("Body must be a JSON object");
        }
        String id = text(root, "id", 255);
        String type = text(root, "type", 64);
        String reference = text(root.path("data"), "paymentReference", 255);
        String failureCode = root.path("data").path("failureCode").asText(null);
        if (failureCode != null && failureCode.length() > 100) {
            failureCode = failureCode.substring(0, 100);
        }
        Instant created;
        try {
            created = Instant.parse(text(root, "created", 64));
        } catch (DateTimeParseException e) {
            throw new InvalidWebhookPayloadException("'created' must be an ISO-8601 instant");
        }
        return new WebhookEvent("fake-bank", id, type, reference, failureCode, created, new String(body, StandardCharsets.UTF_8));
    }

    private static String text(JsonNode node, String field, int maxLength) {
        JsonNode value = node.path(field);
        if (!value.isTextual() || value.asText().isBlank()) {
            throw new InvalidWebhookPayloadException("'" + field + "' is required");
        }
        if (value.asText().length() > maxLength) {
            throw new InvalidWebhookPayloadException("'" + field + "' is too long");
        }
        return value.asText();
    }
}
