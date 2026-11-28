# PulseGuard — Low-Level Design (LLD)

> **LLD answers: "How exactly is it built inside — classes, interfaces, schemas, algorithms, concurrency, errors?"**
> Input to LLD is the [HLD](./HLD.md) (boxes + decisions). Output of LLD is something a teammate can code from without asking you questions.
> Cross-project learning lives in [growth_of_SeniorSD.md](./growth_of_SeniorSD.md).

---

## 0. HLD vs LLD — the difference

| | **HLD** | **LLD** |
|---|---------|---------|
| Question | *What* are the parts and *why* these technologies? | *How* does each part work internally? |
| Granularity | Services, queues, databases, data flow | Packages, classes, interfaces, methods, tables, algorithms |
| Audience | Architects, PMs, other teams | Engineers who implement and review |
| Diagrams | Architecture, sequence between services, deployment | Class, state machine, sequence between objects, ER (columns), flowchart of an algorithm |
| Driven by | NFRs (scale, availability, durability) | Correctness, extensibility, testability, concurrency safety |
| Typical mistakes | Too few numbers, boxes without justification | God classes, hidden shared state, no error paths |
| "Done" when | Others can point to a box and know its job | A junior can implement it and tests are obvious |
| Interview phrasing | "Design a webhook delivery system" | "Design the rate limiter class / the retry module" |

**Rule of thumb:** if the sentence contains a *noun that is a deployable thing* (Kafka, Redis, service) it's HLD. If it contains a *class, method, lock, column, or algorithm step* it's LLD.

---

## 1. How to approach an LLD (interview & real work)

| # | Step | What you produce |
|---|------|------------------|
| 1 | **Restate scope** — which slice of the HLD am I designing? | One sentence + in/out of scope |
| 2 | **Requirements → use cases** (functional + NFR that touch this slice) | Numbered list |
| 3 | **Identify entities & value objects** (nouns) | Domain model |
| 4 | **Identify behaviours** (verbs) and assign to the owner of the data | Interfaces / method signatures |
| 5 | **Pick patterns only where a *force* demands them** | Pattern ↔ reason table |
| 6 | **Draw class diagram** | Relationships, not just boxes |
| 7 | **Draw sequence/state diagrams for the 2–3 critical flows** | Including error paths |
| 8 | **Concurrency & consistency analysis** | Who shares what, locking, atomicity |
| 9 | **Data model** (tables, indexes, constraints) | DDL |
| 10 | **Error handling & edge cases** | Table |
| 11 | **Testability** — seams for mocking, test plan | |
| 12 | **Walk through with an example** | Prove it works |

**Forces → patterns (don't use a pattern because it's famous):**

| Force ("I have a problem where…") | Pattern |
|------|---------|
| Several interchangeable algorithms (rate-limit variants, retry schedules) | **Strategy** |
| Behaviour depends on state with rules for transitions (circuit breaker, delivery status) | **State** |
| Many listeners need to react to an event (SSE, metrics, audit) | **Observer / pub-sub** |
| Build step-by-step objects with many optional fields (outbound request) | **Builder** |
| Wrap cross-cutting concerns (auth, metrics, logging) | **Decorator / Chain of Responsibility** |
| Hide a messy external API (Kafka, Redis, HTTP) behind a seam | **Adapter / Port-and-Adapter (Hexagonal)** |
| Create objects by type (`event.type` → handler) | **Factory** |
| Need to swap infrastructure in tests | **Dependency Inversion** |

---

## 2. Scope of this LLD

Designing the **internal structure** of: Ingestion pipeline, Rate limiter, Idempotency, Signer, Dispatcher (concurrency + offsets), Retry policy, Circuit breaker, Replay, Metrics/SSE, and the DB schema.

### 2.1 Requirements this LLD must satisfy (from HLD)

FR2–FR9, NFR2 (latency), NFR3/4 (durability, at-least-once), NFR6 (isolation), NFR8 (security), NFR9 (traceability).

### 2.2 Design principles applied

| Principle | Where |
|-----------|-------|
| **SRP** | Controller only maps HTTP↔DTO; service holds orchestration; limiter only limits |
| **OCP** | New rate-limit algorithm = new `RateLimiter` impl, no edits to the pipeline |
| **LSP/ISP** | Small ports: `RateLimiter`, `IdempotencyStore`, `EventPublisher`, `WebhookSender` |
| **DIP** | Domain/service depends on ports; Redis/Kafka/HTTP are adapters |
| **Fail fast, validate at the boundary** | DTO validation in the controller layer |
| **Immutability** | `record`s for events, results, config |
| **Make illegal states unrepresentable** | `sealed interface DeliveryOutcome` |

---

## 3. Package structure (hexagonal / ports & adapters)

```
com.pulseguard.backend
├── api                     // inbound adapters (REST, SSE)
│   ├── ingest              EventController, EventRequest, EventAccepted
│   ├── control             EndpointController, DeliveryController, ReplayController
│   ├── stream              MetricsStreamController
│   └── error               GlobalExceptionHandler, ProblemDetail mapping
├── application             // use cases / orchestration (no framework details)
│   ├── IngestEventService
│   ├── DispatchService
│   ├── ReplayService
│   └── EndpointService
├── domain                  // pure Java, no Spring
│   ├── model               Event, Delivery, DeliveryAttempt, Endpoint, Tenant
│   ├── policy              RetryPolicy, BackoffSchedule, ErrorClassifier
│   ├── breaker             CircuitState, CircuitBreakerPolicy
│   └── port                RateLimiter, IdempotencyStore, EventPublisher,
│                           WebhookSender, DeliveryRepository, BreakerStore, Clock
├── infrastructure          // outbound adapters
│   ├── redis               RedisSlidingWindowLimiter, RedisIdempotencyStore, RedisBreakerStore
│   ├── kafka               KafkaEventPublisher, DispatcherListener, RetryTierListener, KafkaConfig
│   ├── http                JdkWebhookSender (java.net.http.HttpClient), SsrfGuard
│   ├── persistence         JpaDeliveryRepository, entities, mappers
│   └── security            ApiKeyAuthFilter, ApiKeyHasher, SecretCipher
├── observability           MetricsRegistry (LongAdder), SseBroadcaster
└── config                  AppProperties (@ConfigurationProperties), ExecutorConfig
```

**Why this shape:** `domain` has zero framework imports → unit tests run in milliseconds, and swapping Kafka/Redis is an adapter change. This is the single most valuable LLD decision in the project.

---

## 4. Domain model (class diagram)

```mermaid
classDiagram
    class Tenant {
        +UUID id
        +String name
        +int ratePerMinute
    }
    class ApiKey {
        +UUID id
        +String prefix
        +String keyHash
        +boolean active
    }
    class Endpoint {
        +UUID id
        +UUID tenantId
        +URI url
        +Set~String~ eventTypes
        +EndpointState state
        +String secretEncrypted
        +int maxConcurrency
    }
    class Event {
        <<record>>
        +UUID id
        +UUID tenantId
        +String type
        +JsonNode payload
        +Instant createdAt
        +String traceId
    }
    class Delivery {
        +UUID id
        +UUID eventId
        +UUID endpointId
        +DeliveryStatus status
        +int attemptCount
        +Instant nextRetryAt
    }
    class DeliveryAttempt {
        +UUID id
        +UUID deliveryId
        +int attemptNo
        +Integer httpStatus
        +int latencyMs
        +String errorClass
        +Instant at
    }
    class EndpointState {
        <<enum>>
        ACTIVE
        PAUSED_BY_BREAKER
        DISABLED
    }
    class DeliveryStatus {
        <<enum>>
        PENDING
        DELIVERED
        RETRYING
        DLQ
    }
    Tenant "1" --> "*" ApiKey
    Tenant "1" --> "*" Endpoint
    Tenant "1" --> "*" Event
    Event "1" --> "*" Delivery
    Endpoint "1" --> "*" Delivery
    Delivery "1" --> "*" DeliveryAttempt
    Endpoint --> EndpointState
    Delivery --> DeliveryStatus
```

**Wire format on Kafka** (versioned envelope — future-proofing):

```java
public record DeliveryMessage(
    int schemaVersion,       // bump on breaking change
    UUID eventId,
    UUID deliveryId,
    UUID endpointId,
    UUID tenantId,
    String eventType,
    String payloadJson,      // raw string: do NOT re-serialize, signature must match byte-for-byte
    int attempt,             // 1-based
    Instant createdAt,       // for delivery-lag metric
    Instant notBefore,       // retry tier honours this
    String traceId) {}
```

> **Gotcha:** sign the exact bytes you send. If you parse and re-serialise JSON between ingest and send, key order/whitespace may change and receivers' signature verification fails. Store/transport payload as a raw string.

---

## 5. Ingestion pipeline

### 5.1 Ports (interfaces)

```java
public interface RateLimiter {
    RateLimitDecision tryAcquire(UUID tenantId, int limit, Duration window);
}
public record RateLimitDecision(boolean allowed, long remaining, Duration retryAfter) {}

public interface IdempotencyStore {
    IdempotencyResult begin(UUID tenantId, String key);          // SET NX
    void complete(UUID tenantId, String key, UUID eventId);      // store result
    void abandon(UUID tenantId, String key);                     // DEL on failure
}
public sealed interface IdempotencyResult {
    record Fresh() implements IdempotencyResult {}
    record InProgress() implements IdempotencyResult {}                  // concurrent duplicate → 409
    record Duplicate(UUID originalEventId) implements IdempotencyResult {}
}

public interface EventPublisher {
    CompletableFuture<Void> publish(DeliveryMessage msg);        // completes on broker ack
}
```

### 5.2 Orchestration

```java
public EventAccepted ingest(AuthContext auth, EventRequest req, String idemKey) {
    var limit = rateLimiter.tryAcquire(auth.tenantId(), auth.ratePerMinute(), Duration.ofMinutes(1));
    if (!limit.allowed()) throw new RateLimitedException(limit.retryAfter());

    switch (idempotency.begin(auth.tenantId(), idemKey)) {
        case Duplicate d  -> { return new EventAccepted(d.originalEventId(), true); }
        case InProgress i -> throw new ConflictException("request in progress");
        case Fresh f      -> { /* continue */ }
    }
    UUID eventId = UUID.randomUUID();            // use UUIDv7 for index locality, see §9.3
    try {
        // fan-out: one message per matching ACTIVE endpoint
        var futures = endpoints.matching(auth.tenantId(), req.type()).stream()
                .map(ep -> publisher.publish(toMessage(eventId, ep, req)))
                .toList();
        futures.forEach(CompletableFuture::join);  // wait broker ack (acks=all)
        idempotency.complete(auth.tenantId(), idemKey, eventId);
        return new EventAccepted(eventId, false);
    } catch (Exception e) {
        idempotency.abandon(auth.tenantId(), idemKey);   // allow client retry
        throw new ServiceUnavailableException(e);
    }
}
```

**Partial fan-out failure:** if 2 of 3 publishes succeed and 1 fails, we abandon the key and the client retries → the 2 successful endpoints get a duplicate. Acceptable under at-least-once; the alternative (transactional outbox) is documented in HLD §7.8. Say this explicitly in a review.

**Endpoint lookup caching:** `endpoints.matching` is on the hot path (NFR2) → Caffeine cache, TTL ~30 s, invalidated on endpoint CRUD.

### 5.3 Class diagram

```mermaid
classDiagram
    class EventController {
        +ResponseEntity~EventAccepted~ post(EventRequest, Idempotency-Key)
    }
    class ApiKeyAuthFilter {
        +doFilter() AuthContext
    }
    class IngestEventService {
        +ingest(AuthContext, EventRequest, String) EventAccepted
    }
    class RateLimiter {
        <<interface>>
        +tryAcquire(UUID, int, Duration) RateLimitDecision
    }
    class RedisSlidingWindowLimiter
    class LocalFallbackLimiter
    class ResilientRateLimiter {
        -primary RateLimiter
        -fallback RateLimiter
    }
    class IdempotencyStore {
        <<interface>>
    }
    class RedisIdempotencyStore
    class EventPublisher {
        <<interface>>
    }
    class KafkaEventPublisher
    EventController --> IngestEventService
    ApiKeyAuthFilter ..> EventController : AuthContext
    IngestEventService --> RateLimiter
    IngestEventService --> IdempotencyStore
    IngestEventService --> EventPublisher
    RateLimiter <|.. RedisSlidingWindowLimiter
    RateLimiter <|.. LocalFallbackLimiter
    RateLimiter <|.. ResilientRateLimiter
    ResilientRateLimiter o--> RedisSlidingWindowLimiter
    ResilientRateLimiter o--> LocalFallbackLimiter
    IdempotencyStore <|.. RedisIdempotencyStore
    EventPublisher <|.. KafkaEventPublisher
```

`ResilientRateLimiter` is a **Decorator** (adds fail-open behaviour to any limiter) — a force-driven pattern from HLD T8.

---

## 6. Rate limiter internals

### 6.1 Algorithm — sliding window log in Redis ZSET

```lua
-- KEYS[1] = rl:{tenantId}   ARGV: now_ms, window_ms, limit, member_id
local now, window, limit = tonumber(ARGV[1]), tonumber(ARGV[2]), tonumber(ARGV[3])
redis.call('ZREMRANGEBYSCORE', KEYS[1], 0, now - window)          -- evict expired
local count = redis.call('ZCARD', KEYS[1])
if count < limit then
  redis.call('ZADD', KEYS[1], now, ARGV[4])                       -- unique member (not just 'now'!)
  redis.call('PEXPIRE', KEYS[1], window)                          -- auto-clean idle keys
  return {1, limit - count - 1, 0}
else
  local oldest = redis.call('ZRANGE', KEYS[1], 0, 0, 'WITHSCORES')[2]
  return {0, 0, (tonumber(oldest) + window) - now}               -- retry-after ms
end
```

**Why correct:**
- All steps run atomically (Redis single-threaded) → no check-then-act race across gateways.
- **Member must be unique** (UUID), else two requests in the same millisecond overwrite each other and undercount (classic bug).
- `now` must come from **one clock** — pass Redis `TIME` or accept small skew; don't mix gateway clocks silently (note the skew as a known limitation or use `redis.call('TIME')` inside the script).
- `PEXPIRE` prevents keys of dead tenants from living forever.

### 6.2 Complexity & alternative

Memory O(limit) per tenant. For a tenant with limit 100k/min that's heavy → switch to **sliding window counter** (two fixed buckets, weighted: `prev*(1-elapsed/window) + curr`). Because it is behind the `RateLimiter` port (Strategy), this is a config change, not a rewrite — OCP in action.

```mermaid
flowchart TD
    A[tryAcquire] --> B[EVALSHA script]
    B -->|NOSCRIPT| C[SCRIPT LOAD then retry]
    B --> D{allowed?}
    D -- yes --> E[allowed=true remaining=n]
    D -- no --> F[allowed=false retryAfter]
    B -->|RedisException| G[fallback limiter<br/>log + metric]
```

---

## 7. Dispatcher (concurrency design) — the hardest LLD part

### 7.1 Threading model

```mermaid
flowchart LR
    subgraph Platform threads
        C1[Kafka poll thread #1]
        C2[Kafka poll thread #2]
    end
    subgraph "Virtual-thread executor (unbounded, cheap)"
        V1[VT: deliver msg A]
        V2[VT: deliver msg B]
        V3[VT: deliver msg C]
    end
    subgraph Guards
        G[Global Semaphore 5000]
        E[Per-endpoint Semaphore<br/>maxConcurrency e.g. 20]
    end
    C1 --> V1 & V2
    C2 --> V3
    V1 & V2 & V3 --> G --> E --> HTTP[(HttpClient)]
```

- `Executors.newVirtualThreadPerTaskExecutor()` — **never pool virtual threads**; they're meant to be created per task.
- **Bounding is now our job.** Platform pools gave implicit backpressure; VTs don't. Two semaphores:
  - *Global* (protect our own sockets/memory),
  - *Per-endpoint* (protect the customer; **bulkhead**) — held in a `ConcurrentHashMap<UUID, Semaphore>` (`computeIfAbsent`).
- **Acquire order matters (deadlock/starvation):** acquire *per-endpoint first, then global*, otherwise one slow endpoint can hold global permits while waiting on its own limit and starve healthy ones.
- **Backpressure to Kafka:** if too many in-flight, **pause** the consumer partitions (`consumer.pause()`) instead of letting the hand-off queue grow without bound; resume when in-flight < low-watermark.
- **Pinning:** on Java 21, `synchronized` blocks around blocking I/O *pin* the carrier thread. Use `ReentrantLock` in hot paths and avoid `synchronized` around the HTTP call (JEP 491 fixes this in 24+, not 21).

### 7.2 Delivery flow (per message)

```mermaid
sequenceDiagram
    participant L as Poll loop
    participant VT as Virtual thread
    participant BK as BreakerStore
    participant SG as SsrfGuard
    participant S as WebhookSender
    participant RP as RetryRouter
    participant DB as DeliveryRepository
    participant OT as OffsetTracker
    L->>VT: submit(msg, partition, offset)
    VT->>VT: acquire endpoint sem, global sem
    VT->>BK: isOpen(endpoint)?
    alt breaker OPEN
        VT->>RP: scheduleRetry(msg, no attempt consumed)
    else CLOSED / HALF_OPEN probe
        VT->>SG: validate(url) (resolve DNS, block private IPs)
        VT->>S: send(signed request, 5s timeout)
        S-->>VT: DeliveryOutcome
        VT->>DB: save attempt
        VT->>BK: recordResult(endpoint, outcome)
        alt Success
            Note over VT: done
        else Retryable
            VT->>RP: scheduleRetry(msg.attempt+1)
        else NonRetryable / Exhausted
            VT->>RP: toDlq(msg, reason)
        end
    end
    VT->>OT: markDone(partition, offset)
    VT->>VT: release semaphores (finally)
```

### 7.3 Offset tracking with out-of-order completion

Problem: offsets 100..105 in flight; 103 finishes first. Committing 103 would **skip** 100–102 if we crash now → loss.
Solution: per-partition **contiguous watermark**.

```java
final class OffsetTracker {
    private final ConcurrentSkipListSet<Long> done = new ConcurrentSkipListSet<>();
    private final AtomicLong committed;                       // next offset to commit
    void markDone(long offset) { done.add(offset); }
    /** Called by the poll thread only (consumer isn't thread-safe!). */
    OptionalLong advance() {
        long next = committed.get();
        while (done.remove(next)) next++;
        if (next == committed.get()) return OptionalLong.empty();
        committed.set(next);
        return OptionalLong.of(next);   // commitSync/Async(partition → next)
    }
}
```

- `KafkaConsumer` is **not thread-safe**: virtual threads only call `markDone`; **only the poll thread** calls `advance()` and `commit`.
- On **rebalance** (`ConsumerRebalanceListener.onPartitionsRevoked`): wait for in-flight of revoked partitions (bounded), commit watermark, discard tracker. Duplicates after rebalance are expected → at-least-once.
- Set `max.poll.interval.ms` high enough that backpressure pauses don't get the consumer kicked out; keep calling `poll()` while paused (returns empty).

### 7.4 Outcome modelling (sealed types → no stringly-typed errors)

```java
public sealed interface DeliveryOutcome {
    record Success(int status, long latencyMs) implements DeliveryOutcome {}
    record Retryable(Integer status, String reason, Duration retryAfterHint) implements DeliveryOutcome {}
    record Permanent(int status, String reason) implements DeliveryOutcome {}   // 400/401/404/410...
}
```

`ErrorClassifier` (pure function, trivial to unit test):

| Signal | Outcome |
|--------|---------|
| 2xx | Success |
| 408, 429, 5xx | Retryable (honour `Retry-After`) |
| Timeout, `ConnectException`, `SSLException` (transient) | Retryable |
| 3xx | Permanent (we don't follow redirects — SSRF) |
| 400, 401, 403, 404, 410 | Permanent (410 → also `Endpoint.state = DISABLED`) |
| Deserialisation / schema error | Permanent → DLQ immediately |
| `SsrfViolation` | Permanent, disable endpoint, alert |

### 7.5 Retry policy (Strategy)

```java
public interface RetryPolicy {
    Optional<RetryDecision> next(int attemptJustFailed, DeliveryOutcome.Retryable cause, Instant now);
}
public record RetryDecision(String topic, Instant notBefore) {}

// ExponentialTierPolicy: tiers [5s → 1m → 10m → 1h], jitter ±20%, maxAttempts=5 → empty() = go to DLQ
```

**Retry-tier consumer:** reads message, if `now < notBefore` → `consumer.pause(partition)` and `seek` back to the offset, resume after the delay (don't `Thread.sleep` on the poll thread; per-tier partitions are separate so a long wait only delays that tier).

### 7.6 Circuit breaker (State pattern; state in Redis)

```mermaid
stateDiagram-v2
    [*] --> CLOSED
    CLOSED --> OPEN: consecutiveFailures >= 10
    OPEN --> HALF_OPEN: cooldown elapsed (e.g. 60s, doubles on repeat trips)
    HALF_OPEN --> CLOSED: probe succeeds
    HALF_OPEN --> OPEN: probe fails (cooldown × 2, cap 30m)
```

Redis hash `cb:{endpointId}`: `state, failures, openedAt, cooldownMs`. Transitions done in **Lua** (atomic):
- `recordFailure`: `HINCRBY failures`; if ≥ threshold → set OPEN.
- `tryAcquire`: if OPEN and `now ≥ openedAt+cooldown` → atomically set `HALF_OPEN` and return `PROBE` to **exactly one** caller (others get `REJECT`) — without atomicity, N workers all become "the probe".
- `recordSuccess`: reset to CLOSED, failures=0.

### 7.7 Webhook sender & signature

```java
// header:  X-PulseGuard-Signature: t=1731500000,v1=<hex>
String signedPayload = timestamp + "." + rawBody;
byte[] mac = hmacSha256(secret, signedPayload);           // javax.crypto.Mac (create per call; Mac is not thread-safe)
```

- Compare on the receiver side with `MessageDigest.isEqual` (constant time) — mention in your receiver docs.
- Headers: `X-PulseGuard-Event-Id`, `-Delivery-Id`, `-Attempt`, `-Timestamp`, `Content-Type: application/json`.
- One shared `java.net.http.HttpClient` (thread-safe, pooled), `connectTimeout=2s`, per-request `timeout=5s`, `followRedirects(NEVER)`.
- **SSRF guard:** resolve the host yourself → reject loopback/link-local/site-local/multicast/`169.254.169.254` → connect to the **resolved IP** (prevents DNS-rebinding between check and use).

```mermaid
classDiagram
    class WebhookSender { <<interface>> +send(DeliveryMessage, Endpoint) DeliveryOutcome }
    class JdkWebhookSender
    class SigningWebhookSender { -delegate WebhookSender -signer HmacSigner }
    class MetricsWebhookSender { -delegate WebhookSender -metrics MetricsRegistry }
    class HmacSigner { +sign(secret, ts, body) String }
    class SsrfGuard { +assertSafe(URI) InetAddress }
    WebhookSender <|.. JdkWebhookSender
    WebhookSender <|.. SigningWebhookSender
    WebhookSender <|.. MetricsWebhookSender
    SigningWebhookSender o--> WebhookSender
    MetricsWebhookSender o--> WebhookSender
    SigningWebhookSender --> HmacSigner
    JdkWebhookSender --> SsrfGuard
```

Decorator chain `Metrics → Signing → Jdk` keeps each concern separately testable.

---

## 8. Replay & control plane

```mermaid
sequenceDiagram
    participant UI
    participant C as ReplayController
    participant S as ReplayService
    participant DB as DeliveryRepository
    participant K as EventPublisher
    UI->>C: POST /deliveries/{id}/replay
    C->>S: replay(tenant, id)
    S->>DB: load delivery (tenant-scoped!)
    S->>S: assert status ∈ {DLQ, DELIVERED?}  (policy)
    S->>K: publish(new message, attempt=1, replayOf=id)
    S->>DB: status=PENDING, audit row (who, when)
    S-->>C: 202
```

Replay is **idempotent per request** (client-supplied key) and always **tenant-scoped** (never trust an ID alone — IDOR).

---

## 9. Data model

### 9.1 Tables

```sql
CREATE TABLE tenant   (id uuid PRIMARY KEY, name text NOT NULL, rate_per_minute int NOT NULL DEFAULT 6000,
                       created_at timestamptz NOT NULL DEFAULT now());

CREATE TABLE api_key  (id uuid PRIMARY KEY, tenant_id uuid NOT NULL REFERENCES tenant,
                       prefix text NOT NULL, key_hash bytea NOT NULL, active boolean NOT NULL DEFAULT true,
                       UNIQUE (prefix));

CREATE TABLE endpoint (id uuid PRIMARY KEY, tenant_id uuid NOT NULL REFERENCES tenant,
                       url text NOT NULL, event_types text[] NOT NULL, secret_enc bytea NOT NULL,
                       state text NOT NULL DEFAULT 'ACTIVE', max_concurrency int NOT NULL DEFAULT 20);
CREATE INDEX ix_endpoint_tenant_state ON endpoint (tenant_id, state);

CREATE TABLE delivery (
    id uuid, event_id uuid NOT NULL, endpoint_id uuid NOT NULL, tenant_id uuid NOT NULL,
    status text NOT NULL, attempt_count int NOT NULL DEFAULT 0,
    next_retry_at timestamptz, created_at timestamptz NOT NULL,
    PRIMARY KEY (id, created_at)                     -- partition key must be in PK
) PARTITION BY RANGE (created_at);

CREATE TABLE delivery_attempt (
    id uuid, delivery_id uuid NOT NULL, attempt_no int NOT NULL, http_status int,
    latency_ms int, error_class text, at timestamptz NOT NULL,
    PRIMARY KEY (id, at)
) PARTITION BY RANGE (at);

CREATE INDEX ix_delivery_tenant_status_time ON delivery (tenant_id, status, created_at DESC);  -- dashboard list
CREATE INDEX ix_delivery_endpoint_time      ON delivery (endpoint_id, created_at DESC);
CREATE INDEX ix_attempt_delivery            ON delivery_attempt (delivery_id, attempt_no);
```

### 9.2 ER diagram (with columns)

```mermaid
erDiagram
    tenant ||--o{ api_key : has
    tenant ||--o{ endpoint : has
    endpoint ||--o{ delivery : receives
    delivery ||--o{ delivery_attempt : has
    tenant { uuid id PK  text name  int rate_per_minute }
    api_key { uuid id PK  uuid tenant_id FK  text prefix UK  bytea key_hash  bool active }
    endpoint { uuid id PK  uuid tenant_id FK  text url  text_arr event_types  bytea secret_enc  text state  int max_concurrency }
    delivery { uuid id PK  uuid event_id  uuid endpoint_id FK  text status  int attempt_count  timestamptz next_retry_at  timestamptz created_at PK }
    delivery_attempt { uuid id PK  uuid delivery_id  int attempt_no  int http_status  int latency_ms  text error_class  timestamptz at PK }
```

### 9.3 Design notes

- **UUIDv7 (time-ordered)** instead of random UUIDv4 for hot tables: random UUIDs shred B-tree locality → slow inserts at 2k+/s.
- **Partition by day**, create tomorrow's partition ahead of time (job), `DROP` partitions past retention — O(1) vs `DELETE` of millions of rows (bloat/vacuum).
- **Batch inserts** of attempts (`saveAll` + JDBC batching, flush every N ms) — one row per insert at 2.6k/s will hurt.
- **Upsert-on-redelivery:** at-least-once means the same `(delivery_id, attempt_no)` may be written twice → unique constraint + `ON CONFLICT DO NOTHING`.
- **API-key lookup:** `prefix` (indexed, non-secret) → fetch row → constant-time compare of `hash(key)`. Cache in Caffeine for 60 s.
- **Flyway** for migrations; never `ddl-auto=update` beyond local dev.

---

## 10. API contracts

### 10.1 Ingest

```
POST /api/v1/events
Authorization: Bearer pg_live_<prefix>_<secret>
Idempotency-Key: 8d1f…            (optional but recommended, ≤ 255 chars)
Content-Type: application/json

{ "type": "payment.succeeded", "payload": { ... } }        // payload ≤ 256 KB

202 Accepted   { "eventId": "…", "duplicate": false }
```

| Status | When | Body (RFC 7807 `application/problem+json`) |
|--------|------|------|
| 202 | accepted | `eventId` |
| 200 | duplicate Idempotency-Key | original `eventId`, `duplicate:true` |
| 400 | invalid JSON / schema | field errors |
| 401 | bad/missing key | |
| 409 | same Idempotency-Key currently in progress | |
| 413 | payload too large | |
| 422 | no endpoint subscribed to this type (policy choice; or 202 with zero deliveries) | |
| 429 | rate limited | `Retry-After`, `X-RateLimit-Remaining` |
| 503 | broker unavailable | retry with same key |

### 10.2 Control plane (summary)

`POST /endpoints` (201), `GET /endpoints?cursor=` (**cursor pagination** — offset pagination degrades on huge tables), `PATCH /endpoints/{id}`, `DELETE`, `GET /deliveries?status=&endpointId=&from=&to=&cursor=`, `GET /deliveries/{id}` (with attempts), `POST /deliveries/{id}/replay`, `GET /stream/metrics` (SSE, `text/event-stream`, heartbeat every 15 s so proxies don't kill it).

---

## 11. Observability internals

```java
public final class MetricsRegistry {
    private final LongAdder delivered = new LongAdder(), failed = new LongAdder(), retried = new LongAdder();
    private final ConcurrentHashMap<UUID, LatencyHistogram> perEndpoint = new ConcurrentHashMap<>();
    // snapshot() every 1s by a scheduled VT/ScheduledExecutor: sumThenReset() → rate = delta / 1s
}
```

- **`LongAdder` over `AtomicLong`**: under heavy contention it stripes into cells → far less CAS retry. Trade-off: `sum()` isn't an atomic snapshot — fine for metrics, wrong for anything needing exact consistency.
- Latency: fixed-bucket histogram (e.g. HdrHistogram / Micrometer `Timer` with percentiles) — **never** compute percentiles by averaging averages.
- `SseBroadcaster`: `CopyOnWriteArrayList<SseEmitter>`; remove emitter on `onCompletion/onTimeout/onError`; slow clients get **dropped**, not buffered (otherwise one slow browser leaks memory — same noisy-neighbour logic as webhooks).
- MDC: `traceId`, `eventId`, `deliveryId`, `endpointId` in every log line; propagate trace id in Kafka headers and the outbound webhook.

---

## 12. Error-handling matrix

| Layer | Error | Handling |
|-------|-------|----------|
| API | Validation | `400` problem+json, no stack trace leak |
| API | Auth fail | `401`, constant-time compare, same message for "no such key" vs "bad secret" |
| Ingest | Redis down | `ResilientRateLimiter` → fallback + metric; idempotency → PG unique-index backstop |
| Ingest | Kafka timeout | `abandon(idem)` → `503` |
| Dispatcher | Poll-loop exception | Catch-log-continue; never let the loop die; use `DefaultErrorHandler` + `DeadLetterPublishingRecoverer` for poison pills |
| Dispatcher | DB write fails | Don't fail the delivery; push attempt to an in-memory bounded queue / dedicated topic and retry persist |
| Sender | Any exception | Always map to `DeliveryOutcome` — a `Throwable` never escapes the VT |
| All | Resource release | `try/finally` for semaphores; tested by fault injection |

---

## 13. Testing strategy (design for testability)

| Level | What | Tool |
|-------|------|------|
| Unit (ms) | `ErrorClassifier`, `RetryPolicy`, `HmacSigner`, `OffsetTracker`, breaker policy, `SsrfGuard` | JUnit5, no Spring |
| Component | Lua scripts (rate limit, breaker) vs real Redis | Testcontainers Redis |
| Integration | Ingest → Kafka → dispatch → mock endpoint | Testcontainers Kafka + Postgres, WireMock/MockWebServer |
| Concurrency | `OffsetTracker` and semaphores under N threads; rate limiter with 1000 parallel calls asserts ≤ limit | `ExecutorService` + `CountDownLatch`, jcstress-style |
| Resilience | Kill dispatcher mid-load → 0 loss; subscriber returns 500/timeout/slow | Toxiproxy / WireMock fault injection |
| Load | 2k/s sustained; VT vs platform threads | k6 |

Inject `Clock` (port) everywhere time matters (retry, rate limit, breaker) so tests don't sleep.

---

## 14. Worked example (prove it end to end)

Tenant A (limit 3/min). Endpoint E1 returns 503 twice then 200.

1. t=0 three `POST /events` → 202,202,202; fourth → **429, Retry-After≈60s** (script returned `{0,0,59800}`).
2. Event 1 → `webhook-events` key=E1. Dispatcher VT: sem acquired, breaker CLOSED, send → 503 → `Retryable` → `RetryPolicy.next(1)` = `retry-5s`, notBefore = t+5s±jitter; attempt row #1 `FAILED(503)`; offset marked done.
3. t≈5s `retry-5s` consumer → attempt 2 → 503 → `retry-1m`.
4. t≈65s → attempt 3 → 200 → `DELIVERED`; attempt row #3 `SUCCESS`; metrics `delivered++`; SSE pushes update.
5. Crash test: kill dispatcher after step 2 before offset commit → another consumer re-reads → duplicate attempt row upsert ignored → delivery proceeds. **No loss, one extra HTTP call** (hence receivers dedupe).

---

## 15. Build order mapped to the roadmap

| Week | LLD slice to implement | First tests to write |
|------|------------------------|----------------------|
| 1 | `domain` ports, `ApiKeyAuthFilter`, `RedisSlidingWindowLimiter` + Lua, `RedisIdempotencyStore`, `EventController` | Lua limiter concurrency test, idempotency NX test |
| 2 | `KafkaEventPublisher`, `DispatcherListener`, `JdkWebhookSender`, `HmacSigner`, `OffsetTracker`, persistence | Signer vectors, OffsetTracker out-of-order test |
| 3 | `RetryPolicy`, retry-tier listeners, DLQ, `RedisBreakerStore` Lua, `ReplayService`, `SsrfGuard` | Classifier table test, breaker half-open single-probe test |
| 4 | `MetricsRegistry`, `SseBroadcaster`, React UI, k6 | Chaos run: kill worker mid-load |

---

## 16. Pattern ↔ reason cheat-sheet (for review/interview)

| Where | Pattern | Force that justified it |
|-------|---------|-------------------------|
| `RateLimiter` impls | Strategy | Algorithms vary by tenant size |
| `ResilientRateLimiter`, `Signing/MetricsWebhookSender` | Decorator | Cross-cutting behaviour w/o editing core |
| Redis/Kafka/HTTP behind ports | Adapter / Hexagonal | Testability + replaceability |
| Circuit breaker | State | Behaviour & transitions depend on state |
| `DeliveryOutcome` | Sealed types / ADT | Exhaustive `switch`, no stringly-typed codes |
| `SseBroadcaster`, metrics | Observer | Many sinks of the same events |
| `DeliveryMessage` | Immutable value object / DTO with version | Wire compatibility |
| Endpoint cache | Cache-aside | Hot-path latency |
| `Clock` port | Dependency Inversion | Deterministic time in tests |
