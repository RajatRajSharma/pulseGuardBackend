# PulseGuard

**Make sure important "something happened" messages always reach the right server — even when that server is slow or down.**

---

## What is it?

- A **post office for software messages**: apps hand it a message, it keeps trying until delivered.
- It also **protects itself** from being flooded, and **shows you** what was delivered or failed.

## How it solves it

1. **Accept fast, deliver later** — the sender gets "received ✅" instantly; slow delivery happens in the background.
2. **Retry smartly** — failed messages are retried with growing waits, then parked safely for manual replay.

---

## Key words

| Word | Meaning |
|------|---------|
| **Event** | A message saying "something happened", e.g. "Payment of ₹500 succeeded". |
| **Webhook** | A web address on the *receiver's* server where messages are delivered. Like a home address for notifications. |
| **PulseGuard API** | The front door of *our* system. Sender apps knock here to hand over events. |

---

## Who calls whose API?

| Step | Who | Calls what | Why |
|------|-----|------------|-----|
| 1 | **Sender app** (e.g. a payment company's backend) | **PulseGuard's API** (we own this) | "Please tell my merchant a payment happened." |
| 2 | **PulseGuard** | **Receiver's webhook URL** (receiver owns this) | Delivers the message, signed so it's trusted. |
| 3 | **Receiver's server** (e.g. a shop) | Replies "OK" | PulseGuard marks it delivered. |

> Our API = where events come **in**. The webhook = where events go **out**.

---

## Simple picture

```mermaid
flowchart LR
    A["🏦 Sender App<br/>(payment company)"]
    B["🛡️ PulseGuard<br/>(our system)"]
    C["🛒 Receiver's Webhook<br/>(shop's server)"]
    D["👀 Dashboard<br/>(see what happened)"]

    A -- "1. 'Payment done!'<br/>(calls our API)" --> B
    B -- "2. Instantly: 'Got it ✅'" --> A
    B -- "3. Delivers message<br/>(calls the webhook)" --> C
    C -- "4. 'OK'" --> B
    B -. "failed? retry later" .-> B
    B --> D
```

### Real-life example

1. Priya pays ₹500 on **ShopKart** using **PayFast** (a payment company).
2. PayFast tells **PulseGuard**: *"payment succeeded for order #42."*
3. PulseGuard replies *"got it"* immediately, so PayFast is never kept waiting.
4. PulseGuard sends the message to **ShopKart's webhook address**.
5. ShopKart's server is down → PulseGuard retries after 5 sec, 1 min, 10 min.
6. Server is back → message delivered → ShopKart marks order #42 as **Paid**.
7. If it never recovers, the message is saved safely and can be **replayed with one click**.

---

## Where is this kind of system used?

- **Payments** — "payment succeeded / refund done" alerts (Stripe, Razorpay style).
- **E-commerce & delivery** — order shipped, stock changed, delivery updates to partners.
- **SaaS apps** — GitHub, Shopify, Slack style notifications to customers' own systems.
- **Banking & insurance** — transaction and claim updates to partners, with a full audit trail.
- **Healthcare** — lab results and appointment updates between hospital systems.
- **IoT & telecom** — device alerts sent to many receivers.

---

## What we used and why

| Tech | Why (one line) |
|------|----------------|
| **Java 21** | Handles thousands of slow outside calls at once using lightweight "virtual threads". |
| **Spring Boot** | Standard, fast way to build and run Java web services. |
| **Apache Kafka** | A safe waiting line that never loses messages, even if a server crashes. |
| **Redis** | Super-fast memory store for rate limits, duplicate checks, and "endpoint is down" flags. |
| **PostgreSQL** | Reliable database for customers, endpoints, and the delivery history. |
| **React + TypeScript** (Next.js optional) | Builds the live dashboard to view and replay deliveries. |
| **Docker / Docker Compose** | Starts the whole system on any computer with one command. |
| **k6** | Load-testing tool that proves how much traffic the system really handles. |
| **Testcontainers** | Runs real Kafka, Redis and Postgres during tests, so tests match reality. |

---

## Main features

- **Rate limiting** — stops any one customer from flooding the system.
- **Duplicate protection** — sending the same event twice won't deliver it twice.
- **Signed messages** — receivers can verify the message really came from us.
- **Auto retry + parking area** — failed messages retry, then wait safely (called a DLQ).
- **Circuit breaker** — pauses calls to a dead server instead of hammering it.
- **Live dashboard** — watch deliveries, failures, and speed in real time.

---

## More docs

- [High-Level Design](docs/HLD.md) — the big picture and why.
- [Low-Level Design](docs/LLD.md) — classes, tables, and internals.
- [Senior-dev learning notes](docs/growth_of_SeniorSD.md) — general lessons.
- [Original blueprint](docs/PulseGuard_Project_Blueprint.md) — first idea and roadmap.
- [Things to learn](docs/things_to_learn.md) — cursor pagination, encryption, API keys, Spring Security, caching (with flows).
- [Security and auth](docs/security_and_auth.md) — full authentication and authorization story, special cases, and an interview script.
- [Redis](docs/redis.md) — what Redis does here, Docker setup, commands, idempotency (built), rate limiter and circuit breaker (planned), interview script.
- [Kafka](docs/kafka.md) — why Kafka, where it sits in the flow, topics and keys, the producer (built), the consumer, retries and DLQ (planned), interview script.
- [Work progress](docs/work_progress.md) — the day-by-day plan and what is done.
