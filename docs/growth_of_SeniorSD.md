# Growth of a Senior Software Developer — living notes

> This is the **general-learning** file: how to *think*, not what PulseGuard does.
> Project-specific designs live in [HLD.md](./HLD.md) and [LLD.md](./LLD.md).
> Add to this file continuously. Section 12 (Learning Log) is append-only.

---

## 1. What "senior" actually means

| Junior | Mid | Senior |
|--------|-----|--------|
| Implements the ticket | Implements the feature well | **Questions the ticket**, finds the real problem |
| "It works on my machine" | Writes tests | Knows **how it fails** in prod and designs for it |
| Picks the familiar tool | Picks the popular tool | Picks the **simplest tool that meets the NFRs** and can say why |
| Answers "how" | Answers "how" and "what" | Answers **"why", "what if", and "what does it cost"** |
| Optimises code | Optimises queries | Optimises **the decision** (often by deleting scope) |

Senior is mostly **judgement under uncertainty + communication**, not more syntax.

---

## 2. When a new product lands on my desk — thinking from scratch

### 2.1 The 10-question opener (ask before drawing anything)

1. **Who** are the users/actors? Who pays? Who gets paged?
2. **What problem** exactly, and what happens if we don't solve it?
3. **What is the smallest version** that delivers value? (MVP vs. dream)
4. **Scale now and in 12 months?** Users, QPS, data size, growth. (Get numbers; if none, *assume and say so*.)
5. **What must never happen?** (lose money, lose data, leak data, double-charge) → these are your hard NFRs.
6. **What can be slow/stale/approximate?** → these are where you can cheat.
7. **What do we already have?** Existing services, team skills, cloud, budget, compliance.
8. **What are the dependencies we don't control?** (third-party APIs, customers' servers) → they will fail.
9. **How will we know it works?** Metrics, SLOs, how we'd debug at 3 a.m.
10. **What is out of scope?** Write it down.

### 2.2 The pipeline from idea to code

```mermaid
flowchart TD
    A[Problem & users] --> B[Functional requirements]
    A --> C[Non-functional requirements<br/>measurable numbers]
    B --> D[Capacity estimate]
    C --> D
    D --> E[Core entities & API contracts]
    E --> F[HLD: components & data flow]
    F --> G[Deep dive risky parts<br/>prototype / spike]
    G --> H[Trade-off ledger / ADRs]
    H --> I[LLD per component]
    I --> J[Test strategy & observability]
    J --> K[Thin vertical slice in prod-like env]
    K --> L[Iterate / harden / scale]
```

**Key insight:** build a *walking skeleton* (thinnest end-to-end slice: HTTP in → Kafka → worker → HTTP out) **before** polishing any one box. Integration risk is the biggest risk.

### 2.3 Requirement → architecture mapping (the "why" generator)

| If the requirement says… | Think… |
|--------------------------|--------|
| "Never lose data" | Durable log, replication, ack-after-persist, backups, idempotent consumers |
| "Fast response while work is slow" | Async: ack + queue, status endpoint/webhook |
| "Spiky traffic" | Queue as a buffer, autoscale on lag, rate limit |
| "A slow dependency exists" | Timeouts, bulkheads, circuit breakers, retries w/ backoff + jitter |
| "Many tenants" | Tenant isolation, per-tenant quotas, noisy-neighbour defence, row-level scoping |
| "Must be auditable" | Append-only logs, who/what/when, immutable events |
| "Global users" | CDN, regional reads, data residency, eventual consistency |
| "Read-heavy" | Cache, replicas, denormalise |
| "Write-heavy" | Partition/shard, batch, append-only, queue |
| "Needs order" | Partition key, single writer per key, sequence numbers |
| "Needs exactly-once" | You actually need **idempotency + at-least-once** |
| "Real-time UI" | SSE / WebSocket, backpressure, drop slow consumers |

### 2.4 Estimation cheat-sheet

- 1 day ≈ 86,400 s ≈ **10⁵ s**. 1 M req/day ≈ 12 QPS. 100 M/day ≈ 1.2k QPS.
- **Little's Law:** `concurrency = arrival rate × latency`. (2,650/s × 0.3 s ≈ 800 in-flight.) This single formula sizes thread pools, DB connections, and semaphores.
- Peak ≈ 2–3× average (more for consumer apps).
- Latency numbers: memory ~100 ns, SSD ~100 µs, same-DC network ~0.5 ms, cross-region ~100 ms. A Redis hop ≈ 0.3–1 ms.
- Storage = rows × bytes × retention × replication. Always compute it; surprises live here (PulseGuard: 70 GB/day).

### 2.5 Decision records (ADR) — write the "why" while it's fresh

```
Title:     Partition Kafka by endpoint_id
Status:    Accepted (2026-11-14)
Context:   Need per-subscriber order without hot partitions
Options:   tenant_id | endpoint_id | random
Decision:  endpoint_id
Because:   spreads big tenants; ordering unit == failure-isolation unit
Cost:      no cross-endpoint ordering; partition count hard to change later
Revisit if: single endpoint exceeds one partition's throughput
```

---

## 3. HLD vs LLD (quick recall)

| | HLD | LLD |
|-|-----|-----|
| Unit of thought | Service / datastore / queue | Class / method / table / algorithm |
| Main driver | NFRs & scale | Correctness, extensibility, testability |
| Diagram | Architecture, deployment, sequence across services | Class, state, object sequence, ER with columns |
| Typical question | "Design WhatsApp" | "Design a parking lot / rate limiter class" |
| Failure if skipped | Wrong technology/scale | Spaghetti, concurrency bugs, untestable code |

They are a **zoom lens**, not two jobs: HLD decisions create the constraints LLD must obey; LLD discoveries (e.g., "offset commit with VTs is hard") can force HLD changes.

---

## 4. Interview playbooks

### 4.1 HLD interview (45 min)
Clarify (3) → FR (3) → NFR with numbers (4) → estimates (4) → entities/API (4) → diagram (8) → deep dive 2–3 areas (12) → failures & trade-offs (5) → scale-up (2).
**Behaviours that score:** drive the conversation; state assumptions; justify every component with a requirement; name alternatives you rejected; volunteer failure modes; use numbers; say "it depends — here's what it depends on".

### 4.2 LLD / machine-coding interview
Clarify requirements & edge cases (5) → entities & relationships (5) → interfaces first (5) → class diagram (5) → core code (20) → extend with a new requirement (5) → tests/concurrency talk (5).
**Behaviours that score:** small interfaces, no god class, patterns *with a stated force*, thread-safety called out, extensibility shown by adding a requirement live, naming quality.

### 4.3 Behavioural-in-design
"Tell me about a trade-off you made" → use the T-ledger: **Context → options → decision → what it cost → what I'd do differently.**

### 4.4 Phrases that signal seniority
- "The requirement that drives this is …"
- "I'd start simple with X; the signal to move to Y is …"
- "That's a trade-off: we gain A, we pay B."
- "What happens when this fails?"
- "I'm assuming … — please correct me."
- "That's out of scope for v1; here's how the design leaves room for it."

---

## 5. Distributed-systems fundamentals (the vocabulary you must own)

| Concept | One-liner | Where it bit us (PulseGuard) |
|---------|-----------|------------------------------|
| **At-most / at-least / exactly-once** | Loss vs duplicates vs the impossible dream | Delivery is at-least-once; fix duplicates with idempotent receivers |
| **Idempotency** | Doing it twice = doing it once | `Idempotency-Key`, `event_id` dedupe |
| **Backpressure** | Slow consumers must be able to say "slow down" | Pause Kafka partitions, bound semaphores |
| **Bulkhead** | Compartments so one leak doesn't sink the ship | Per-endpoint concurrency cap |
| **Circuit breaker** | Stop calling something that's failing | Shared Redis state |
| **Retry with backoff + jitter** | Without jitter retries synchronise into a storm | ±20% jitter |
| **Head-of-line blocking** | One slow item blocks the queue behind it | Why `sleep`-retry is bad |
| **Dual-write problem** | Two systems can't be updated atomically | Outbox pattern |
| **CAP / PACELC** | Under partition choose C or A; else latency vs consistency | Rate limiter fail-open = choosing A |
| **Consistent hashing / partitioning** | Spread by key; the key decides hotspots | `endpoint_id` key |
| **Consumer groups / rebalance** | Parallelism ≤ partitions; rebalances cause duplicates | Commit watermark |
| **Thundering herd** | Everyone retries at once | Jitter, cooldown doubling |
| **Little's Law** | L = λW | Sizing in-flight calls |
| **Claim-check** | Put big payload in blob store, message carries pointer | 10× evolution |
| **Outbox / CDC** | Reliable DB→broker publication | If ingest needs a DB row |
| **Saga** | Multi-step workflow with compensations | Not needed here — know when *not* to use |
| **Eventual consistency** | Reads may lag writes | Dashboard shows slightly stale data |
| **SLI / SLO / error budget** | Measure → promise → spend | p99 ingest, delivery lag |

---

## 6. Java / Spring concurrency learnings

- **Virtual threads (Java 21)** make *blocking I/O* cheap; they do **not** speed up CPU work. Use for I/O-bound fan-out. Don't pool them. Beware of **pinning** (`synchronized` + blocking on 21), and `ThreadLocal` abuse (millions of VTs × big thread-locals).
- **VTs remove the natural cap** a thread pool gave you → you must add explicit limits (`Semaphore`). *Cheap threads ≠ unlimited downstream capacity.*
- **`LongAdder` vs `AtomicLong`:** adder wins under write contention; `sum()` isn't a snapshot.
- **`ConcurrentHashMap.computeIfAbsent`** for lazily created per-key objects (semaphores, histograms); keep the function short and side-effect free.
- **KafkaConsumer is not thread-safe.** One thread polls/commits. Workers report completion through thread-safe structures.
- **`Mac`, `MessageDigest`, `SimpleDateFormat` aren't thread-safe;** `HttpClient` is.
- **Immutability + `record`s + sealed interfaces** remove whole bug classes and make `switch` exhaustive.
- **Time:** inject a `Clock`; never call `Instant.now()` deep inside logic you want to test.
- **Spring Boot 3/4:** `spring.threads.virtual.enabled=true` makes Tomcat & `@Async` use VTs. `@ConfigurationProperties` over scattered `@Value`. Prefer constructor injection. `@Transactional` doesn't cover Kafka.
- **Transactions & messaging:** a DB transaction and a Kafka send are different worlds — know your consistency story.

---

## 7. Data & storage learnings

- Pick the store by **access pattern + consistency + volume**, not fashion (relational for config; Redis for ephemeral counters; log for streams).
- **UUIDv4 primary keys on hot tables hurt B-tree locality;** use time-ordered IDs (UUIDv7/ULID).
- **Partition time-series tables; drop partitions, don't `DELETE`.**
- **Index for the query you actually run** (`tenant_id, status, created_at DESC`), and remember every index taxes writes.
- **Cursor (keyset) pagination** beats `OFFSET` at scale.
- **Hash secrets you only verify (API keys); encrypt secrets you must reuse (signing secrets).**
- Redis: use Lua for atomic multi-step logic; always set TTLs; in Cluster all keys of a script must share a slot (`{hash-tag}`).

---

## 8. Reliability & security checklist (run on every design)

**Reliability**
- [ ] Every network call has a **timeout**.
- [ ] Every retry has **backoff + jitter + a max**.
- [ ] Every queue is **bounded** (or you know what happens when it fills).
- [ ] Every dependency has a **failure policy** (fail-open/closed, fallback, degrade).
- [ ] Poison messages go to a **DLQ**, not an infinite loop.
- [ ] Writes are **idempotent**.
- [ ] You know the **blast radius** of one bad tenant/endpoint.
- [ ] There's a **runbook-able** signal (alert) for each failure mode.

**Security**
- [ ] AuthN on every entry; **AuthZ scoped by tenant** on every query (IDOR!).
- [ ] Secrets hashed/encrypted; none in logs.
- [ ] Input size/depth/rate limits.
- [ ] **SSRF** protection wherever the server fetches user-supplied URLs.
- [ ] Signed outbound requests with **timestamp** (replay).
- [ ] Constant-time comparisons for secrets/MACs.
- [ ] Dependency & container scanning.

**Operability**
- [ ] Correlation ID flows through every hop.
- [ ] RED metrics (Rate, Errors, Duration) per component + saturation (lag, pool usage).
- [ ] Health vs readiness probes; graceful shutdown (drain in-flight, commit offsets).
- [ ] Config via env, feature flags for risky paths.
- [ ] Load-tested; failure-injected (kill a node, slow a dependency).

---

## 9. Design-review smells (things I should catch in my own designs)

| Smell | Why it's a problem | Fix |
|-------|--------------------|-----|
| Box with no requirement behind it | Complexity without value | Delete it |
| "Exactly-once" promised | Not achievable end-to-end | At-least-once + idempotency |
| Two requirements that contradict (ordering + non-blocking retries) | Hidden lie in the design | Choose and document |
| Marketing numbers without a measured basis | Credibility loss | Say "measured X under Y conditions" |
| One shared resource everything depends on, no fallback | SPOF | Failure policy / degrade mode |
| Unbounded anything (queue, threads, retries, memory) | Eventual outage | Bound + backpressure |
| State in app instance memory but N instances | Wrong under scale | Externalise or accept per-instance |
| DB write + message send "together" | Dual-write bug | Outbox |
| Patterns for pattern's sake | Over-engineering | Name the force first |
| No data-volume maths | Surprise bill/outage | Estimate storage & retention |

---

## 10. How I should study (and use the project)

1. **Build thin slice first**, then deepen. Skeleton → reliability → UI → benchmarks.
2. **Break it on purpose** (chaos): kill the worker, slow the endpoint, stop Redis. What you learn from one failure beats ten blog posts.
3. **Write the ADR the day you decide.** Future-you forgets the "why" in a week.
4. **Explain it out loud** (rubber-duck / record yourself) using the 60-second summary in HLD §14. If you stumble, you don't know that part yet.
5. **Read how real systems do it:** Stripe webhooks docs, Svix, Kafka docs (consumer groups, retries), Netflix Hystrix/Resilience4j, Google SRE book (SLOs), DDIA (Kleppmann) — chapters 5–9, 11.
6. **Practice problems** to rehearse the same muscles: rate limiter, URL shortener, notification system, job scheduler, distributed cache, chat, parking lot, elevator, LRU cache, pub-sub, logger framework.
7. **Measure, don't claim.** Only put numbers on the resume you actually produced with a documented test.

### Suggested learning path mapped to this project

| Week | Concept to truly understand | Evidence it's learned |
|------|----------------------------|------------------------|
| 1 | Atomicity (Lua), hashing vs encrypting, idempotency | Concurrent test: 1000 threads never exceed limit |
| 2 | Kafka consumer model, VTs, offset commit | Out-of-order completion test passes; no loss on kill |
| 3 | Failure engineering: retry/breaker/DLQ | Chaos run, breaker opens/closes as designed |
| 4 | Observability & load testing | k6 report, p99 chart, VT vs platform comparison |

---

## 11. Corrections to my own thinking (honest feedback log)

Things from the original blueprint that I should unlearn / sharpen:

1. **Resume claims need precision.** "Zero message loss" and "99.99% delivery" are different things; delivery depends on a server you don't own. *Say what you measured.*
2. **Don't promise two contradictory properties** (strict per-subscriber order *and* non-blocking retries).
3. **Technology ≠ architecture.** Listing Kafka/Redis/React isn't a design; the requirement-to-decision chain is.
4. **Security is part of the core design**, not a bonus (SSRF & replay were missing).
5. **Numbers first.** 2k QPS is small; the real challenge is slow I/O and data volume — design for the *actual* bottleneck.
6. **Per-JVM libraries (Resilience4j) ≠ distributed state.** Know the scope of every tool.
7. **Virtual threads aren't magic;** they shift the problem from "too few threads" to "too much concurrency".

---

## 12. Learning Log (append new entries below — newest last)

> Format: `YYYY-MM-DD — what I learned — why it matters / where I'll use it`

- 2026-11-14 — HLD = components & NFR-driven choices; LLD = classes, concurrency, schemas. Wrote `HLD.md` and `LLD.md` for PulseGuard. — Use the same 9-step HLD / 12-step LLD order for every new product and in interviews.
- 2026-11-14 — Little's Law (L=λW) sizes concurrency: ~800 typical, ~13,000 worst-case in-flight HTTP calls → justifies virtual threads. — Reuse for sizing pools/DB connections.
- 2026-11-14 — With virtual threads, *I* must add bulkheads (semaphores) — the thread pool used to do it implicitly. — Review every "unbounded" concurrency construct.
- 2026-11-14 — Out-of-order completion + Kafka means commit a contiguous watermark, not the last finished offset. — Offset-tracker design (LLD §7.3).
- 2026-11-14 — Rate-limit ZSET members must be unique; roll back idempotency key when publish fails. — Two classic subtle bugs to mention in interviews.

<!-- append below -->
