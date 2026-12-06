# PulseGuard Backend — Work Progress

**Plan:** 6 weeks × 5 working days = 30 days (backend only; React dashboard is a separate track after).
**Why 6 and not the blueprint's 4:** the blueprint assumes you already know Kafka, Redis Lua, Virtual Threads. You are learning them by typing, so each day has slack. If a day finishes early, pull the next item forward.

## How to read this file

| Mark | Meaning |
|------|---------|
| `[ ]` | not done |
| ✅ | done (replace the `[ ]` with ✅, e.g. `- ✅ Write ...`) |
| *(no tag)* | **I type it myself.** Brain first. Look up docs, not AI. |
| **(AI)** | Use AI. Boilerplate, config, test data, review, or a stuck point. |

**Rules for myself**
1. Every *new concept* (first controller, first filter, first Kafka producer, first Lua script...) → type it myself first.
2. After it works, ask AI to **review** it (not rewrite it). Write what I learned in the Notes line.
3. Repeat work (2nd, 3rd controller of the same shape) → **(AI)** is fine.
4. End of day: mark finished items with ✅, fill the "Learned / Stuck" line, update the status table.

Learning notes: [Things to learn](things_to_learn.md)
Design docs: [Blueprint](PulseGuard_Project_Blueprint.md) · [HLD](HLD.md) · [LLD](LLD.md) · [APIs](APIs.md)

---

## Status board

| Week | Theme | Status |
|------|-------|--------|
| 1 | Foundation: infra, DB, tenants, endpoints, API keys | ✅ done (55 tests passing) |
| 2 | Ingestion: auth filter, Redis rate limit, idempotency, Kafka producer | ⬜ not started |
| 3 | Delivery worker: consumer, Virtual Threads, HMAC, attempts, offsets | ⬜ not started |
| 4 | Resilience: retry tiers, DLQ, circuit breaker, SSRF, replay | ⬜ not started |
| 5 | Control plane: JWT login, deliveries API, metrics, SSE, admin | ⬜ not started |
| 6 | Hardening: tests, chaos, k6 benchmarks, docs, polish | ⬜ not started |

Current state of repo (Day 0): bare Spring Initializr project. `pom.xml` has JPA, Kafka, WebMVC, Postgres, Lombok only. **Missing:** Redis, Security, Validation, Flyway, Actuator, Testcontainers, Caffeine.

---

## WEEK 1 — Foundation

Goal: app boots against Postgres, tables exist via Flyway, you can register tenants/endpoints/API keys through REST.

### Day 1 — Environment + skeleton
- ✅ Install/verify: JDK 21, Docker Desktop, Postgres client (DBeaver or psql)
- ✅ Write `docker-compose.yml` for Postgres only first (learn the compose syntax yourself)
- ✅ Connect app to Postgres via `application.properties`, boot it
- ✅ Create the package folders from `docs/APIs.md` (controller, service, repository, entity, dto, config, exception)
- ✅ **(AI)** Add missing dependencies to `pom.xml` (validation, actuator, flyway, redis, security, caffeine, testcontainers) — explain what each is for
- ✅ **(AI)** Add Redis + Kafka (KRaft) to docker-compose
- ✅ Hit `/actuator/health` → UP
- Learned / Stuck: 

### Day 2 — Database + Flyway
- ✅ Read LLD §9 (data model). Write `V1__create_tables.sql` for `tenant`, `api_key`, `endpoint` yourself
- ✅ Write entities `Tenant`, `ApiKey`, `Endpoint`, enum `EndpointState`
- ✅ Write the three JPA repositories
- ✅ Write one repository test (save + find) with Testcontainers or local DB
- ✅ **(AI)** Review the SQL: indexes, constraints, naming. Add the `delivery` / `delivery_attempt` migration `V2` (partitioned tables — new to me, let AI draft, then I read and understand it)
- Learned / Stuck: 

### Day 3 — First API: Tenant + Endpoint create
- ✅ Write `CreateEndpointRequest` / `EndpointResponse` DTOs (records, validation annotations)
- ✅ Write `EndpointService.create` + `EndpointController` `POST /api/v1/endpoints` **by hand**
- ✅ Write `GlobalExceptionHandler` (problem+json) by hand for validation errors
- ✅ Try bad input in Postman/curl, confirm clean 400
- ✅ **(AI)** Review the controller→service→repo flow, point out anything not idiomatic
- Learned / Stuck: 

### Day 4 — Endpoint CRUD + secrets
- ✅ `GET` list, `GET` by id, `PATCH`, `DELETE` for endpoints (same pattern as Day 3, type the first two yourself)
- ✅ **(AI)** Cursor pagination for the list API (new concept: explain it, then I read the code)
- ✅ Signing secret generation: `SecureRandom`, shown once in response. Write yourself
- ✅ **(AI)** Secret encryption at rest (AES-GCM `SecretCipher`) — draft + explanation + unit test
- Learned / Stuck: 

### Day 5 — API keys + week review
- ✅ `ApiKeyService`: generate key `pg_live_<prefix>_<secret>`, store **hash only** (SHA-256), show full key once. Write yourself
- ✅ `ApiKeyController`: create, list, revoke
- ✅ Unit test for key generate/verify (constant-time compare)
- ✅ **(AI)** Week 1 code review: security holes, tenant-scoping (IDOR), naming
- ✅ Fix review findings; update status board
- Learned / Stuck: 

---

## WEEK 2 — Ingestion pipeline

Goal: `POST /api/v1/events` authenticates, rate-limits, dedupes, publishes to Kafka, returns 202.

### Day 6 — API key auth filter
- [ ] Read how a Spring Security filter chain works (docs, 30 min)
- ✅ Write `ApiKeyAuthFilter` yourself: parse header → prefix lookup → hash compare → `AuthContext`
- ✅ Wire `SecurityConfig` (stateless, public `/actuator/health`)
- ✅ Return 401 problem+json for bad/missing key
- ✅ **(AI)** Add Caffeine cache (60 s) for key lookup; review the filter for timing leaks
- Learned / Stuck: 

### Day 7 — Event endpoint skeleton + Redis basics
- ✅ `EventRequest` / `EventAccepted` DTOs, `EventController` `POST /events` returning 202 (no logic yet)
- [ ] Learn Redis basics in `redis-cli`: `SET NX`, `EXPIRE`, `ZADD`, `ZREMRANGEBYSCORE`, `ZCARD`
- ✅ Configure Redis client (Lettuce via Spring Data Redis) — **(AI)** for the config class only
- ✅ Write `IdempotencyStore` interface + `RedisIdempotencyStore` (`begin` / `complete` / `abandon`) yourself
- ✅ Unit/integration test: same key twice → Duplicate; concurrent → InProgress
- Learned / Stuck: 

### Day 8 — Sliding-window rate limiter (Lua)
- ✅ Read LLD §6. Write the Lua script yourself in `scripts/rate_limit.lua`
- ✅ Write `RateLimiter` port + `RedisSlidingWindowLimiter` (`EVALSHA`) yourself
- ✅ Return 429 with `Retry-After` + `X-RateLimit-Remaining`
- ✅ **(AI)** Write the concurrency test: 1000 parallel calls, assert allowed ≤ limit
- Learned / Stuck: 

### Day 9 — Kafka producer
- [ ] Learn: topic, partition, key, offset, acks (read Kafka docs intro)
- ✅ Create `webhook-events` topic config, write `DeliveryMessage` record (LLD §4)
- ✅ Write `EventProducer` / `KafkaEventPublisher` yourself: key = `endpointId`, `acks=all`, wait for ack
- ✅ **(AI)** Producer config tuning (idempotent producer, retries, linger) with explanation
- [ ] Inspect messages with `kafka-console-consumer`
- Learned / Stuck: 

### Day 10 — Wire ingest + week review
- ✅ Write `IngestEventService.ingest` (LLD §5.2): rate limit → idempotency → fan-out publish → complete/abandon
- ✅ Endpoint matching by event type (+ **(AI)** Caffeine cache with invalidation on endpoint CRUD)
- [ ] End-to-end manual test with curl: 202, 200 duplicate, 429, 401
- [ ] **Before Week 3, check everything on the real stack** (`docker compose up -d`, Docker Desktop running):
  - [ ] `./mvnw test` is all green, including the Lua limiter test (1000 parallel calls), `KafkaEventPublisherTest` and `EventApiTest`
  - [ ] Send an event, then read it with `kafka-console-consumer`: key = endpoint id, same endpoint = same partition, `payloadJson` is a string
  - [ ] Same `Idempotency-Key` twice: 202, then 200 `duplicate:true`, and only **one** message in Kafka
  - [ ] Kafka down (`docker compose stop kafka`): event gets 503; after `start`, the same key gets 202
  - [ ] Redis down (`docker compose stop redis`): event without a key still gets 202 (rate limiter fails open, one warning in the log); with a key it gets 503; after `start` all is normal
  - [ ] Endpoint cache: create an endpoint → event publishes 1 message; PATCH its `eventTypes` → the next event publishes none (no 30 s wait)
  - [ ] Over the limit: 429 with `Retry-After` and `X-RateLimit-Remaining: 0`; `curl -i` shows both headers
- [ ] **(AI)** Week 2 review + write the `ResilientRateLimiter` decorator (Redis down → fail-open) after I understand why
- Learned / Stuck: 

---

## WEEK 3 — Delivery worker

Goal: messages are consumed, signed, POSTed to receivers on Virtual Threads, attempts saved, offsets committed correctly.

### Day 11 — Mock receiver + HTTP sender
- ✅ `MockReceiverController` (`ok`, `fail500`, `slow`, `flaky`) — dev profile only. Write yourself
- ✅ `WebhookSender` interface + `JdkWebhookSender` using `java.net.http.HttpClient` (timeouts, no redirects)
- ✅ `DeliveryOutcome` sealed interface + `ErrorClassifier` + table-driven unit test (LLD §7.4)
- Learned / Stuck: 

### Day 12 — HMAC signing
- [ ] Read how Stripe signs webhooks (header `t=…,v1=…`)
- ✅ Write `HmacSigner` yourself with `javax.crypto.Mac`; unit test with fixed vectors
- ✅ `SigningWebhookSender` decorator
- ✅ **(AI)** Write a tiny receiver-side verify example (for docs/demo) including timestamp tolerance
- Learned / Stuck: 

### Day 13 — Kafka consumer (simple, manual commit)
- ✅ Write `DeliveryConsumer` with `enable.auto.commit=false`, process one message at a time first
- ✅ Persist `Delivery` + `DeliveryAttempt` rows; unique `(delivery_id, attempt_no)` + upsert
- [ ] End-to-end: curl event → mock receiver receives signed POST → DB rows exist
- ✅ **(AI)** Explain consumer groups & rebalancing with a diagram of what I just built
- Learned / Stuck: 

### Day 14 — Virtual Threads + bulkheads
- [ ] Learn: platform vs virtual threads, why blocking I/O is cheap on VT (read JEP 444 summary)
- ✅ Switch delivery to `newVirtualThreadPerTaskExecutor()`
- ✅ Add global + per-endpoint `Semaphore` (acquire per-endpoint **first**, release in `finally`)
- ✅ Test with `slow` mock: one slow endpoint must not block healthy ones
- ✅ **(AI)** Review for thread-safety and VT pinning (`synchronized` around I/O)
- Learned / Stuck: 

### Day 15 — OffsetTracker + week review
- ✅ Write `OffsetTracker` (contiguous watermark) yourself — hardest part, take your time
- ✅ Only the poll thread commits; VTs only `markDone` (`DeliveryPollLoop`)
- ✅ Unit test: out-of-order completion never commits past a gap (`OffsetTrackerTest`, `DeliveryPollLoopTest`)
- ✅ **(AI)** Rebalance listener (`onPartitionsRevoked`) + backpressure `pause()/resume()` — draft, then I trace through it
- ✅ **(AI)** Week 3 review
- Week 3 review (AI):
  - Ingest → Kafka → poll thread → virtual threads → persist works as one chain; the old `DeliveryConsumer` / `KafkaConsumerConfig` are replaced by `DeliveryPollLoop` / `DeliveryWorkerConfig`.
  - Safe by design: only the poll thread touches the `Consumer`; delivery threads only call `markDone`; a failed save is retried and never marks the offset done; unreadable messages are skipped so they cannot block a partition.
  - Rebalance: revoked partitions are drained (bounded by `drain-timeout`) and committed before they move; lost partitions are only forgotten.
  - Backpressure: pause at 1000 unfinished, resume at 500; polling continues while paused so the group keeps the member.
  - Open items: Day 13 end-to-end curl test and Day 14 JEP 444 reading are still unchecked; the Docker-based tests (73) could not run because Docker Desktop was off, so re-run `./mvnw test` with Docker up.
- Learned / Stuck: 

---

## WEEK 4 — Resilience

Goal: failures retry with backoff, poison messages land in DLQ, bad endpoints get paused, failed deliveries can be replayed.

### Day 16 — Retry policy + retry topics
- ✅ `RetryPolicy` interface + `ExponentialTierPolicy` (5s → 1m → 10m → 1h, jitter, max attempts) + unit test with injected `Clock`
- ✅ Create `webhook-retry-5s`, `-1m`, `-10m` topics (and `-1h`, because attempt 4 needs the 1h tier)
- ✅ Route `Retryable` outcome to the right tier with `notBefore` (`DeliveryDispatcher` + `RetryPublisher`)
- ✅ Notes on resilience: `docs/resilience.md`
- Learned / Stuck: 

### Day 17 — Retry consumer + DLQ
- ✅ `RetryConsumer`: wait until `notBefore` using pause/seek (never `Thread.sleep` on poll thread) — the same `DeliveryPollLoop`, a second instance (`retryPollLoop`) on the four retry topics with its own consumer group
- ✅ `webhook-dlq` topic; `Permanent` and exhausted → DLQ, delivery status = `DLQ`
- ✅ Test the worked example in LLD §14 (503, 503, 200) — `RetryFlowTest`, with the real policy and dispatcher, no Kafka needed
- ✅ **(AI)** Poison-pill handling: the poll loop is manual (no listener container), so `DefaultErrorHandler` does not apply; the same job is done in `DeliveryPollLoop`: an unreadable message is copied raw to `webhook-dlq` with headers (source topic/partition/offset), and its offset is committed only after that copy is saved
- Not run: end-to-end against a real broker (needs Docker). Do it once Docker is up: `curl` an event to an endpoint that returns 503 twice, and watch the three attempt rows appear.
- Learned / Stuck: 

### Day 18 — Circuit breaker (Redis Lua)
- ✅ Read LLD §7.6 state diagram first
- ✅ Write `RedisBreakerStore` + Lua (`recordFailure`, `tryAcquire`, `recordSuccess`) yourself — three scripts in `src/main/resources/scripts/breaker_*.lua`, wired into `DeliveryDispatcher`
- ✅ Single-probe test: N workers race at HALF_OPEN → exactly one gets PROBE (`RedisBreakerStoreTest`, 50 racing threads; needs Docker, so it has NOT been run yet)
- ✅ **(AI)** Review atomicity of the Lua script
- Review notes (AI):
  - Every script is one Redis step, and each reads `TIME` inside Redis, so the clocks of the workers do not matter. The check that decides the probe and the change `OPEN → HALF_OPEN` are in the same script, so two workers cannot both become the probe.
  - A probe whose worker crashed would leave the breaker `HALF_OPEN` forever; the acquire script lets a new probe start after `probe-timeout`.
  - Late results of calls that started before the breaker opened are ignored while it is `OPEN` (a late success must not close it; a late failure must not extend it).
  - A refused call is parked with the same attempt number and writes no attempt row, so an outage cannot use up the retry budget.
  - A 4xx counts as reachable, a 5xx/timeout as a failure; an exception from the sender counts as a failure so a probe cannot get stuck.
  - Redis down: the store fails open (every call allowed).
  - Checked by running the three scripts in a real Lua runtime against a small fake Redis (33 checks: threshold, cooldown doubling and cap, one probe, probe timeout, late results, reset). The real-Redis test still has to be run once Docker is up: `./mvnw test -Dtest=RedisBreakerStoreTest`.
- Learned / Stuck: 

### Day 19 — SSRF guard + endpoint states
- ✅ `SsrfGuard`: resolve host, block loopback/private/link-local/`169.254.169.254`, connect to resolved IP — resolves and checks every address; `GuardedWebhookSender` wraps the sender. "Connect to the resolved IP" is only partly done: the JDK `HttpClient` resolves again, so DNS rebinding is reduced by the JVM's 30 s lookup cache but not closed (see `docs/resilience.md` section 11)
- ✅ Unit tests with tricky inputs (`localhost`, `127.1`, decimal IP, IPv6) — `SsrfGuardTest`, 83 cases
- ✅ Endpoint state transitions (`ACTIVE` / `PAUSED_BY_BREAKER` / `DISABLED`); `POST /endpoints/{id}/enable`, `/test` (plus `/disable`)
- ✅ **(AI)** Think of bypass attempts I missed — table in `docs/resilience.md` section 11
- Found while building it:
  - The matcher only returned `ACTIVE` endpoints. Marking an endpoint `PAUSED_BY_BREAKER` would have made ingest drop every event during an outage, so the matcher now uses `ACTIVE` and `PAUSED_BY_BREAKER`.
  - `::1` was first read as a "this-network" address and blocked `localhost` in dev mode; fixed, and the tests caught it.
  - `0177.0.0.1` is decimal for Java (177.0.0.1), not octal. Guard and client use the same parser, so they agree.
- Not run: API tests for the three new routes (they need Docker). The service logic is covered by `EndpointServiceStateTest`.
- Learned / Stuck: 

### Day 20 — Replay + week review
- [x] `ReplayService.replay` (tenant-scoped!) + `POST /deliveries/{id}/replay`
- [x] **(AI)** Bulk replay endpoint + audit row
- [x] **(AI)** `AlertSettingsController` + alert trigger (draft; I review)
- [x] Manual chaos: kill receiver mid-run → retries → DLQ → replay works  *(not run by hand: Docker is off. `ReplayFlowTest` runs the same story in memory, and the manual steps are in `docs/resilience.md` section 13)*
- [x] **(AI)** Week 4 review
- Learned / Stuck: replay creates a new delivery so history is never rewritten; `replayed_at` + `Idempotency-Key` make repeats safe; save-then-publish needs an undo.
- Not verified: `V4__replay_and_alerts.sql`, the SQL in `ReplayRepository` and the HTTP routes need Docker (Postgres/Kafka) and have not run. All 64 unit tests of this area pass.
- Not enforced: "admin only" for bulk replay and `PUT /alert-settings`. Roles arrive with JWT on Day 21. Alerts only log; no email yet.

**Week 4 review**
- Built: retry tiers, DLQ, offset watermark, circuit breaker, SSRF guard, endpoint states, replay, alerts.
- Strongest: every failure path ends somewhere visible (retry, park, DLQ, or alert), and each has a test.
- Risks to fix next: (1) no role checks yet; (2) DNS rebinding only partly closed; (3) `/test` has no rate limit; (4) alert cooldown is per instance; (5) the Docker-only tests (repositories, Redis breaker, API, V4 migration) have never run on this machine, so run them as soon as Docker is on, before Week 5.
- Replay of a very old delivery needs its partition to still exist (`created_at` is in the key); retention must not drop DLQ rows that are still replayable.

---

## WEEK 5 — Control plane

Goal: dashboard-facing APIs: login, delivery search, metrics, live SSE stream, admin.

### Day 21 — JWT login
- [ ] Users table + migration; password hashing (BCrypt)
- [ ] `AuthController`: login, refresh, me. Write login yourself
- [ ] `JwtFilter` alongside `ApiKeyAuthFilter`; roles `VIEWER` / `ADMIN` / `PLATFORM_ADMIN`
- [ ] **(AI)** Refresh-token rotation + review of JWT mistakes
- Learned / Stuck: 

### Day 22 — Deliveries API
- [ ] `GET /deliveries` with filters (status, endpoint, from/to) + `GET /deliveries/{id}` with attempts
- [ ] Check the indexes with `EXPLAIN` — confirm no seq scan on big data
- [ ] **(AI)** Cursor pagination reuse + seed script to generate 100k fake deliveries
- Learned / Stuck: 

### Day 23 — Metrics
- [ ] `MetricsRegistry` with `LongAdder` (why not `AtomicLong`? write the answer in Notes)
- [ ] Latency percentiles (Micrometer Timer or HdrHistogram)
- [ ] `GET /metrics/summary`, `/metrics/endpoints/{id}`
- [ ] **(AI)** Actuator + Prometheus endpoint config
- Learned / Stuck: 

### Day 24 — SSE streaming
- [ ] Learn SSE vs WebSocket; write `SseBroadcaster` (`SseEmitter`, remove on complete/timeout/error)
- [ ] `GET /stream/metrics` (1/s) and `/stream/deliveries`
- [ ] Drop slow clients, heartbeat every 15 s
- [ ] **(AI)** Solve the `EventSource` can't-send-headers problem (ticket approach) — compare options, then I choose
- Learned / Stuck: 

### Day 25 — Admin + week review
- [ ] `AdminController`: create tenant, list tenants, set rate limit
- [ ] **(AI)** `system-health` endpoint (Kafka lag, DLQ size, open breakers)
- [ ] Authorization tests: VIEWER can't do ADMIN things; tenant A can't read tenant B
- [ ] **(AI)** Week 5 security review
- Learned / Stuck: 

---

## WEEK 6 — Hardening & proof

Goal: tests, chaos proof, benchmark numbers, docs, ready to show.

### Day 26 — Integration tests
- [ ] Testcontainers (Postgres + Redis + Kafka) base test class
- [ ] One full happy-path test: ingest → Kafka → deliver → DB `DELIVERED`
- [ ] **(AI)** Failure-path tests: 500s → retry → DLQ; duplicate idempotency key
- Learned / Stuck: 

### Day 27 — Concurrency & chaos tests
- [ ] Rate limiter under parallel load (≤ limit holds)
- [ ] Kill-the-worker test: `docker stop` mid-load → 0 events lost (duplicates OK)
- [ ] **(AI)** Toxiproxy/WireMock fault injection setup
- Learned / Stuck: 

### Day 28 — k6 load test
- [ ] Write the k6 script yourself (500 VUs, mock receiver with 200–500 ms latency)
- [ ] Record: req/s, p95/p99 ingest latency, memory
- [ ] **(AI)** Help interpret results, find the bottleneck
- Learned / Stuck: 

### Day 29 — Virtual vs platform threads benchmark
- [ ] Toggle config: Tomcat 200 platform threads vs Virtual Threads, same workload
- [ ] Capture numbers in a table (these go on the resume — do not invent them)
- [ ] **(AI)** Tune the top bottleneck found Day 28
- Learned / Stuck: 

### Day 30 — Docs + cleanup
- [ ] `README.md`: run instructions, architecture, benchmark table
- [ ] **(AI)** Final code review of the whole repo; OpenAPI/Swagger docs
- [ ] Dockerfile for the backend + full `docker-compose up` works from scratch
- [ ] Remove dead code, check no secrets in repo
- Learned / Stuck: 

---

## Daily log (one line per day)

| Day | Date | Done? | Hours | Notes |
|-----|------|-------|-------|-------|
| 1 | | | | |

## Parking lot (ideas that are NOT in scope yet)
- Transactional outbox for exact fan-out (HLD §7.8)
- Sliding-window *counter* limiter for huge tenants
- Delivery table partition auto-creation job
- React dashboard (Week 7+)
