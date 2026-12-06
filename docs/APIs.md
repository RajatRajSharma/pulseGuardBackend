# PulseGuard — Project Structure & APIs

Simple, beginner-friendly view. For deep design see [HLD](./HLD.md) and [LLD](./LLD.md).

---

## 1. Project file structure (kept small on purpose)

You already know the CRUD style: controller → service → repository. Same idea here, with a few extra folders for the special parts (Kafka, Redis, delivery workers).

```
src/main/java/com/pulseguard/backend
│
├── controller/        ← HTTP doors. Only receive request, call service, return response. No logic.
│     EventController, EndpointController, DeliveryController,
│     ApiKeyController, AuthController, MetricsController,
│     StreamController, AlertSettingsController, AdminController
│
├── service/           ← Business logic ("use cases"). The brain.
│     IngestService, EndpointService, DeliveryService,
│     ReplayService, ApiKeyService, AuthService, MetricsService, AlertService
│
├── repository/        ← Database access (Spring Data JPA interfaces only).
│     TenantRepository, ApiKeyRepository, EndpointRepository,
│     DeliveryRepository, DeliveryAttemptRepository
│
├── entity/            ← Classes that map to DB tables (+ enums like DeliveryStatus).
│     Tenant, ApiKey, Endpoint, Delivery, DeliveryAttempt, DeliveryStatus, EndpointState
│
├── dto/               ← Request/response shapes sent over HTTP. Never expose entities directly.
│     request/   CreateEndpointRequest, EventRequest, LoginRequest ...
│     response/  EventAccepted, EndpointResponse, DeliveryResponse ...
│
├── kafka/             ← Everything that talks to Kafka.
│     EventProducer, DeliveryConsumer, RetryConsumer, DeliveryMessage (message shape)
│
├── redis/             ← Everything that talks to Redis.
│     RateLimiter (+ Lua script), IdempotencyStore, CircuitBreakerStore
│
├── delivery/          ← The worker that calls receivers' webhooks (the special part).
│     WebhookSender, HmacSigner, SsrfGuard, RetryPolicy, ErrorClassifier, OffsetTracker
│
├── security/          ← Who are you? ApiKeyFilter (machines), JwtFilter (dashboard users), roles.
├── config/            ← Settings/beans: Kafka, Redis, virtual threads, security, CORS.
├── exception/         ← Custom errors + one GlobalExceptionHandler → clean error JSON.
└── util/              ← Small helpers (hashing, ID generation, time).

src/main/resources
├── application.properties      ← settings
├── db/migration/               ← Flyway SQL files (V1__create_tables.sql ...)
└── scripts/rate_limit.lua      ← Redis Lua script

src/test/java/...               ← mirrors the folders above
```

### Where does each thing live? (your questions)

| Thing | Folder | Note |
|-------|--------|------|
| Controller | `controller` | One per resource (events, endpoints...) |
| Business logic / use case | `service` | Controllers call these |
| Repository | `repository` | Interfaces extending `JpaRepository` |
| Entity (table class) | `entity` | Never returned from APIs |
| DTO (request/response) | `dto` | Java `record`s are perfect for this |
| "Domain" | `entity` | I earlier used the word *domain*; here it simply means `entity` |
| Kafka / Redis / outbound HTTP | `kafka` / `redis` / `delivery` | Keep outside `service` so tests can mock them |
| Validation rules | on DTOs (`@NotBlank`, `@Size`) | Checked automatically in controller |
| Error handling | `exception` | One global handler |

### How one request flows through the folders

```mermaid
flowchart LR
    A[Client] --> B[security<br/>who are you?]
    B --> C[controller<br/>DTO in]
    C --> D[service<br/>logic]
    D --> E[redis<br/>limit + duplicate check]
    D --> F[kafka<br/>producer]
    D --> G[repository<br/>entity ↔ DB]
    C --> H[DTO out]
```

### Is the LLD structure "wrong"?

No, but it is the **advanced** version (hexagonal: `api / application / domain / infrastructure`) — good to know, heavier for a first big project.
**Recommendation: use the simple layout above.** If the project grows, folders can be regrouped later without changing logic.

---

## 2. API conventions

| Rule | Value |
|------|-------|
| Base path | `/api/v1` |
| Data format | JSON (SSE is text stream) |
| Machine auth | Header `Authorization: Bearer <api-key>` |
| Dashboard auth | Header `Authorization: Bearer <JWT>` (from login) |
| Tenant scope | Tenant is taken from the key/JWT, **never** from the request body |
| Lists | Cursor pagination: `?limit=50&cursor=...` |
| Errors | `application/problem+json` with `status`, `title`, `detail` |

**Method meanings:** `GET` = read · `POST` = create/do an action · `PATCH` = change some fields · `DELETE` = remove.

**Type column:**
- **Data plane** = the busy hot path (events in).
- **Control plane** = settings and viewing, low traffic.
- **Stream** = connection that stays open (SSE).
- **Admin** = platform owner only.
- **Dev only** = helper for testing, not in production.

**Who calls it:** **Sender app** (bank/payment company) · **Dashboard user** (the customer's developer/ops) · **Platform admin** (you) · **PulseGuard itself**.

---

## 3. Controllers and their endpoints

### 3.1 `EventController` — events coming in (the main door)

| Name | Method | Path | What it does | Type | Called by | Auth |
|------|--------|------|--------------|------|-----------|------|
| Send event | `POST` | `/api/v1/events` | Accepts an event, checks rate limit and duplicate, puts it in Kafka, replies `202 Accepted` right away. | Data plane | Sender app | API key |
| Get event | `GET` | `/api/v1/events/{eventId}` | Shows one event and where each delivery stands (accepted / delivered / failed). | Control plane | Sender app, Dashboard | API key or JWT |

Extra header on send: `Idempotency-Key` (so sending twice doesn't create two events).
Replies: `202` accepted · `200` duplicate · `400` bad data · `401` bad key · `409` same key in progress · `413` too big · `429` too many requests · `503` try again.

### 3.2 `EndpointController` — where webhooks get delivered

"Endpoint" = a receiver's webhook URL that the tenant registers.

| Name | Method | Path | What it does | Type | Called by | Auth |
|------|--------|------|--------------|------|-----------|------|
| Create endpoint | `POST` | `/api/v1/endpoints` | Registers a webhook URL + event types; creates a signing secret (shown once). | Control | Dashboard / Sender app | JWT or API key |
| List endpoints | `GET` | `/api/v1/endpoints` | Lists all endpoints of the tenant (with state: active / paused / disabled). | Control | Dashboard | JWT |
| Get endpoint | `GET` | `/api/v1/endpoints/{id}` | Shows one endpoint with its health (success rate, last failure). | Control | Dashboard | JWT |
| Update endpoint | `PATCH` | `/api/v1/endpoints/{id}` | Changes URL, event types, or concurrency limit. | Control | Dashboard | JWT |
| Delete endpoint | `DELETE` | `/api/v1/endpoints/{id}` | Removes the endpoint; stops future deliveries. | Control | Dashboard | JWT (admin role) |
| Rotate secret | `POST` | `/api/v1/endpoints/{id}/rotate-secret` | Makes a new signing secret (old one stops working after a grace period). | Control | Dashboard | JWT (admin role) |
| Send test event | `POST` | `/api/v1/endpoints/{id}/test` | Sends a sample event to this URL so the user can check it works. | Control | Dashboard | JWT |
| Re-enable | `POST` | `/api/v1/endpoints/{id}/enable` | Turns a paused/disabled endpoint back on (resets circuit breaker). | Control | Dashboard | JWT |
| Disable | `POST` | `/api/v1/endpoints/{id}/disable` | Switches the endpoint off: nothing new is queued for it and queued events are not sent. | Control | Dashboard | JWT |

### 3.3 `DeliveryController` — what happened to each message

"Delivery" = one event going to one endpoint. It has many "attempts".

| Name | Method | Path | What it does | Type | Called by | Auth |
|------|--------|------|--------------|------|-----------|------|
| List deliveries | `GET` | `/api/v1/deliveries?status=&endpointId=&from=&to=` | Searchable list (e.g. all FAILED today). | Control | Dashboard | JWT |
| Get delivery | `GET` | `/api/v1/deliveries/{id}` | Full detail: payload, every attempt, HTTP status, time taken, error. | Control | Dashboard | JWT |
| Replay one | `POST` | `/api/v1/deliveries/{id}/replay` | Sends a failed/DLQ delivery again from the start. | Control | Dashboard | JWT |
| Replay many | `POST` | `/api/v1/deliveries/replay` | Body `{endpointId, status:"DLQ"}` → replays all matching ones (after receiver is fixed). | Control | Dashboard | JWT (admin role) |

Statuses: `ACCEPTED → DELIVERED` or `RETRYING → DLQ`.

### 3.4 `ApiKeyController` — keys for sender apps

| Name | Method | Path | What it does | Type | Called by | Auth |
|------|--------|------|--------------|------|-----------|------|
| Create key | `POST` | `/api/v1/api-keys` | Makes a new API key. **Full key is shown only once**; only a hash is stored. | Control | Dashboard | JWT (admin role) |
| List keys | `GET` | `/api/v1/api-keys` | Shows key name, prefix, created date, last used. Never the full key. | Control | Dashboard | JWT |
| Revoke key | `DELETE` | `/api/v1/api-keys/{id}` | Disables a key immediately (e.g. if leaked). | Control | Dashboard | JWT (admin role) |

### 3.5 `AuthController` — login for dashboard users (humans)

| Name | Method | Path | What it does | Type | Called by | Auth |
|------|--------|------|--------------|------|-----------|------|
| Login | `POST` | `/api/v1/auth/login` | Email + password → returns JWT access token (+ refresh token). | Control | Dashboard | None (public) |
| Refresh token | `POST` | `/api/v1/auth/refresh` | Gets a new access token without logging in again. | Control | Dashboard | Refresh token |
| Who am I | `GET` | `/api/v1/auth/me` | Returns current user, tenant, and role. | Control | Dashboard | JWT |

Roles: `VIEWER` (read only) · `ADMIN` (change settings, replay, keys) · `PLATFORM_ADMIN` (you, all tenants).

### 3.6 `MetricsController` — numbers for charts (normal request/response)

| Name | Method | Path | What it does | Type | Called by | Auth |
|------|--------|------|--------------|------|-----------|------|
| Summary | `GET` | `/api/v1/metrics/summary?range=1h` | Totals: delivered, failed, retrying, success %, p50/p95/p99 latency. | Control | Dashboard | JWT |
| Endpoint metrics | `GET` | `/api/v1/metrics/endpoints/{id}` | Same numbers for one endpoint. | Control | Dashboard | JWT |

### 3.7 `StreamController` — live updates (SSE)

| Name | Method | Path | What it does | Type | Called by | Auth |
|------|--------|------|--------------|------|-----------|------|
| Live metrics | `GET` | `/api/v1/stream/metrics` | **Stays open**; server pushes numbers about once per second (`text/event-stream`). | Stream | Dashboard | JWT |
| Live deliveries | `GET` | `/api/v1/stream/deliveries` | **Stays open**; pushes each delivery success/failure as it happens. | Stream | Dashboard | JWT |

> Browsers' `EventSource` can't set headers, so pass the token via a short-lived `?ticket=` or use a cookie. Decide this when building Week 4.

### 3.8 `AlertSettingsController` — tell the bank when things fail *(new, from our discussion)*

| Name | Method | Path | What it does | Type | Called by | Auth |
|------|--------|------|--------------|------|-----------|------|
| Get alert settings | `GET` | `/api/v1/alert-settings` | Shows who is notified (email/Slack/webhook) and for which failures. | Control | Dashboard | JWT |
| Update alert settings | `PUT` | `/api/v1/alert-settings` | Sets contacts and triggers, e.g. "email me when a delivery reaches DLQ or an endpoint is paused". | Control | Dashboard | JWT (admin role) |

### 3.9 `AdminController` — platform owner only

| Name | Method | Path | What it does | Type | Called by | Auth |
|------|--------|------|--------------|------|-----------|------|
| Create tenant | `POST` | `/api/v1/admin/tenants` | Onboards a new customer (e.g. a bank) with its first admin user. | Admin | Platform admin | JWT (PLATFORM_ADMIN) |
| List tenants | `GET` | `/api/v1/admin/tenants` | All customers with usage. | Admin | Platform admin | JWT (PLATFORM_ADMIN) |
| Set rate limit | `PATCH` | `/api/v1/admin/tenants/{id}/rate-limit` | Changes how many events per minute a tenant may send. | Admin | Platform admin | JWT (PLATFORM_ADMIN) |
| System health | `GET` | `/api/v1/admin/system-health` | Kafka lag, DLQ size, open circuit breakers, Redis status. | Admin | Platform admin | JWT (PLATFORM_ADMIN) |

### 3.10 `MockReceiverController` — fake receiver for testing *(dev only)*

| Name | Method | Path | What it does | Type | Called by | Auth |
|------|--------|------|--------------|------|-----------|------|
| Fake webhook | `POST` | `/dev/mock-receiver/{mode}` | Pretends to be a receiver. `mode` = `ok`, `fail500`, `slow` (adds delay), `flaky` (random failures). Used for demos and load tests. | Dev only | PulseGuard | None (enable only in `dev` profile) |

### 3.11 Not a controller — built in

| Name | Method | Path | What it does | Who |
|------|--------|------|--------------|-----|
| Health | `GET` | `/actuator/health` | Is the app up? (Spring Actuator gives this free.) | Load balancer, Docker |
| Prometheus metrics | `GET` | `/actuator/prometheus` | Technical metrics for Grafana. | Monitoring |

---

## 4. The one outgoing call (PulseGuard → receiver's webhook)

This is **not** an API we host. PulseGuard **calls** it on the receiver's server. Receivers (shops, partners) build the endpoint themselves.

| Name | Method | Path | What it does | Type | Called by | Auth |
|------|--------|------|--------------|------|-----------|------|
| Deliver event | `POST` | *receiver's own URL* | Sends the event JSON; receiver replies `2xx` = delivered. Any other reply or timeout → retry. | Data plane (outgoing) | **PulseGuard** | HMAC signature |

Headers we send: `X-PulseGuard-Signature` (`t=<time>,v1=<hmac>`), `X-PulseGuard-Event-Id`, `X-PulseGuard-Delivery-Id`, `X-PulseGuard-Attempt`.
Receivers must **verify the signature, check the timestamp is recent, and ignore repeats of the same event id**.

---

## 5. Build order (matches the roadmap)

| Week | Controllers to build |
|------|----------------------|
| 1 | `EventController` (POST), `EndpointController`, `ApiKeyController`, `MockReceiverController` |
| 2 | Delivery worker (no controller), `DeliveryController` (list + get) |
| 3 | `DeliveryController` replay, `EndpointController` enable/test, `AlertSettingsController` |
| 4 | `AuthController`, `MetricsController`, `StreamController`, `AdminController` |

> Tip: in Week 1–3 you can protect the control-plane APIs with API keys too, and add JWT login later, so you aren't blocked by login work.
