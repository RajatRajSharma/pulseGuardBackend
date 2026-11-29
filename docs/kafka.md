# Kafka in PulseGuard: what, why, where, how

Everything about Kafka in this project: the basics first, then where it sits in the whole flow, the Docker setup, the code that is built, and the consumer side that is still to come.
File names are links. Click one to open the code at that line.

> **Legend:** ✅ built · 🕐 planned, not built yet (still explained, so you can defend the design)

---

## Table of contents

1. [The 60-second pitch](#1-the-60-second-pitch)
2. [Small things to know first (glossary)](#2-small-things-to-know-first)
3. [Why PulseGuard uses Kafka](#3-why-pulseguard-uses-kafka)
4. [Where Kafka sits in the whole flow](#4-where-kafka-sits-in-the-whole-flow)
5. [Docker: how Kafka runs here](#5-docker-how-kafka-runs-here)
6. [Topics and partitions](#6-topics-and-partitions)
7. [The message: `DeliveryMessage`](#7-the-message-deliverymessage)
8. [✅ Producer side: how an event becomes messages](#8-producer-side-how-an-event-becomes-messages)
9. [✅ Producer settings, one by one](#9-producer-settings-one-by-one)
10. [What can go wrong on the producer side](#10-what-can-go-wrong-on-the-producer-side)
11. [🕐 Consumer side (Weeks 3-4)](#11-consumer-side-weeks-3-4)
12. [All files and their status](#12-all-files-and-their-status)
13. [Tests](#13-tests)
14. [Decisions and trade-offs](#14-decisions-and-trade-offs)
15. [Known gaps](#15-known-gaps)
16. [Practice: look inside Kafka](#16-practice-look-inside-kafka)
17. [Interview script: minute by minute (20 min)](#17-interview-script-minute-by-minute)
18. [Likely questions and short answers](#18-likely-questions-and-short-answers)

---

## 1. The 60-second pitch

> "When a customer sends an event, I don't call their webhook URLs inside that request. Calling many slow external URLs would make the API slow and fragile. Instead I check the request (API key, rate limit, duplicate), then write **one message per interested endpoint** into **Kafka** and answer `202 Accepted`. A separate worker will read those messages and call the URLs, with retries.
>
> Kafka is a durable, ordered log, so an accepted event survives crashes and can be replayed. I use the **endpoint id as the message key**, so all messages for one endpoint go to the same partition and stay in order, while different endpoints are spread over many partitions for parallel work.
>
> The producer waits for the broker to confirm (`acks=all`, idempotent producer) before I answer 202, so we never accept an event we could lose. If Kafka is down, the client gets a clean 503 and retries safely with the same `Idempotency-Key`."

---

## 2. Small things to know first

| Term | Plain meaning |
|---|---|
| **Kafka** | A system that stores a stream of messages in order, on disk, and lets many programs read them. Think of an append-only log file that many readers can follow. |
| **Broker** | One Kafka server. A cluster has several. Dev here: one. |
| **Topic** | A named log, like a folder of messages. Ours: `webhook-events`. |
| **Partition** | A topic is split into partitions. Each partition is its own ordered log. More partitions = more parallel readers. |
| **Offset** | The position number of a message inside one partition (0, 1, 2, ...). Readers remember "I have read up to offset N". |
| **Key** | A value sent with the message. Kafka hashes the key to choose the partition, so **the same key always goes to the same partition**. Ours: the endpoint id. |
| **Producer** | A program that writes messages. Our API (`KafkaEventPublisher`). |
| **Consumer** | A program that reads messages. Our delivery worker (🕐 Week 3). |
| **Consumer group** | Consumers sharing the work: each partition is read by exactly one consumer of the group. |
| **`acks`** | How many brokers must confirm a write before it counts. `acks=all` = every in-sync replica. The safest setting. |
| **Replication factor / ISR** | Each partition is copied to several brokers. ISR = "in-sync replicas", the copies that are up to date. |
| **Idempotent producer** | If a send is retried after a network problem, the broker recognises the repeat and keeps only one copy. |
| **At-least-once** | A message may be delivered more than once, but never lost. Our delivery model. So handlers must tolerate duplicates. |
| **Retention** | Kafka keeps messages for a set time (default 7 days) whether or not they were read. That is what makes replay possible. |
| **Lag** | How far a consumer is behind the newest message. A key health number. |
| **Rebalance** | Kafka re-assigns partitions when consumers join or leave. |
| **DLQ** | Dead-letter queue: a topic for messages that failed for good. |
| **KRaft** | Kafka's built-in coordination (no separate ZooKeeper). Our compose file uses it. |

---

## 3. Why PulseGuard uses Kafka

**The problem:** one event can need delivery to many customer URLs. Those URLs are slow, sometimes down, and out of our control. We must not make the sender wait for them, and we must not lose an accepted event.

**What Kafka gives us:**

| Need | How Kafka helps |
|---|---|
| Answer the sender fast | We only write to Kafka (milliseconds), then return 202. Delivery happens later. |
| Never lose an accepted event | `acks=all` + replication + disk storage |
| Spread work across many workers | Partitions + consumer groups |
| Keep one endpoint's events in order | Key = endpoint id → same partition |
| Retry and replay | Messages stay on disk (retention); retry topics hold delayed messages |
| Absorb bursts | The topic is a buffer; workers catch up |

**Honest alternative (say this in an interview):** at 2,000 events/s, a database queue or a managed queue like SQS would also work. Kafka was chosen for the replayable, ordered log and as the stream-processing experience this project is meant to show. A small team should start with the simplest thing that meets the requirements ([HLD 7.4](HLD.md)).

**What Kafka is not used for:** storing customers, keys or endpoints (Postgres); duplicate checks and rate limits (Redis).

---

## 4. Where Kafka sits in the whole flow

```mermaid
flowchart LR
    APP["Customer's app<br/>(sender)"] -->|"POST /events + API key"| API
    subgraph API["PulseGuard API (built)"]
        direction TB
        A1["Auth: API key"] --> A2["Rate limit (Redis)"] --> A3["Duplicate check (Redis)"] --> A4["Find endpoints (cache + Postgres)"] --> A5["KafkaEventPublisher<br/>one message per endpoint"]
    end
    A5 -->|"acks=all, key = endpoint id"| K[("Kafka<br/>webhook-events")]
    API -->|"202 Accepted"| APP
    K -->|"consume (Week 3)"| W
    subgraph W["Delivery worker (planned)"]
        direction TB
        W1["Read message"] --> W2["Decrypt secret, sign (HMAC)"] --> W3["POST to customer URL<br/>(virtual threads)"]
    end
    W3 --> R["Customer's receiver URL"]
    W3 -->|"failed, retry later"| RT[("webhook-retry-5s / 1m / 10m")]
    RT --> W
    W3 -->|"gave up"| DLQ[("webhook-dlq")]

    classDef built fill:#d1fae5,stroke:#059669,color:#064e3b
    classDef planned fill:#fef3c7,stroke:#d97706,color:#78350f,stroke-dasharray:5 5
    classDef store fill:#dbeafe,stroke:#2563eb,color:#1e3a8a
    class A1,A2,A3,A4,A5 built
    class W1,W2,W3,R,RT,DLQ planned
    class K store
```

Green = built, yellow dashed = planned, blue = Kafka storage.

**The same flow as a timeline** (SafeBank sends `payment.succeeded`, and it has 2 registered endpoints):

| # | What happens | Status |
|---|---|---|
| 1 | SafeBank's backend calls `POST /events` with its API key | ✅ |
| 2 | We check the key, the rate limit, and the `Idempotency-Key` | ✅ |
| 3 | We find SafeBank's 2 active endpoints that listen to `payment.succeeded` | ✅ |
| 4 | We write **2 messages** to `webhook-events` (key = each endpoint id) and wait for Kafka's confirmation | ✅ |
| 5 | We answer `202 Accepted` | ✅ |
| 6 | A worker reads each message, signs it, and calls the URL | 🕐 |
| 7 | On failure the message goes to a retry topic (5 s, 1 min, 10 min), then to the DLQ | 🕐 |

Today the flow stops after step 5: events are accepted and safely queued, but nothing reads the queue yet.

---

## 5. Docker: how Kafka runs here

File: [`docker-compose.yaml`](../docker-compose.yaml#L38) (lines 38-56).

```yaml
kafka:
  image: apache/kafka:3.8.0
  container_name: pulseguard-kafka
  ports: ["9092:9092"]
  environment:
    KAFKA_NODE_ID: 1                                  # id of this single node
    KAFKA_PROCESS_ROLES: broker,controller            # one node does both jobs (fine for dev)
    KAFKA_ADVERTISED_LISTENERS: PLAINTEXT://localhost:9092   # address clients are told to use
    KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR: 1         # one node = one copy of internal topics
    ...
```

| Setting | Meaning |
|---|---|
| `apache/kafka:3.8.0` | The official image, pinned to a version. |
| `KAFKA_PROCESS_ROLES: broker,controller` | KRaft mode: no ZooKeeper. One node is both. |
| `ADVERTISED_LISTENERS: localhost:9092` | Kafka tells clients "reach me at localhost:9092". This is why the app on your PC can connect. From another container it would need a different address. |
| `REPLICATION_FACTOR: 1` | Only one broker exists, so only one copy. Production needs 3. |
| Port `9092` | The app connects to `localhost:9092` ([`application.properties`](../src/main/resources/application.properties#L9)). |

**Commands** (PowerShell, from the `backend` folder):

```powershell
docker compose up -d kafka                  # start only Kafka
docker ps                                   # is pulseguard-kafka running?
docker logs pulseguard-kafka                # broker logs
docker compose stop kafka                   # stop it (to test the "Kafka is down" 503)
docker compose up -d kafka                  # start again
```

**Docker in tests:** [`KafkaEventPublisherTest`](../src/test/java/com/pulseguard/backend/kafka/KafkaEventPublisherTest.java#L34) starts its own throwaway Kafka with Testcontainers, so tests never touch your dev broker. **Docker Desktop must be running** for it. API tests use a fake publisher instead and need no broker.

---

## 6. Topics and partitions

| Topic | Key | Partitions (dev / design) | Purpose | Status |
|---|---|---|---|---|
| `webhook-events` | endpoint id | 6 / 24 | The main work queue: one message per event per endpoint | ✅ |
| `webhook-retry-5s`, `-1m`, `-10m` | endpoint id | - / 12 each | Delayed retries, one topic per delay | 🕐 |
| `webhook-dlq` | endpoint id | - / 6 | Deliveries that failed for good | 🕐 |

Created in [`KafkaTopicConfig`](../src/main/java/com/pulseguard/backend/config/KafkaTopicConfig.java#L20): Spring creates the topic at startup if it doesn't exist (6 partitions, 1 replica for the single dev broker; the [HLD](HLD.md) design for production is 24 partitions and 3 replicas).

### Why the key is the endpoint id

```
message for endpoint A ──┐
message for endpoint A ──┼──► hash(A) → always partition 2   (order kept)
message for endpoint A ──┘
message for endpoint B ───────► hash(B) → partition 5         (works in parallel)
```

- **Same endpoint → same partition → in order.** If an endpoint receives `created` then `updated`, it should see them in that order.
- **Not the tenant id as key.** A very large tenant would pile all its traffic on one partition and serialise all its endpoints. Per-endpoint keys spread the load and still keep order for each receiver ([HLD 7.4](HLD.md)).
- **Order is best-effort.** Retries go through other topics, so a retried message can arrive after a newer one.

### How many partitions?

Partitions cap parallelism: a consumer group can use at most as many consumers as there are partitions. Too few limits throughput; too many costs memory and slower failover. 6 is enough for dev; 24 matches the design for 2,000 events/s.

---

## 7. The message: `DeliveryMessage`

File: [`DeliveryMessage`](../src/main/java/com/pulseguard/backend/delivery/DeliveryMessage.java). One message = "deliver this event to this endpoint".

```json
{
  "schemaVersion": 1,                                   [bump when the layout changes in a breaking way]
  "eventId": "0192...",                                 [the event, same for every endpoint of this event]
  "deliveryId": "0192...",                              [this one event-to-endpoint delivery]
  "endpointId": "0192...",                              [where to deliver, also the Kafka key]
  "tenantId": "7b1c...",
  "eventType": "payment.succeeded",
  "payloadJson": "{\"amount\":100}",                    [the event body as TEXT, see below]
  "attempt": 1,                                         [1 = first try, +1 per retry]
  "createdAt": "2026-11-29T10:00:00Z",                  [for measuring delivery lag]
  "notBefore": "2026-11-29T10:00:00Z",                  [retries use this to wait]
  "traceId": "0192..."                                  [one id to follow the event in logs]
}
```

| Detail | Why |
|---|---|
| **`payloadJson` is a string, not an object** | The webhook signature is calculated over the exact bytes we send. If we parsed and re-wrote the JSON between ingest and send, spacing or key order could change and the customer's signature check would fail. Text goes through untouched (a test checks this). |
| **`schemaVersion`** | Messages live on disk for days. Old messages must still be readable after we change the format. |
| **IDs are UUIDv7** ([`Uuids`](../src/main/java/com/pulseguard/backend/util/Uuids.java)) | Time-ordered, so database indexes stay compact. |
| **One message per endpoint** | Each endpoint succeeds, fails and retries on its own. |

---

## 8. Producer side: how an event becomes messages

```mermaid
sequenceDiagram
    participant C as EventController
    participant S as IngestEventService
    participant M as EndpointMatcher
    participant P as KafkaEventPublisher
    participant K as Kafka broker
    C->>S: ingest(auth, request, idempotencyKey)
    Note over S: rate limit, then duplicate check
    S->>M: matching(tenant, eventType)
    M-->>S: endpoint ids (cached 30 s)
    loop one per endpoint
        S->>P: publish(DeliveryMessage)
        P->>P: message to JSON text
        P->>K: send(topic, key = endpoint id, json)
    end
    K-->>P: ack (stored on the broker)
    P-->>S: future completes
    S->>S: wait for all acks, max 5 s
    S-->>C: accepted
    C-->>C: 202 Accepted
```

### Step by step in code

**1. Find the targets.** [`IngestEventService.publishToMatchingEndpoints`](../src/main/java/com/pulseguard/backend/service/IngestEventService.java#L89) asks [`EndpointMatcher`](../src/main/java/com/pulseguard/backend/service/EndpointMatcher.java) for the tenant's active endpoints that listen to this event type. No match means nothing to send, and the event is still accepted.

**2. Build one message per endpoint.** [`DeliveryMessage.firstAttempt`](../src/main/java/com/pulseguard/backend/delivery/DeliveryMessage.java#L38):

```java
String payloadJson = request.payload().toString();   // becomes text once, never parsed again
DeliveryMessage.firstAttempt(eventId, endpointId, tenantId, type, payloadJson, now)   // attempt = 1, new deliveryId
```

**3. Send.** [`KafkaEventPublisher.publish`](../src/main/java/com/pulseguard/backend/kafka/KafkaEventPublisher.java#L24):

```java
String json = mapper.writeValueAsString(message);
return kafka.send(KafkaTopicConfig.WEBHOOK_EVENTS, message.endpointId().toString(), json)   // key = endpoint id
        .thenAccept(result -> { });                        // future completes when the broker has acked
// any exception while sending is returned as a failed future, so the caller handles ONE kind of failure
```

**4. Wait for every ack.** [`IngestEventService.awaitAll`](../src/main/java/com/pulseguard/backend/service/IngestEventService.java#L109) waits for all futures, at most 5 s ([`PUBLISH_TIMEOUT`](../src/main/java/com/pulseguard/backend/service/IngestEventService.java#L38)). A failure or timeout becomes a `ServiceUnavailableException`, answered as **503**.

**5. Clean up.** On failure the idempotency key is released (so the retry isn't mistaken for a duplicate). On success the key is completed and the client gets 202. See [redis.md](redis.md#8-use-case-1-idempotency-keys).

**Why wait for the ack before answering 202?** If we answered first and Kafka then lost the message, we'd have told the customer "accepted" for an event that vanished. Waiting costs a few milliseconds and removes that risk.

---

## 9. Producer settings, one by one

In [`application.properties`](../src/main/resources/application.properties#L11) (lines 11-23). The goal: **"stored safely, fail fast"**, because an HTTP request is waiting.

| Setting | Value | What it does | Why this value |
|---|---|---|---|
| [`acks`](../src/main/resources/application.properties#L13) | `all` | The write counts only when all in-sync replicas have it | Strongest durability. With 1 replica (dev) it means "the one broker". Production: replication 3 + `min.insync.replicas=2` |
| [`enable.idempotence`](../src/main/resources/application.properties#L15) | `true` | Broker drops duplicates created by producer retries | A retry after a network glitch must not store the message twice |
| [`max.in.flight.requests.per.connection`](../src/main/resources/application.properties#L17) | `5` | Requests sent without waiting for replies | 5 is the maximum that still keeps order with idempotence |
| [`linger.ms`](../src/main/resources/application.properties#L19) | `5` | Wait up to 5 ms to put several messages in one batch | One event can fan out to many endpoints; batching them is cheaper. Costs at most 5 ms of latency |
| [`max.block.ms`](../src/main/resources/application.properties#L21) | `2000` | How long `send()` may block if the broker is unreachable (metadata/buffer) | Without it a dead broker would hang request threads for a minute |
| [`request.timeout.ms`](../src/main/resources/application.properties#L22) | `2000` | Wait for one broker reply | Fail fast, then retry |
| [`delivery.timeout.ms`](../src/main/resources/application.properties#L23) | `4000` | Total time for one message, retries included | Must be at least `linger.ms + request.timeout.ms`. Kept below our own 5 s wait so Kafka gives up first |

The time limits are nested on purpose: `max.block.ms` / `request.timeout.ms` (2 s) < `delivery.timeout.ms` (4 s) < `PUBLISH_TIMEOUT` (5 s) < what a client is willing to wait.

Retries are left at Kafka's default (very high) and bounded by `delivery.timeout.ms`. That is the recommended way: limit by time, not by count.

---

## 10. What can go wrong on the producer side

| Situation | What happens | Result |
|---|---|---|
| Kafka is down | `send` blocks up to 2 s, then fails | Client gets **503**; the idempotency key is released; client retries with the same key |
| Broker is slow | Wait for ack up to 4 s (Kafka) / 5 s (our wait) | **503** if it takes longer |
| Network blip, producer retries | Idempotent producer: the broker keeps one copy | No duplicate message |
| Event has 3 endpoints, 2 sends succeed and 1 fails | The whole request fails (503); the 2 stored messages stay | The client's retry creates those 2 again, so a receiver may get a duplicate. This is the at-least-once trade-off. Receivers (and our DB, via a unique `(delivery_id, attempt_no)`) must tolerate it. A transactional outbox would fix it; not built ([HLD 7.8](HLD.md)) |
| Payload is huge | The broker rejects it (default limit about 1 MB) | **503** on every retry. There is no payload size limit yet 🕐 (the plan is 256 KB, then 413) |
| JSON conversion of the message fails | Returned as a failed future | **503** |
| Topic doesn't exist | Spring creates it at startup (`KafkaAdmin`) | Normally invisible |
| Redis down and the client sent an `Idempotency-Key` | We can't check duplicates | **503** before anything is published |
| No matching endpoint | Nothing is published | **202** (event accepted, nothing to deliver) |

---

## 11. Consumer side (Weeks 3-4)

> 🕐 **Not built.** This is the design from the [LLD](LLD.md), so you can explain what comes next.

### 11.1 The delivery worker

```mermaid
flowchart TD
    P["Poll thread<br/>reads a batch from webhook-events"] -->|"one task per message"| V["Virtual thread"]
    V --> S1["Take the endpoint's permit<br/>(max concurrency, e.g. 20)"]
    S1 --> S2["Take a global permit (e.g. 5000)"]
    S2 --> B{"Circuit breaker<br/>(state in Redis)"}
    B -->|"open"| RT["Schedule a retry<br/>(attempt not used)"]
    B -->|"closed / probe"| SSRF["SSRF check on the URL"]
    SSRF --> SEND["Sign (HMAC) and POST<br/>5 s timeout"]
    SEND --> O{"Outcome"}
    O -->|"2xx"| OK["Save attempt, status DELIVERED"]
    O -->|"timeout, 5xx, 429"| RT
    O -->|"400, 401, 404, 410"| DLQ["webhook-dlq"]
    RT --> RTT[("webhook-retry-5s / 1m / 10m")]
    OK --> OFF["Mark offset done"]
    RTT --> OFF
    DLQ --> OFF
```

| Idea | Why |
|---|---|
| **Virtual threads, one per message** | Calling a URL is mostly waiting. Virtual threads make waiting cheap, so thousands can be in flight. Never pool them. |
| **Two permits** (per endpoint, then global) | Per endpoint protects the customer from being flooded (bulkhead). Global protects our own sockets and memory. Take the endpoint permit first, or one slow endpoint can hold global permits and starve healthy ones. |
| **Backpressure** | If too many are in flight, pause the consumer's partitions instead of letting a queue grow without limit. |
| **Only the poll thread touches the consumer** | `KafkaConsumer` is not thread-safe. Virtual threads only report "done". |

### 11.2 Offsets: when is a message "done"?

The consumer tells Kafka "I have processed up to offset N". Commit too early and a crash loses messages; commit too late and they repeat (acceptable, at-least-once).

The catch: virtual threads finish **out of order**. If offsets 100-105 are in flight and 103 finishes first, committing 103 would skip 100-102 after a crash. So we commit only the highest **contiguous** finished offset per partition (`OffsetTracker`, [LLD 7.3](LLD.md)).

```
in flight: 100 101 102 103 104 105
finished:            ✔103
commit:    nothing yet (100 is not done)
finished:  ✔100 ✔101 ✔102 ✔103  → commit up to 104 (next offset to read)
```

A message counts as done only when its result is **durable**: the attempt is saved, or the retry/DLQ message is safely written.

### 11.3 Retry tiers and DLQ

A failed delivery is not retried by sleeping (that would block the partition and stall every other endpoint behind it). It is written to a **delay topic**:

```
webhook-events ──fail──► webhook-retry-5s ──fail──► webhook-retry-1m ──fail──► webhook-retry-10m ──fail──► webhook-dlq
                          (wait 5 s)                 (wait 1 min)               (wait 10 min)              (human replay)
```

- Each message carries `notBefore`. A retry consumer that reads a message too early **pauses that partition** until the time arrives, then resumes. Each tier has its own topic, so a long wait only delays that tier.
- Delays get **jitter (±20%)**, so a customer coming back online isn't hit by every retry at once.
- **Retry:** timeouts, connection errors, 5xx, 429 (respect `Retry-After`). **Don't retry:** 400, 401, 403, 404, 410 (a 410 also disables the endpoint). 3xx is not followed (SSRF).
- After the maximum attempts (5) or a permanent error, the message goes to `webhook-dlq`, the delivery status becomes `DLQ`, and an operator can replay it.

### 11.4 Duplicates

Messages can repeat (rebalances, crashes, partial fan-out failure). The delivery tables are built for it: the unique `(delivery_id, attempt_no)` constraint in [`V2__create_delivery_tables.sql`](../src/main/resources/db/migration/V2__create_delivery_tables.sql#L35) means a repeated attempt record is rejected instead of doubled.

### Planned files and work

| Item | Status | Plan day |
|---|---|---|
| Simple consumer with manual commit | 🕐 | Day 13 |
| Dispatcher on virtual threads, semaphores, backpressure | 🕐 | Weeks 3-4 |
| `OffsetTracker` | 🕐 | Weeks 3-4 |
| Retry topics and the retry consumer | 🕐 | Day 16-17 |
| `webhook-dlq` topic and replay | 🕐 | Day 17+ |
| Kafka lag and DLQ size in the system-health endpoint | 🕐 | Week 5 |

---

## 12. All files and their status

| File | Purpose | Status |
|---|---|---|
| [`docker-compose.yaml`](../docker-compose.yaml#L38) | Runs one KRaft broker | ✅ |
| [`pom.xml`](../pom.xml#L39) | `spring-boot-starter-kafka` | ✅ |
| [`application.properties`](../src/main/resources/application.properties#L8) | Broker address and producer settings | ✅ |
| [`config/KafkaTopicConfig`](../src/main/java/com/pulseguard/backend/config/KafkaTopicConfig.java) | Creates the `webhook-events` topic | ✅ |
| [`delivery/DeliveryMessage`](../src/main/java/com/pulseguard/backend/delivery/DeliveryMessage.java) | The message layout | ✅ |
| [`port/EventPublisher`](../src/main/java/com/pulseguard/backend/port/EventPublisher.java) | Interface: publish a message, get a future | ✅ |
| [`kafka/KafkaEventPublisher`](../src/main/java/com/pulseguard/backend/kafka/KafkaEventPublisher.java) | Kafka implementation | ✅ |
| [`service/IngestEventService`](../src/main/java/com/pulseguard/backend/service/IngestEventService.java) | Fans out and waits for acks | ✅ |
| [`util/Uuids`](../src/main/java/com/pulseguard/backend/util/Uuids.java) | Time-ordered ids | ✅ |
| Retry topics, DLQ topic config | More `NewTopic` beans | 🕐 |
| Consumer, dispatcher, offset tracker | Reads and delivers | 🕐 |
| Transactional outbox (to avoid partial fan-out duplicates) | Optional hardening | 🕐 |
| Payload size limit | Reject big events with 413 | 🕐 |
| Kafka production settings (3 replicas, `min.insync.replicas=2`, auth) | Deployment | 🕐 |

`EventPublisher` is an interface, so the ingest code doesn't know about Kafka. Tests plug in a fake, and the queue could be swapped later without touching callers.

---

## 13. Tests

| What | Test | Needs Docker |
|---|---|---|
| Sends to the right topic with the endpoint id as the key | [`sendsToTheTopicWithTheEndpointIdAsKey`](../src/test/java/com/pulseguard/backend/kafka/KafkaEventPublisherUnitTest.java#L44) | no |
| Every field is in the JSON and the payload text is unchanged | [`theJsonKeepsEveryFieldAndThePayloadTextExactly`](../src/test/java/com/pulseguard/backend/kafka/KafkaEventPublisherUnitTest.java#L55) | no |
| A broker rejection or a send failure becomes a failed future, not an exception | [`theFutureFailsWhenTheBrokerRejectsTheMessage`](../src/test/java/com/pulseguard/backend/kafka/KafkaEventPublisherUnitTest.java#L75) | no |
| Real broker: same endpoint → same key and partition, payload bytes unchanged | [`messagesForOneEndpointShareTheKeyAndThePartitionAndKeepThePayloadBytes`](../src/test/java/com/pulseguard/backend/kafka/KafkaEventPublisherTest.java#L73) | yes |
| Real broker: different endpoints spread over partitions | [`differentEndpointsAreSpreadOverThePartitions`](../src/test/java/com/pulseguard/backend/kafka/KafkaEventPublisherTest.java#L91) | yes |
| Time-ordered UUID ids | [`UuidsTest`](../src/test/java/com/pulseguard/backend/util/UuidsTest.java) | no |
| Fan-out, waiting for acks, abandon on failure, 503 | [`IngestEventServiceTest`](../src/test/java/com/pulseguard/backend/service/IngestEventServiceTest.java), [`EventApiTest`](../src/test/java/com/pulseguard/backend/api/EventApiTest.java) | no / yes |

Run: `./mvnw test -Dtest=KafkaEventPublisherUnitTest` (no Docker) and `./mvnw test -Dtest=KafkaEventPublisherTest` (Docker Desktop running). The Docker-based ones have not been run on this machine yet.

---

## 14. Decisions and trade-offs

| Decision | Why | Cost |
|---|---|---|
| Queue the work, answer 202 | Fast, robust API; slow URLs can't slow senders | The sender doesn't learn the delivery result immediately |
| Kafka rather than a DB queue or SQS | Replayable, ordered, scalable log; learning goal | Heavy to run; simpler tools would also meet the numbers |
| Key = endpoint id | Order per endpoint, load spread | Order is only best-effort once retries are involved |
| One message per endpoint | Independent success, retry and failure | More messages per event |
| Wait for the ack before 202 | Never accept an event we could lose | A few ms per request; 503 when Kafka is down |
| `acks=all` + idempotent producer | Durability without duplicates from retries | Slightly higher latency |
| Short producer timeouts | A dead broker can't hang the API | A slow patch becomes a 503 |
| Payload as a string | The signature matches the bytes we send | Not inspected or validated as JSON after ingest |
| `EventPublisher` interface | Testable, swappable | One more layer |
| Retry topics instead of sleeping | No head-of-line blocking | More topics and consumers to run |
| At-least-once (no outbox) | Simpler | Rare duplicate deliveries after a partial failure |
| 6 partitions in dev | Enough for dev, cheap | Production needs more (design: 24) |

---

## 15. Known gaps

Say these first, before an interviewer finds them.

1. **Nothing consumes the topic yet.** Events are accepted and stored, but never delivered 🕐 (Week 3).
2. **The real-broker tests haven't run** on this machine (Docker was off). Only the fake-Kafka unit tests have run.
3. **Single broker, replication factor 1.** `acks=all` therefore means one copy in dev. Production needs 3 replicas and `min.insync.replicas=2`.
4. **Partial fan-out failure can create duplicates.** No transactional outbox 🕐.
5. **No payload size limit.** An oversized event fails at the broker and the client sees repeated 503s 🕐.
6. **No security on the broker** (plain text, no auth), and no schema registry or contract test for `DeliveryMessage`.
7. **No Kafka metrics yet** (producer errors, send latency, lag).
8. **Ordering is best-effort** once retries exist.
9. **Startup waits if Kafka is down.** Creating the topic at startup can delay the app while the broker is unreachable (tests turn this off).

---

## 16. Practice: look inside Kafka

Run from the `backend` folder with Kafka up (`docker compose up -d kafka`). The scripts are in `/opt/kafka/bin/` inside the container.

```powershell
# 1. Does the topic exist? How many partitions?
docker exec pulseguard-kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 --list
docker exec pulseguard-kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 --describe --topic webhook-events

# 2. Watch messages arrive (start this in one window, then send an event in another)
docker exec -it pulseguard-kafka /opt/kafka/bin/kafka-console-consumer.sh `
  --bootstrap-server localhost:9092 --topic webhook-events --from-beginning `
  --property print.key=true --property print.partition=true --property print.offset=true
```

What to check in the output:
- The **key** is the endpoint id, and the same endpoint always shows the **same partition**.
- The offsets in one partition go up by 1.
- The value is the JSON from [section 7](#7-the-message-deliverymessage), and `payloadJson` is a string.

```powershell
# 3. Try the "Kafka is down" path: stop the broker and send an event (expect 503), then start it again
docker compose stop kafka
docker compose up -d kafka
```

A good exercise: create an endpoint for `payment.succeeded`, send an event with an `Idempotency-Key`, then send the same request again. You should see **one** message in the console consumer (the second request is a duplicate and publishes nothing).

---

## 17. Interview script: minute by minute

About 20 minutes. Each block says what to say and what to open.

**0:00 - 2:00 · The problem and the idea**
"Delivering to many slow URLs inside the request would be slow and unreliable. So I accept the event fast, queue it in Kafka, and deliver asynchronously." Show the diagram in [section 4](#4-where-kafka-sits-in-the-whole-flow).

**2:00 - 5:00 · Kafka in simple words**
Topic, partition, offset, key, producer, consumer, consumer group: use the [glossary](#2-small-things-to-know-first). Mention retention (7 days) as the reason replay is possible.

**5:00 - 7:00 · Why Kafka, and the honest alternative**
Use [section 3](#3-why-pulseguard-uses-kafka): durable, ordered, scalable, replayable. Then say plainly that a DB queue or SQS would also meet 2,000 events/s, and that you chose Kafka for replay and ordering and to learn streaming.

**7:00 - 9:00 · Docker and topic**
Open [`docker-compose.yaml`](../docker-compose.yaml#L38) (KRaft, one broker, advertised listener) and [`KafkaTopicConfig`](../src/main/java/com/pulseguard/backend/config/KafkaTopicConfig.java#L20) (6 partitions dev, 24 design, 1 replica dev, 3 in production).

**9:00 - 12:00 · The key and ordering**
[Section 6](#why-the-key-is-the-endpoint-id): endpoint id as key, the same endpoint always in the same partition, not the tenant id (hot partition). Say that order is best-effort once retries exist.

**12:00 - 16:00 · The producer, step by step**
Open [`IngestEventService`](../src/main/java/com/pulseguard/backend/service/IngestEventService.java#L89) then [`KafkaEventPublisher`](../src/main/java/com/pulseguard/backend/kafka/KafkaEventPublisher.java#L24). Follow [section 8](#step-by-step-in-code): one message per endpoint, send, wait for acks, 503 and release the idempotency key on failure. Explain why we wait for the ack before answering 202.

**16:00 - 18:00 · Producer settings**
[Section 9](#9-producer-settings-one-by-one): `acks=all`, idempotent producer, the nested time limits (2 s, 4 s, 5 s), `linger.ms`.

**18:00 - 20:00 · What's next, and the gaps**
Say clearly that the consumer is not built: virtual threads, two permits, contiguous offset commits, retry topics, DLQ ([section 11](#11-consumer-side-weeks-3-4)). End with the [known gaps](#15-known-gaps): partial fan-out duplicates and no payload size limit.

---

## 18. Likely questions and short answers

**What is Kafka?** A distributed, durable, ordered log. Producers append messages, consumers read them at their own pace, and messages stay for a retention period.

**Why not call the webhook URLs directly in the API request?** They are slow and unreliable, and we don't control them. The sender would wait on them, and a down receiver would make our API fail. Queueing decouples us.

**Why Kafka and not RabbitMQ, SQS or a database queue?** Kafka gives a replayable, ordered log that scales by partition. At our volume a DB queue or SQS would also work; I chose Kafka for replay and ordering and as a learning goal.

**What is a partition, and why do we need them?** An independent ordered log inside a topic. They allow parallel consumers, and they are the unit of ordering.

**Why is the endpoint id the key?** Same key, same partition, so one endpoint's messages stay in order, while different endpoints are spread out for parallelism. The tenant id would put a big tenant on one partition.

**Does Kafka guarantee order?** Only within a partition. Because of retry topics, our ordering is best-effort.

**What does `acks=all` mean?** The write is confirmed only when all in-sync replicas have stored it. With replication 3 and `min.insync.replicas=2`, the loss of one broker loses nothing. In dev with one broker it means that one broker.

**What is an idempotent producer?** The broker detects a retried send and keeps one copy, so retries after network problems don't create duplicates. It needs `acks=all` and at most 5 in-flight requests.

**Why do you wait for the ack before returning 202?** So we never tell a customer "accepted" for an event Kafka might have lost.

**What happens if Kafka is down?** `send` fails within about 2 s; the client gets 503, the idempotency key is released, and the client retries with the same key.

**What if 1 of 3 messages fails to send?** The request fails and the client retries, so the 2 stored messages are sent again and a receiver may get a duplicate. That is at-least-once. A transactional outbox would remove it.

**Why is the payload a string?** The signature is over the exact bytes sent. Parsing and re-writing the JSON could change them and break the receiver's check.

**What is a consumer group, and what limits parallelism?** Consumers sharing a topic's work; each partition goes to one consumer in the group. So parallelism is capped by the number of partitions.

**When do you commit offsets?** Only after the result is durable: the attempt saved, or the retry/DLQ message written. Because tasks finish out of order, I commit only the highest contiguous finished offset per partition.

**Why retry topics instead of `Thread.sleep`?** Sleeping blocks the partition, so one dead endpoint would stall everything behind it. A delay topic waits without blocking other work.

**What happens when a message fails for good?** After 5 attempts or a permanent error (400, 401, 404, 410) it goes to the DLQ, the delivery shows `DLQ`, and an operator can replay it.

**What are consumer lag and a rebalance?** Lag is how far a consumer is behind the newest message. A rebalance re-assigns partitions when consumers join or leave; duplicates after a rebalance are expected, which is another reason handlers must be idempotent.

**What would you change for production?** 3 replicas with `min.insync.replicas=2`, more partitions (design: 24), broker authentication and TLS, a payload size limit, Kafka metrics and alerts on lag and DLQ size, and possibly an outbox.
