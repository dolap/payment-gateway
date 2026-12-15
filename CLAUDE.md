# payment-gateway

Portfolio project: a small but production-minded payment gateway service.
The goal is to demonstrate senior-level backend skills for a "Payment Integrations" role
(Java / Spring Boot, external system integrations).

## Tech stack
- Java 21, Spring Boot 3.x, Gradle (Kotlin DSL) or Maven
- PostgreSQL + Flyway migrations
- Spring Data JPA
- Resilience4j (retry, circuit breaker, timeout)
- Testcontainers (Postgres), WireMock (external providers), JUnit 5, AssertJ
- Docker + docker-compose (app, postgres, stripe-mock)
- OpenAPI docs via springdoc
- GitHub Actions CI

## Domain
- Payment lifecycle state machine:
  CREATED -> AUTHORIZED -> CAPTURED -> (PARTIALLY_)REFUNDED
  any state -> FAILED / CANCELED where valid
- Invalid transitions must throw a domain exception, never silently pass.
- Money is stored as minor units (long) + ISO currency code. Never use double for money.

## Providers
- `PaymentProvider` interface (adapter pattern). Implementations:
  - `StripeProvider` - talks to stripe-mock locally (official Stripe mock server),
    configurable base URL so it can also hit real Stripe test mode.
  - `FakeBankProvider` - our own simulated provider with configurable latency,
    random failures and async webhooks. Used to demonstrate resilience.
- Provider selection by routing rules (e.g. by currency), not hardcoded.

## Non-negotiable engineering rules
- Idempotency: every mutating endpoint requires an `Idempotency-Key` header.
  Same key + same body -> same response. Same key + different body -> 409.
- Webhooks: verify HMAC signature, deduplicate by event id, tolerate out-of-order delivery.
- Transactional outbox for publishing payment events (no dual writes).
- Never log full card numbers, secrets or tokens. Mask sensitive data.
- All config via environment variables / application.yml profiles, no secrets in git.

## Working style
- Work in small, reviewable steps. After each step: run the tests, then stop and summarize
  what was done and WHY (design decisions + alternatives considered).
- Do not implement future phases unless asked.
- Every feature comes with tests. Integration tests use Testcontainers, not H2.
- Keep code simple and readable over clever. Package by feature, not by layer.
- Commit messages: conventional commits (feat:, fix:, test:, refactor:, docs:, chore:).
