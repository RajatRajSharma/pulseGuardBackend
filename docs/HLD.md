# PulseGuard — High-Level Design (HLD)

> **HLD answers: "What are the big boxes, what do they talk to, and why these choices?"**
> It is about *components, data flow, storage choices, scaling, and trade-offs*.
> It is NOT about classes, method names, or Lua script details — that is the [LLD](./LLD.md).
> Learning notes that apply beyond this project live in [growth_of_SeniorSD.md](./growth_of_SeniorSD.md).

---

## 0. How to approach this (the interview / real-work order)

Do these in order. Say each step out loud in an interview. At work, each step is a section of the design doc.

| # | Step | Why it comes here | Time (45 min interview) |
|---|------|-------------------|-------------------------|
| 1 | **Clarify the problem** (who, what, scale, what is out of scope) | A wrong assumption here invalidates everything below | 3 min |
| 2 | **Functional requirements** | Defines *what* the system does | 3 min |
| 3 | **Non-functional requirements** (NFRs) | These — not the features — decide the architecture | 4 min |
| 4 | **Capacity estimation** (QPS, storage, concurrency) | Tells you if you need Kafka or a simple DB table | 4 min |
| 5 | **Core entities + API** | The contract; forces you to name things | 4 min |
| 6 | **High-level diagram** (happy path first) | One picture everyone can point at | 8 min |
| 7 | **Deep dives** (2–3 hardest parts) | Where seniority shows | 12 min |
| 8 | **Failure modes + trade-offs** | "What breaks at 3 a.m.?" | 5 min |
| 9 | **Evolution** (what changes at 10× scale) | Shows you know the design's limits | 2 min |

**Golden rule:** *NFRs drive architecture.* "Don't lose events" gives you a durable queue. "Slow customer servers must not hurt others" gives you isolation / bulkheads. If you cannot point to the requirement that justifies a box in your diagram, delete the box.

---

## 1. Problem statement

Companies need to notify *their customers' servers* about events (`payment.succeeded`). Customer servers are slow, down, or rate-limited. PulseGuard sits in the middle: producers send events once, PulseGuard guarantees delivery (as best it can), protects itself from abuse, and shows the operator what happened.

**Actors**

| Actor | Who | Wants |
|-------|-----|-------|
| Producer | Tenant's backend app | Fire-and-forget event submission, fast ack |
| Subscriber endpoint | Tenant's customer server (the webhook URL) | Signed, verifiable, not-flooded deliveries |
| Operator / Developer | Human using the dashboard | See failures, replay, configure endpoints |

---

## 2. Requirements

### 2.1 Functional requirements (FR)

| ID | Requirement |
|----|-------------|
| FR1 | Tenant can register / manage **endpoints** (URL, subscribed event types, signing secret) |
| FR2 | Producer can **ingest an event** via `POST /api/v1/events` authenticated with an API key |
| FR3 | Ingestion is **idempotent** via `Idempotency-Key` header |
| FR4 | Ingestion is **rate limited per tenant** (sliding window); excess gets `429` + `Retry-After` |
| FR5 | System **delivers** each event to every matching endpoint via HTTP POST |
| FR6 | Every delivery is **signed** (HMAC-SHA256) with timestamp |
| FR7 | Failed deliveries are **retried with exponential backoff**; exhausted ones go to a **DLQ** |
| FR8 | A persistently failing endpoint is **circuit-broken** (paused) and auto-probed |
| FR9 | Operator can view **delivery attempts** (status, latency, response) and **replay** DLQ events |
| FR10 | Dashboard shows **live metrics** (throughput, failure rate, latency percentiles, queue lag) |

### 2.2 Non-functional requirements (NFR)

Always write NFRs as **measurable** numbers. "Fast" is not a requirement; "p99 < 20 ms" is.

| ID | Quality | Target | Architectural consequence |
|----|---------|--------|---------------------------|
| NFR1 | **Throughput** | 2,000 events/s sustained, 6,000/s burst | Async ingestion, partitioned log |
| NFR2 | **Ingestion latency** | p99 < 20 ms (excl. network) | Ack after durable enqueue only; no outbound HTTP in the request path |
| NFR3 | **Durability** | Zero accepted-event loss | Kafka `acks=all`, replication 3, `min.insync.replicas=2` |
| NFR4 | **Delivery semantics** | **At-least-once** (duplicates possible, loss not) | Manual offset commit; document that receivers must dedupe by `event_id` |
| NFR5 | **Availability** | 99.9% ingestion | Stateless gateway ×N behind LB; Redis & Kafka HA |
| NFR6 | **Isolation (noisy neighbour)** | One slow/dead endpoint must not delay others | Per-endpoint concurrency cap (bulkhead), non-blocking retry topics, circuit breaker |
| NFR7 | **Ordering** | Best-effort per endpoint (see trade-off T3) | Partition key = `endpoint_id` |
| NFR8 | **Security** | Tenant isolation, signed payloads, no SSRF | Hashed API keys, HMAC + timestamp, URL allow/deny-listing |
| NFR9 | **Observability** | Every event traceable end-to-end | `event_id` / `trace_id` everywhere, metrics, structured logs |
| NFR10 | **Scalability** | Horizontal scaling of both gateway and workers | Stateless services; state only in Kafka / Redis / Postgres |
| NFR11 | **Retention** | Delivery logs 7 days hot, then drop | Time-partitioned tables |

### 2.3 Out of scope (say this explicitly — it is a senior move)

Exactly-once delivery to third-party HTTP (impossible), multi-region active-active, payload transformation, billing, UI for event schema management.

### 2.4 Assumptions

~1.2 endpoints per event (fan-out), avg payload 2 KB, avg subscriber latency 300 ms, 5 s hard timeout, 5% of endpoints are "bad" at any time.

---

## 3. Capacity estimation (back-of-envelope)

| Quantity | Calculation | Result |
|----------|-------------|--------|
| Ingest QPS | given | 2,000/s avg, 6,000/s peak (3×) |
| Events / day | 2,000 × 86,400 | **≈ 173 M** |
| Deliveries / s | 2,000 × 1.2 fan-out × 1.1 (retries) | **≈ 2,650/s** |
| Ingress bandwidth | 2,000 × 2 KB | 4 MB/s (trivial) |
| Kafka storage (3-day retention, RF=3) | 4 MB/s × 86,400 × 3 × 3 | ≈ 3.1 TB across cluster |
| **Concurrent in-flight HTTP** (Little's law: L = λ·W) | 2,650 × 0.3 s | **≈ 800 typical** |
| Worst case with timeouts | 2,650 × 5 s | **≈ 13,000** |
| Postgres attempt rows | 2,650/s × 86,400 | ≈ 229 M rows/day × ~300 B ≈ **70 GB/day** |

**Conclusions that shape the design**

1. **The bottleneck is not Kafka or ingestion — it is waiting on slow HTTP.** 13,000 concurrent blocked calls × 1 MB platform-thread stack ≈ 13 GB; Virtual Threads make this cheap. *This is the real justification for Java 21 VTs.*
2. **70 GB/day in Postgres is a lot.** Therefore: time-partition `delivery_attempt`, drop partitions after 7 days, store the payload **once** (not per attempt), and consider logging only non-2xx attempts in full + sampled 2xx.
3. 2,000 QPS is modest for Kafka (one broker does 100k+/s). Kafka is chosen for **durability + decoupling + replay**, not raw speed. Be honest about this in an interview.

---

## 4. Core entities (conceptual)

```mermaid
erDiagram
    TENANT ||--o{ API_KEY : owns
    TENANT ||--o{ ENDPOINT : registers
    TENANT ||--o{ EVENT : produces
    ENDPOINT ||--o{ DELIVERY : receives
    EVENT ||--o{ DELIVERY : "fans out to"
    DELIVERY ||--o{ DELIVERY_ATTEMPT : "tried as"
    TENANT { uuid id  string name  int rate_limit_per_min }
    API_KEY { uuid id  string key_hash  string prefix  bool active }
    ENDPOINT { uuid id  string url  string secret_enc  string[] event_types  string state }
    EVENT { uuid id  string type  jsonb payload  string idempotency_key }
    DELIVERY { uuid id  string status  int attempt_count  timestamp next_retry_at }
    DELIVERY_ATTEMPT { uuid id  int http_status  int latency_ms  string error }
```

Why **Event → Delivery → Attempt** (three levels)? One event fans out to N endpoints, and each delivery has many attempts. Collapsing them is the classic mistake — you can't answer "which endpoint failed for this event on which try".

---

## 5. API surface (high level; full contracts in LLD)

| Plane | Endpoint | Purpose |
|-------|----------|---------|
| **Data plane** (hot path) | `POST /api/v1/events` | Ingest event → `202 Accepted` |
| Control plane | `POST/GET/PATCH/DELETE /api/v1/endpoints` | Manage subscriber endpoints |
| Control plane | `GET /api/v1/deliveries?status=&endpoint=` | Inspect deliveries & attempts |
| Control plane | `POST /api/v1/deliveries/{id}/replay` | Manual replay |
| Control plane | `GET /api/v1/stream/metrics` (SSE) | Live dashboard feed |

> **Data plane vs control plane** is a core HLD idea: the data plane (ingest + deliver) is hot, latency-critical and must stay up. The control plane (CRUD, dashboard) is low-volume. Keep them separable so a dashboard bug can never take down ingestion.

---

## 6. Overall architecture (the one diagram to draw first)

```mermaid
flowchart LR
    subgraph Clients
        P[Producer App]
        UI[React Dashboard]
    end

    subgraph Edge["Gateway tier (stateless, N instances)"]
        LB[Load Balancer]
        GW[Ingestion Gateway<br/>Spring Boot]
        CP[Control-Plane API<br/>Spring Boot]
    end

    subgraph State
        R[(Redis<br/>rate limit · idempotency<br/>circuit state)]
        K[[Kafka<br/>webhook-events<br/>retry-5s / 1m / 10m<br/>webhook-dlq]]
        PG[(PostgreSQL<br/>tenants · endpoints<br/>deliveries · attempts)]
    end

    subgraph Workers["Dispatcher tier (stateless, N instances)"]
        D[Dispatcher<br/>Virtual Threads<br/>+ per-endpoint bulkhead]
    end

    SUB[Subscriber Endpoints<br/>third-party servers]

    P -->|POST /events<br/>API-Key + Idempotency-Key| LB --> GW
    GW -->|1 auth| PG
    GW -->|2 rate limit + idempotency| R
    GW -->|3 publish acks=all| K
    GW -.->|202 Accepted| P

    K -->|consume| D
    D -->|breaker check| R
    D -->|HMAC-signed POST| SUB
    D -->|record attempt| PG
    D -->|on failure| K
    K -->|exhausted| DLQ[(DLQ topic)]

    UI -->|REST| CP --> PG
    CP -->|replay → publish| K
    D -->|metrics| CP
    CP ==>|SSE| UI
```

**Reading it:** the producer's request ends at the `202` after step 3. Everything right of Kafka is asynchronous. That single decision (ack-after-enqueue) is what buys NFR2.

---

## 7. Component deep dives (each: purpose → options → decision → why → diagram)

### 7.1 Ingestion Gateway

**Responsibility:** authenticate, throttle, dedupe, durably enqueue, ack. Nothing else.

```mermaid
sequenceDiagram
    participant P as Producer
    participant G as Gateway
    participant DB as Postgres
    participant R as Redis
    participant K as Kafka
    P->>G: POST /events (API-Key, Idempotency-Key)
    G->>G: validate payload size & schema
    G->>R: GET apikey cache (miss → DB lookup, hash compare)
    G->>R: EVAL rate_limit.lua(tenant)
    alt over limit
        G-->>P: 429 + Retry-After
    end
    G->>R: SET idem:{tenant}:{key} NX EX 24h
    alt key exists
        G-->>P: 200/202 with ORIGINAL event_id (replay of response)
    end
    G->>K: send(key=endpoint_id, value=event) acks=all
    alt publish fails
        G->>R: DEL idem key (so client retry works)
        G-->>P: 503
    end
    G-->>P: 202 {event_id}
```

**Decision:** rate-limit *before* idempotency, publish *after* both. Why: a throttled request should cost the least; a duplicate should not consume a Kafka write. If publish fails, we **must roll back the idempotency key** or the client's retry would be falsely treated as a duplicate and the event lost. (Interview gold — see T6.)

### 7.2 Rate limiter

| Option | Pros | Cons | Verdict |
|--------|------|------|---------|
| Fixed window counter | Trivial, O(1) | 2× burst at window boundary | ❌ |
| Sliding window **log** (Redis ZSET) | Exact | O(n) memory per key | ✅ for per-tenant, low limits |
| Sliding window **counter** (weighted 2 buckets) | O(1), ~99% accurate | Approximate | ✅ if limits are huge |
| Token bucket | Allows bursts by design | Burst semantic differs from "N per window" | alt. |
| In-memory (Guava/Bucket4j local) | No network hop | Not shared across N gateways | ❌ breaks with >1 instance |

**Decision:** Redis + Lua. **Why Lua:** check-then-increment must be atomic across N gateway instances; Redis runs a script single-threaded so no race, one round trip. **Why Redis, not Postgres:** sub-ms latency at 2k+ QPS; rate-limit state is ephemeral.
**Failure policy (must decide!):** if Redis is down → *fail open* (accept, log) or *fail closed* (reject)? For a SaaS ingest we **fail open with a local fallback limiter** — losing a customer's event is worse than briefly over-admitting.

```mermaid
flowchart LR
    A[Request] --> B{Redis reachable?}
    B -- yes --> C[Lua: trim old, count, add]
    C --> D{count < limit?}
    D -- yes --> E[Allow]
    D -- no --> F[429 Retry-After]
    B -- no --> G[Local in-memory limiter<br/>fail-open policy]
    G --> E
```

### 7.3 Idempotency

Problem: client times out, retries, event processed twice. Solution: `SET key NX EX ttl` in Redis keyed by `(tenant, Idempotency-Key)`; store the resulting `event_id` so the duplicate gets the same response. Two-state value (`IN_PROGRESS` → `DONE:event_id`) handles two concurrent identical requests. **Trade-off:** Redis TTL (24h) is a window, not a guarantee; for hard guarantees add a unique index `(tenant_id, idempotency_key)` in Postgres as the backstop.

### 7.4 Message broker (Kafka)

**Why Kafka and not RabbitMQ/SQS/DB-as-queue?**

| Need | Kafka | RabbitMQ | SQS | Postgres `SKIP LOCKED` |
|------|-------|----------|-----|------------------------|
| Durable, replayable log | ✅ native | ⚠️ (streams plugin) | ❌ | ✅ |
| Horizontal scale by key | ✅ partitions | ⚠️ | ✅ | ❌ contention |
| Per-key ordering | ✅ | ⚠️ | ⚠️ FIFO limited | ✅ |
| Operational weight | ❌ heavy | medium | ✅ none (managed) | ✅ none |
| Delayed delivery | ❌ (needs retry topics) | ✅ | ✅ | ✅ |

> **Honest take:** at 2k/s, Postgres-as-queue or SQS would work. Kafka is chosen because the project's goal is replay + ordering + a resume-worthy stream pipeline. In a real company with a small team, *start with the simplest thing that meets NFRs*. State this in interviews — it shows judgement.

**Topic layout**

| Topic | Key | Partitions | Purpose |
|-------|-----|-----------|---------|
| `webhook-events` | `endpoint_id` | 24 | main work |
| `webhook-retry-5s` / `-1m` / `-10m` | `endpoint_id` | 12 each | tiered delays |
| `webhook-dlq` | `endpoint_id` | 6 | exhausted |

**Partition key = `endpoint_id`, not `tenant_id`.** A big tenant would create a hot partition and serialise all its endpoints; per-endpoint keying spreads load while still ordering per subscriber.

### 7.5 Dispatcher (the interesting part)

```mermaid
flowchart TB
    K[Kafka consumer<br/>poll loop - 1 platform thread] --> Q[Hand-off]
    Q --> VT1[Virtual thread]
    Q --> VT2[Virtual thread]
    Q --> VTn[Virtual thread ...]
    VT1 --> SEM{Per-endpoint<br/>Semaphore}
    VT2 --> SEM
    VTn --> SEM
    SEM --> CB{Circuit<br/>closed?}
    CB -- yes --> HTTP[Signed HTTP POST<br/>5s timeout]
    CB -- open --> RT[Publish to retry topic]
    HTTP -- 2xx --> OK[Record success]
    HTTP -- 4xx non-retryable --> DLQ[DLQ]
    HTTP -- 5xx / timeout / 429 --> RT
    OK --> OFF[Offset tracker<br/>commit contiguous watermark]
    RT --> OFF
    DLQ --> OFF
```

Key ideas (details in LLD §7):
- **Virtual threads** make "one blocked thread per in-flight call" cheap → simple blocking code, massive concurrency.
- **VTs remove the thread limit, so something else must limit concurrency** — otherwise you DDoS the customer. Hence a per-endpoint `Semaphore` (bulkhead) and a global cap.
- **Offsets must be committed only after the outcome is durable** (success logged *or* safely written to retry/DLQ topic). Because VTs finish out of order, commit only the highest *contiguous* completed offset per partition.

### 7.6 Retry & DLQ

| Approach | Problem |
|----------|---------|
| `Thread.sleep` in consumer | Blocks the partition → head-of-line blocking; one dead endpoint stalls everyone |
| In-DB scheduler (poll `next_retry_at`) | Works, extra polling load; fine for low scale |
| **Tiered retry topics** ✅ | Non-blocking; each tier consumer pauses the partition until `now ≥ ts + delay` |

Schedule: 5 s → 1 min → 10 min → (optionally 1 h) → DLQ. Add **jitter ±20%** to avoid retry stampedes when a customer comes back up.
**Classify errors:** `5xx`, timeout, connection refused, `429` → retry (honour `Retry-After`). `4xx` (400/401/404/410) → mostly **non-retryable**, straight to DLQ (a 410 should also auto-disable the endpoint).

```mermaid
stateDiagram-v2
    [*] --> PENDING
    PENDING --> DELIVERED: 2xx
    PENDING --> RETRY_5s: fail (attempt 1)
    RETRY_5s --> DELIVERED: 2xx
    RETRY_5s --> RETRY_1m: fail
    RETRY_1m --> DELIVERED: 2xx
    RETRY_1m --> RETRY_10m: fail
    RETRY_10m --> DELIVERED: 2xx
    RETRY_10m --> DLQ: fail (exhausted)
    PENDING --> DLQ: non-retryable 4xx
    DLQ --> PENDING: manual replay
    DELIVERED --> [*]
```

### 7.7 Circuit breaker

Per-endpoint, **state shared across all workers** → store in Redis (a per-JVM Resilience4j breaker would let each of N workers hammer a dead endpoint N times before tripping). States: `CLOSED → OPEN` (10 consecutive failures) `→ HALF_OPEN` (after cool-down, allow 1 probe) `→ CLOSED`.
Open-circuit events are **not dropped** — they go to a retry tier so no loss occurs while paused.

### 7.8 Storage

| Data | Store | Why |
|------|-------|-----|
| Tenants, endpoints, API keys | PostgreSQL | Relational, low volume, needs transactions |
| Delivery / attempt log | PostgreSQL, **range-partitioned by day** | Queryable by dashboard; drop old partitions cheaply |
| Rate-limit, idempotency, breaker state | Redis | Ephemeral, ultra-low latency, TTL native |
| In-flight events | Kafka | Durable, ordered, replayable |

**The dual-write problem:** "write to DB *and* publish to Kafka" is not atomic. In this design the *only* mandatory write on the hot path is Kafka (DB writes happen in the worker, async), which sidesteps it. If we later need a DB row at ingest time, use the **Transactional Outbox** pattern (write event + outbox row in one TX, a relay publishes to Kafka).

### 7.9 Observability / Control plane

```mermaid
flowchart LR
    D[Dispatchers] -->|LongAdder counters<br/>per-endpoint histograms| M[Metrics Aggregator]
    M -->|1 s snapshot| B[SSE Broadcaster]
    B -->|text/event-stream| UI[React]
    M --> PROM[Prometheus /actuator]
    PROM --> G[Grafana / alerts]
```

SSE over WebSocket: the feed is one-directional server→client; SSE is simpler, auto-reconnects, works through proxies. Use WebSocket only if the UI must send frequent messages back.
Key SLIs: ingest p99, delivery success %, **delivery lag** (now − event.created_at), retry-topic depth, DLQ size, breaker-open count.

### 7.10 Security

| Threat | Mitigation |
|--------|-----------|
| Stolen DB leaks API keys | Store only a **hash** (SHA-256 of high-entropy key) + visible prefix |
| Subscriber spoofing / tampering | `X-PulseGuard-Signature: t=<ts>,v1=<hmac(ts + "." + body)>` |
| **Replay attack** | Timestamp is part of signed string; receiver rejects if older than ±5 min |
| **SSRF** (tenant registers `http://169.254.169.254/`) | Resolve DNS at send time, block private/link-local/loopback ranges, https-only in prod, no redirects |
| Cross-tenant data access | Every query scoped by `tenant_id` derived from the API key, never from the request body |
| Signing secret storage | Must be *recoverable* (we need it to sign) → encrypt at rest (AES-GCM, key in KMS/env), unlike API keys which are hashed |
| Payload bomb | Max body size (e.g. 256 KB), JSON depth limit |

---

## 8. End-to-end sequence (happy + failure)

```mermaid
sequenceDiagram
    participant P as Producer
    participant G as Gateway
    participant K as Kafka
    participant D as Dispatcher
    participant S as Subscriber
    participant PG as Postgres
    P->>G: POST /events
    G->>K: publish (acks=all)
    G-->>P: 202
    K->>D: poll
    D->>S: POST (signed)
    S-->>D: 503
    D->>K: publish retry-5s
    D->>PG: attempt#1 FAILED
    Note over K,D: ...5 seconds later...
    K->>D: poll retry-5s
    D->>S: POST (signed)
    S-->>D: 200
    D->>PG: attempt#2 SUCCESS
    D->>K: commit offset
```

---

## 9. Scaling & deployment

```mermaid
flowchart TB
    subgraph K8s / Docker Compose
        GW1[Gateway x N] --- GW2[...]
        D1[Dispatcher x M] --- D2[...]
        CP[Control-plane x 2]
    end
    GW1 --> KC[(Kafka 3 brokers KRaft)]
    D1 --> KC
    GW1 --> RC[(Redis primary + replica / Sentinel)]
    D1 --> PGC[(Postgres primary + replica)]
```

| Layer | Scale how | Limit |
|-------|-----------|-------|
| Gateway | Add instances (stateless) | Redis QPS |
| Dispatcher | Add instances up to **#partitions** (consumer-group rule) | Partition count — over-provision early (changing it later breaks key→partition mapping) |
| Kafka | Add brokers / partitions | Rebalance cost |
| Redis | Cluster by hash-tag `{tenant}` (Lua needs all keys in one slot) | |
| Postgres | Partition + read replica for dashboard | Write volume (see §3) |

Autoscale dispatchers on **consumer lag**, not CPU — they are I/O bound, CPU stays low.

---

## 10. Failure modes (what breaks, what happens)

| Failure | Impact | Mitigation |
|---------|--------|-----------|
| Dispatcher killed mid-delivery | Offset uncommitted → redelivered by another consumer | At-least-once; receivers dedupe on `event_id` |
| Kafka broker down | Ingest fails for affected partitions | RF=3, ISR=2; gateway returns 503 (client retries with same Idempotency-Key) |
| Redis down | No rate limit / idempotency / shared breaker | Fail-open + local limiter; idempotency falls back to PG unique index |
| Postgres down | Dashboard & audit writes fail; **delivery continues** | Buffer attempts in a local queue/Kafka topic and flush later |
| Subscriber slow | Threads/connections tied up | 5 s timeout, per-endpoint bulkhead, breaker |
| Poison message (unparseable) | Consumer crash-loop | Catch → straight to DLQ (never retry deserialisation errors) |
| Retry storm after outage | Thundering herd on recovered customer | Jitter + per-endpoint concurrency cap |
| Hot tenant | Starves others | Per-tenant rate limit + per-endpoint partitioning |

---

## 11. Key trade-offs (the "why" ledger — add to this whenever you decide something)

| # | Decision | Chosen | Alternative | Why | Cost we accept |
|---|----------|--------|-------------|-----|----------------|
| T1 | Ack point | After Kafka write | After delivery | NFR2 latency | Caller doesn't know delivery result |
| T2 | Delivery semantics | At-least-once | Exactly-once | Impossible over HTTP | Duplicates; receivers must dedupe |
| T3 | Ordering vs retries | Best-effort order | Strict order | Non-blocking retries are needed for isolation (NFR6); a retried event arrives after later ones | Document it; offer `sequence` header |
| T4 | Partition key | `endpoint_id` | `tenant_id` | Avoid hot partitions | Cross-endpoint order not guaranteed |
| T5 | Retry mechanism | Retry topics | Sleep / DB scheduler | No head-of-line blocking | More topics to operate |
| T6 | Idempotency vs durability | Roll back key if publish fails | Keep key | Prevent silent event loss | One extra Redis call on failure path |
| T7 | Breaker state | Redis (shared) | Per-JVM Resilience4j | N workers shouldn't each probe | Redis dependency |
| T8 | Rate limiter failure | Fail-open | Fail-closed | Don't lose customer events | Briefly over-admit |
| T9 | Live feed | SSE | WebSocket | One-way, simpler | Browser 6-connection limit on HTTP/1.1 |

> ⚠️ **T3 is a real contradiction in the original blueprint** (it promises "ordered delivery per subscriber" *and* non-blocking retry topics). You can't have both. Choose, and document it.

---

## 12. Corrections / sharpening of the original blueprint

(You asked me to correct you — here is the honest list. Details also feed [growth_of_SeniorSD.md](./growth_of_SeniorSD.md).)

1. **"Zero message loss" + "99.99% delivery reliability"** — be precise. Accepted events are *never lost* (durability). Delivery is *at-least-once* and depends on the customer's server; you cannot promise 99.99% delivery to someone else's server. Say: "zero loss of accepted events; at-least-once delivery."
2. **Ordering vs retry topics** — contradictory, see T3.
3. **Partition by `tenant_id` or `endpoint_id`** — pick `endpoint_id`, see T4.
4. **Resilience4j circuit breaker** — in-memory per JVM; not shared across workers. Use Redis state or accept per-instance behaviour consciously (T7).
5. **Missing: SSRF protection** — the single most important webhook-platform security issue; absent from the blueprint.
6. **Missing: replay protection** — signature must cover a timestamp.
7. **Missing: offset-commit design with virtual threads** — out-of-order completion makes naive per-record commit unsafe (LLD §7.3).
8. **"2,000 req/s" is modest** — don't oversell Kafka; the engineering story is *I/O concurrency + reliability*, not raw QPS.
9. **Missing: data-volume math** — 70 GB/day of attempt logs is a design constraint (§3).
10. **Repo state:** `pom.xml` currently lacks Redis, Security, Validation, Actuator, Flyway, and Testcontainers dependencies; add them as the roadmap needs them. Enable VTs with `spring.threads.virtual.enabled=true`.

---

## 13. Evolution — "what if 10× / 100×?"

| Growth | Change |
|--------|--------|
| 10× (20k/s) | More partitions, Redis Cluster, Postgres → store only failures + sampled success, ship logs to ClickHouse/S3 |
| Multi-region | Regional ingest + regional Kafka; endpoint→region affinity; MirrorMaker for DLQ |
| Large payloads | Store in object storage, put a pointer in Kafka (claim-check pattern) |
| Per-customer SLAs | Priority topics / weighted fair queuing |
| Schema/transform needs | Add a transform stage between ingest and dispatch |

---

## 14. 60-second verbal summary (practise this)

> "PulseGuard is a webhook delivery platform. Producers POST events to a stateless gateway that authenticates, rate-limits with a Redis-Lua sliding window, dedupes via idempotency keys, durably publishes to Kafka with `acks=all`, and returns 202 — so ingestion latency is independent of customer servers. Dispatcher workers consume partitioned by endpoint, use Java 21 virtual threads for massive outbound concurrency bounded by a per-endpoint bulkhead, sign with HMAC plus timestamp, and on failure route through tiered retry topics with jitter into a DLQ. A shared Redis circuit breaker protects dead endpoints. Delivery is at-least-once, so receivers dedupe on event ID. Postgres holds config and time-partitioned attempt logs; SSE feeds a React dashboard with live metrics and one-click replay."
