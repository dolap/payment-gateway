package com.paymentgateway.testsupport;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * Base class for integration tests that need a real PostgreSQL (never H2). One container is
 * started per test JVM and shared by every subclass; Testcontainers' Ryuk sidecar removes it
 * when the JVM exits.
 */
public abstract class PostgresContainerSupport {

    /** HMAC secret FakeBank "signs" its test webhooks with. */
    public static final String WEBHOOK_SECRET = "whsec_test_0123456789abcdef0123456789abcdef";

    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    static {
        POSTGRES.start();
    }

    // Overrides the env-driven datasource settings from application.yml with the container's.
    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        // Required by the app config (it never has a default); a dummy is fine, no test calls Stripe.
        registry.add("gateway.providers.stripe.api-key", () -> "sk_test_mock");
        registry.add("gateway.webhooks.fake-bank.secret", () -> WEBHOOK_SECRET);
    }
}
