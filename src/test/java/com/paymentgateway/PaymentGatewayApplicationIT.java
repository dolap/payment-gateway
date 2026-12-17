package com.paymentgateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentgateway.testsupport.PostgresContainerSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Proves the application boots against a real PostgreSQL (not H2): Flyway migrates it,
 * Hibernate validates against it, and the health endpoint reports UP.
 */
// Background loops off: this context shares one database with the others in the JVM, and a live relay
// here would publish (and mark published) events that another test is asserting on.
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"gateway.outbox.relay.enabled=false", "gateway.webhooks.replay.enabled=false"})
class PaymentGatewayApplicationIT extends PostgresContainerSupport {

    @Autowired
    TestRestTemplate rest;

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void startsAgainstPostgres_appliesMigrations_andReportsHealthy() {
        Integer applied = jdbc.queryForObject(
                "SELECT count(*) FROM flyway_schema_history WHERE success", Integer.class);
        assertThat(applied).isGreaterThanOrEqualTo(1);

        var response = rest.getForEntity("/actuator/health", String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).contains("\"status\":\"UP\"");
    }

    /** The container healthcheck (Dockerfile) and docker compose rely on this endpoint. */
    @Test
    void readinessProbeIsUp() {
        var response = rest.getForEntity("/actuator/health/readiness", String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).contains("\"status\":\"UP\"");
    }
}
