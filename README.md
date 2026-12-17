# payment-gateway

A small, production-minded payment gateway in Java 21 / Spring Boot 3: idempotent payment API, pluggable providers
(Stripe via stripe-mock, plus a simulated bank), resilience around provider calls, signed webhooks, a transactional
outbox and a reconciliation job. Built as a portfolio piece for payment-integration work.

## Run it (one command)

Needs Docker.

```bash
cp .env.example .env && docker compose up --build
```

That starts PostgreSQL, stripe-mock and the gateway on <http://localhost:8080>. The first build downloads images and
compiles the app, and the gateway needs up to a minute to start: wait until `docker compose ps` shows it `healthy`
(or `/actuator/health` returns `UP`).

```bash
# EUR/GBP are routed to FakeBank (full lifecycle). USD goes to stripe-mock, see the note below.
curl -s -X POST localhost:8080/payments -H 'Content-Type: application/json' -H 'Idempotency-Key: demo-1' \
  -d '{"amountMinor":2000,"currency":"EUR","paymentMethodToken":"pm_card_visa"}'
curl -s -X POST localhost:8080/payments/<id>/capture -H 'Idempotency-Key: demo-2'
curl -s -X POST localhost:8080/payments/<id>/refund  -H 'Content-Type: application/json' -H 'Idempotency-Key: demo-3' \
  -d '{"amountMinor":500,"currency":"EUR"}'
```

Notes: FakeBank fails 10% of calls on purpose (`FAKE_BANK_FAILURE_RATE`); a 503 is safe to retry with the **same**
key. stripe-mock returns fixed canned answers, so it can only check that our Stripe requests are well-formed: a USD
authorization comes back declined. Point `STRIPE_BASE_URL`/`STRIPE_API_KEY` at Stripe test mode for the real thing.

Tests (need Docker for Testcontainers): `./gradlew test`

Releases: pushing a tag such as `v1.0.0` runs the tests and publishes the image to GHCR as `ghcr.io/dolap/payment-gateway:1.0.0`
(also `1.0` and `latest`).

## Architecture

```mermaid
flowchart LR
    Client -->|"POST /payments, Idempotency-Key"| API[REST API]
    API --> Idem[Idempotency service]
    Idem --> Svc[Payment service<br/>state machine]
    Svc -->|route by currency| Router{Provider router}
    Router --> R1[Retry → Breaker → Timeout]
    R1 --> Stripe[StripeProvider] --> StripeMock[(stripe-mock)]
    Router --> R2[Breaker → Timeout]
    R2 --> Fake[FakeBankProvider]
    Svc --> DB[(PostgreSQL)]
    Idem --> DB
    Fake -. signed webhooks .-> Hook[Webhook endpoint<br/>HMAC · dedupe · out-of-order]
    Hook --> DB
    DB --> Relay[Outbox relay] --> Pub[Event publisher]
    DB --> Rec[Reconciliation job]
    Rec -->|provider report| Fake
    Rec -->|flags| DB
```

Code is packaged by feature: `payment`, `idempotency`, `provider` (+ `stripe`, `fakebank`, `resilience`),
`webhook`, `outbox`, `reconciliation`. Schema is owned by Flyway (`src/main/resources/db/migration`).

## Design decisions

- **Idempotency in three phases.** *Claim* (short transaction: store the key as `IN_PROGRESS` with a lease), *call the
  provider with no transaction open*, *complete* (short transaction: apply the result and store the response). The
  key is the primary key, so concurrent duplicates race on one insert. Same key and body replays the stored response;
  a different body is 409. Rejected: holding one transaction (and a DB connection) across a slow network call.
- **Crash recovery uses a lease and a fencing token.** If a request dies mid-flight its lease expires and a retry takes
  over atomically, bumping `attempt`. Completion only succeeds for the attempt that still owns the key, so a stalled old
  attempt cannot overwrite a newer one. The startup check refuses a lease shorter than the worst-case provider time.
- **The provider gets an idempotency key too**, derived per operation (`capture:<key>`, `refund:<key>`), so a retried
  request never charges, captures or refunds twice, and a capture and a refund can never collide.
- **No over-refunding under concurrency.** A capture or refund is *reserved* on the payment row in the claim
  transaction; a second one gets 409 until the first resolves. Rejected: checking the total only at completion, which
  two parallel refunds would both pass.
- **State machine in the domain.** Every change goes through one transition table; illegal ones throw. Money is
  `long` minor units plus an ISO currency, never floating point.
- **Resilience is selective.** Retry → circuit breaker → time limit per provider. Only providers that deduplicate by
  idempotency key (Stripe) are retried, and only for transient errors (timeouts, 5xx, 429). Declines, 4xx
  rejections and an open circuit are never retried; FakeBank is stateless and would double-authorize, so it gets the
  breaker and timeout but no retry.
- **Webhooks are verified before they are trusted.** HMAC-SHA256 over the raw bytes plus a signed timestamp,
  constant-time compare. Deduplication by event id commits in the same transaction as the state change. Out-of-order
  events are handled by state, not sequence numbers: unknown payment → parked and replayed in provider-time order;
  stale or contradictory → ignored and logged. A webhook never un-captures money.
- **Transactional outbox, no dual write.** The aggregate records an event on every transition and the outbox row
  commits with it. A relay publishes at least once, one relay at a time (advisory lock); consumers dedupe on the event
  id. A failing event backs off exponentially and, after `max-attempts`, is marked `DEAD`, logged at ERROR and skipped,
  so one poison event never blocks the rest. Order is kept per payment while it retries; if it goes `DEAD`, later events
  of that payment still go out, so consumers must not assume a gap-free stream. Dead events stay in the table to be
  re-driven by hand (clear `dead_at`).
- **Reconciliation only flags.** It compares our payments with a provider report (missing on either side, status,
  amount, refund total), skips anything still in flight, stores each open mismatch once, and resolves it when it
  clears. It never "fixes" money state on a guess.
- **Old rows are cleaned up.** A scheduled job deletes completed idempotency keys after 24h, and applied/ignored
  webhooks and published outbox events after 30 days (all configurable). It never touches in-flight keys, parked or
  expired webhooks, or pending/dead events. Deletes run in small batches so a backlog never holds a long lock.
- **Security hygiene.** Secrets only from the environment (no defaults in `application.yml`); card data and tokens
  are never persisted or logged; the webhook secret is masked in `toString()`.
- **Tests use real infrastructure.** Integration tests run against PostgreSQL via Testcontainers (never H2), with
  WireMock and a stateful fake Stripe for provider failures. Key invariants were checked by mutation: break the code,
  confirm a test fails.

## Known limits

Breaker state and the FakeBank ledger are per-instance and in memory; only `payment.captured` / `payment.failed`
webhooks are handled; the default publisher only logs (no broker); Stripe has no reconciliation report source yet; and
reconciliation mismatches are only in the `reconciliation_mismatches` table and the ERROR log, with no API to list or
acknowledge them.

## Configuration

All settings are environment variables with defaults in `application.yml`; see `.env.example`. Required: `DB_USER`,
`DB_PASSWORD`, `STRIPE_API_KEY`, `FAKE_BANK_WEBHOOK_SECRET`.
