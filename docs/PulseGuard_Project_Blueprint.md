# PulseGuard: Distributed API Rate-Limiter & Webhook Delivery Engine

## 1. Project Introduction & Elevator Pitch

**PulseGuard** is a production-grade, B2B SaaS infrastructure platform designed to ingest high-volume event streams from client applications, enforce sliding-window rate limits, and reliably dispatch webhooks to external third-party endpoints at scale. 

Inspired by enterprise infrastructure systems like **Stripe Webhooks**, **Svix**, and **Kong Gateway**, PulseGuard is engineered to demonstrate mastery over modern backend engineering challenges—specifically **high-concurrency I/O, distributed messaging, fault tolerance, and real-time system observability**.

> **One-Liner for Resume / LinkedIn:**  
> *Engineered PulseGuard, a fault-tolerant, distributed webhook delivery gateway and API rate-limiter capable of processing 2,000+ concurrent events/sec with zero message loss using Java 21 (Virtual Threads), Spring Boot 3, Apache Kafka, Redis, and React.*

---

## 2. High-Level Overview: What It Does

Modern applications rely heavily on webhooks to notify external services of asynchronous events (e.g., `payment.succeeded`, `order.shipped`). However, downstream customer servers frequently experience downtime, latency spikes, or rate limits. 

PulseGuard acts as a resilient middleware layer between event producers and external consumers:

1. **High-Throughput Event Ingestion:** Client applications push JSON event payloads to PulseGuard's REST ingestion API using API keys and idempotency headers.
2. **Distributed Rate Limiting:** Before accepting or dispatching traffic, PulseGuard checks per-tenant quotas in sub-millisecond time using Redis-backed sliding-window algorithms.
3. **Asynchronous Queueing:** Accepted events are immediately acknowledged (`202 Accepted`) and published to partitioned **Apache Kafka** topics, decoupling ingestion speed from slow downstream HTTP calls.
4. **Concurrent Webhook Dispatching:** Worker nodes consume events and use **Java 21 Virtual Threads** to execute thousands of concurrent, non-blocking outbound HTTP POST requests signed with **HMAC-SHA256** security headers.
5. **Automated Retries & Dead Letter Queues (DLQ):** If a target endpoint fails (HTTP 5xx or timeout), PulseGuard routes the event through tiered retry topics with exponential backoff before isolating poison pills in a Dead Letter Queue.
6. **Real-Time Observability Control Plane:** A **React + TypeScript** dashboard streams live delivery metrics, queue lag, latency percentiles, and payload logs via WebSockets/SSE, allowing developers to inspect failures and trigger one-click manual replays.

---

## 3. Core Technical Concepts Showcased

This project is purposefully architected to showcase senior-level backend and full-stack capabilities to hiring managers and technical interviewers:

### A. Concurrency & Multithreading
* **Java 21 Virtual Threads (Project Loom):** Replaces traditional platform-thread-per-request bottlenecks when making thousands of outbound I/O-bound HTTP webhook calls simultaneously.
* **Bounded Concurrency & Backpressure:** Uses `Semaphore` and custom `ExecutorService` configurations to prevent overwhelming slow downstream subscriber endpoints (bulkhead pattern).
* **Thread-Safe State & Non-Blocking Metrics:** Uses `LongAdder` and `AtomicReference` for lock-free, real-time throughput aggregation across concurrent worker threads.

### B. Distributed Messaging (Apache Kafka)
* **Partitioned Topic Design:** Partitions events by `tenant_id` or `endpoint_id` to guarantee ordered delivery per subscriber while scaling horizontally across consumer instances.
* **Manual Offset Commits & At-Least-Once Delivery:** Disables auto-commit (`enable.auto.commit=false`) to ensure offsets are only committed after successful HTTP delivery or safe persistence to a retry topic.
* **Non-Blocking Retry Topics & DLQ:** Implements tiered retry topics (`webhook-retry-5s`, `webhook-retry-1m`, `webhook-retry-10m`) and a `webhook-dlq` so a single failing customer endpoint never blocks healthy traffic.

### C. System Design & Resilience Patterns
* **Sliding-Window Rate Limiter:** Built using **Redis + Lua scripts** to ensure atomic check-and-increment operations across distributed Spring Boot instances without race conditions.
* **Idempotency Keys:** Prevents duplicate event ingestion during client network retries by caching `Idempotency-Key` headers in Redis with configurable TTLs.
* **Circuit Breaker Pattern:** Automatically trips a circuit (via **Resilience4j** or custom Redis state) if a subscriber endpoint fails 10 consecutive times, pausing traffic until health checks pass.
* **Cryptographic Security:** Signs every outbound webhook payload with an `X-PulseGuard-Signature` (HMAC-SHA256) so receivers can verify payload authenticity and prevent replay attacks.

### D. Full-Stack Observability (React + Spring Boot)
* **Live Telemetry Streaming:** Uses **Server-Sent Events (SSE)** or **WebSockets (STOMP)** to push real-time delivery success/failure rates to the React UI without polling overhead.
* **Developer-Centric UX:** Features interactive JSON payload inspectors, HTTP response header viewers, latency histograms, and one-click DLQ event replay.

---

## 4. Project Scope & Architecture Breakdown

### System Architecture Flow
```text
[Client App] 
     │  POST /api/v1/events (Idempotency-Key + API-Key)
     ▼
[Spring Boot Ingestion Gateway] ──► [Redis: Rate Limit & Idempotency Check]
     │
     ▼ (202 Accepted)
[Apache Kafka: 'webhook-events' Topic]
     │
     ▼
[Spring Boot Dispatcher Workers (Java 21 Virtual Threads)]
     ├──► Success (2xx) ──► [PostgreSQL: Audit Log] ──► [SSE/WS Stream to React UI]
     └──► Failure (5xx/Timeout) ──► [Kafka Retry Topics] ──► [Kafka DLQ]
```

### Tech Stack
* **Backend:** Java 21, Spring Boot 3.x, Spring Web, Spring Kafka, Spring Data JPA, Spring Security
* **Messaging & Caching:** Apache Kafka (KRaft mode), Redis (Lua scripting + distributed state)
* **Database:** PostgreSQL (partitioned delivery logs, tenant configs, endpoint metadata)
* **Frontend:** React 18+, TypeScript, Tailwind CSS, Recharts (for live throughput/latency graphs)
* **DevOps & Testing:** Docker, Docker Compose, k6 / Apache JMeter (load testing), Testcontainers (integration testing)

### Phased Build Roadmap (4-Week Execution Plan)
* **Week 1: Core Ingestion & Infrastructure.** Set up Docker Compose (Postgres, Redis, Kafka). Build tenant/endpoint registration APIs, API key authentication, and Redis Lua sliding-window rate limiting.
* **Week 2: Kafka Pipeline & Virtual Thread Dispatcher.** Implement Kafka producers/consumers, Virtual Thread HTTP dispatchers, HMAC-SHA256 signing, and PostgreSQL delivery audit logging.
* **Week 3: Resilience & Fault Tolerance.** Add exponential backoff retry topics, Dead Letter Queue (DLQ) handling, circuit breakers for failing endpoints, and manual replay APIs.
* **Week 4: React Control Plane & Benchmarking.** Build the React dashboard with live SSE/WebSocket metrics, payload inspection, and run k6 load tests to capture verified performance benchmarks.

---

## 5. Proof of Performance & Portfolio Presentation

To make **PulseGuard** stand out on LinkedIn and your resume, back up your code with measurable engineering benchmarks:

### 1. Load Testing Benchmarks (k6 / JMeter)
Run a local or cloud load test simulating **500 concurrent producers** sending **50,000 events** to PulseGuard while introducing artificial latency (200ms–500ms) on mock receiver endpoints:
* **Ingestion Throughput:** Measure sustained requests per second (e.g., *2,400+ req/sec* with p99 ingestion latency under *18ms*).
* **Virtual Threads vs. Platform Threads Comparison:** Benchmark the exact same workload using standard Tomcat threads (`200` max threads) vs. **Java 21 Virtual Threads**, documenting the reduction in memory footprint and thread starvation under high I/O latency.
* **Zero Data Loss Verification:** Demonstrate that even when killing a dispatcher container mid-load (`docker stop`), Kafka consumer rebalancing recovers and delivers **100% of queued events** with zero drops.

### 2. Resume Bullet Points (Ready to Copy-Paste)
> **PulseGuard — Distributed Webhook Delivery Engine & API Gateway** | *Java 21, Spring Boot, Kafka, Redis, React*  
> * Architected a high-throughput event ingestion and webhook delivery gateway capable of sustaining **2,000+ concurrent requests/sec** with **<20ms p99 ingestion latency**.  
> * Leveraged **Java 21 Virtual Threads** and bounded concurrency controls to execute thousands of non-blocking outbound HTTP webhook deliveries without thread pool exhaustion.  
> * Designed an event-driven retry pipeline using **Apache Kafka** partitioned topics and exponential-backoff **Dead Letter Queues (DLQ)**, ensuring **99.99% delivery reliability** during downstream outages.  
> * Implemented an atomic, distributed sliding-window rate limiter and idempotency layer using **Redis and Lua scripts**, preventing duplicate event processing across multiple service instances.  
> * Built a real-time **React + TypeScript** observability dashboard powered by **Server-Sent Events (SSE)** to monitor queue lag, inspect HTTP payloads, and trigger one-click DLQ event replays.

### 3. LinkedIn Showcase Strategy
When publishing your project on LinkedIn, attach a **3-slide carousel or short 45-second screen recording**:
1. **Slide/Clip 1:** Clean system architecture diagram showing how Ingestion, Redis, Kafka, Virtual Threads, and React interact.
2. **Slide/Clip 2:** Live k6 load test running alongside your React dashboard showing real-time throughput spiking while p99 latency stays flat.
3. **Slide/Clip 3:** Demonstration of a simulated downstream server crash—showing events automatically routing to the Kafka DLQ and being replayed with one click once the endpoint recovers.
