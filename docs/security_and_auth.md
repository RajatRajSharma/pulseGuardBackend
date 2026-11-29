# PulseGuard: Authentication and Authorization (full story)

How a request is checked in this project, what is built, what is planned, and why.
Every file name below is a link. Click it to open the code at the right line.

> **Legend:** ✅ built and tested · 🟡 built but temporary · ⬜ planned (not built yet)

---

## Table of contents

1. [The 60-second pitch](#1-the-60-second-pitch)
   - [1A. Auth types at a glance (flow diagrams)](#1a-auth-types-at-a-glance-flow-diagrams)
2. [Big picture: who calls us and how they prove it](#2-big-picture)
3. [What is built vs planned](#3-what-is-built-vs-planned)
4. [Journey of one request (step by step)](#4-journey-of-one-request)
5. [Built: each piece in detail](#5-built-each-piece-in-detail)
   - [5.1 API key design](#51-api-key-design)
   - [5.2 Creating a key (show once)](#52-creating-a-key-show-once)
   - [5.3 The filter: `ApiKeyAuthFilter`](#53-the-filter-apikeyauthfilter)
   - [5.4 `AuthContext` and `@AuthenticationPrincipal`](#54-authcontext-and-authenticationprincipal)
   - [5.5 URL rules: `SecurityConfig`](#55-url-rules-securityconfig)
   - [5.6 401 vs 403 (same JSON shape)](#56-401-vs-403)
   - [5.7 Tenant isolation](#57-tenant-isolation)
   - [5.8 Timing attacks](#58-timing-attacks)
   - [5.9 Caffeine cache for key lookup](#59-caffeine-cache-for-key-lookup)
   - [5.10 Revoking a key](#510-revoking-a-key)
   - [5.11 Encrypting webhook secrets](#511-encrypting-webhook-secrets-at-rest)
   - [5.12 Temporary admin login](#512-temporary-admin-login)
   - [5.13 Input checks on the event API](#513-input-checks-on-the-event-api)
   - [5.14 Idempotency keys (tenant scoped)](#514-idempotency-keys-tenant-scoped)
6. [Special cases table (what happens when...)](#6-special-cases-table)
7. [Planned: JWT login, roles, HMAC, SSRF (rate limit is now built)](#7-planned-not-built-yet)
8. [Decisions and trade-offs](#8-decisions-and-trade-offs)
9. [Known gaps (be honest about these)](#9-known-gaps)
10. [Tests that prove it](#10-tests-that-prove-it)
11. [Interview script: minute by minute (25 min)](#11-interview-script-minute-by-minute)
12. [Likely questions and short answers](#12-likely-questions-and-short-answers)
13. [Try it yourself (curl)](#13-try-it-yourself-curl)

---

## 1. The 60-second pitch

> "PulseGuard is a multi-tenant webhook platform. Machines call it with an **API key**; people will use a dashboard with **JWT login** (planned).
>
> For API keys I generate a random key, show it **once**, and store only its **SHA-256 hash** plus a short public **prefix**. On each request a Spring Security filter reads the `Authorization: Bearer` header, finds the row by prefix (through a **Caffeine cache**), compares hashes in **constant time**, and puts an `AuthContext(tenantId, apiKeyId, ratePerMinute)` into the security context.
>
> Controllers never read the tenant from the request. They get it from the key, and every database query filters by it, so one tenant can't see another's data. Failures return the **same 401 body** whatever the reason, so attackers learn nothing. Webhook signing secrets are **encrypted with AES-GCM**, because unlike API keys we must be able to read them back."

---

## 1A. Auth types at a glance (flow diagrams)

**Short answer: 2 directions, 3 credentials.**

- **Inbound** (someone calls PulseGuard): we must check **who is calling**.
- **Outbound** (PulseGuard calls the customer's webhook URL): the customer must check **that it really was us**.

Inbound has two credentials, because a **person** and an **app** are different callers. A person logs in (dashboard, creating secrets, managing endpoints). The app then uses the key that person created. So the "login to set secrets" and the "dashboard" are the **same type**, as you said. The app's API key is its own type, because it is what every event call uses.

| # | Type | Direction | Who proves what | Credential | Used for | Status |
|---|---|---|---|---|---|---|
| 1 | **Person login** | inbound | A person proves who they are to us | Email + password, then a **JWT** with a role (`VIEWER` / `ADMIN` / `PLATFORM_ADMIN`) | Dashboard, creating and revoking API keys, managing endpoints and secrets, replay, settings | 🟡 today: shared admin login (Basic) for keys. JWT login ⬜ planned (Day 21) |
| 2 | **App API key** | inbound | A customer's app proves which customer it is | `Authorization: Bearer pg_live_...` | `POST /events` (and endpoint calls today) | ✅ built |
| 3 | **Webhook signature** | outbound | We prove to the receiver that the call is from us and wasn't changed | HMAC-SHA256 signature using the endpoint's `whsec_` secret | Every webhook we send | ⬜ planned (Day 12) |

### Overview

```mermaid
flowchart LR
    subgraph IN["INBOUND: they call us, we check WHO they are"]
        P["Person at the customer<br/>dashboard and management"]
        A["Customer's app<br/>the sender"]
    end
    PG(["PulseGuard"])
    subgraph OUT["OUTBOUND: we call them, THEY check it was us"]
        R["Customer's receiver URL<br/>the webhook endpoint"]
    end
    P -->|"1. login, then JWT"| PG
    A -->|"2. API key"| PG
    PG -->|"3. signed webhook, HMAC"| R
```

### Type 1: person login (JWT) ⬜ planned

```mermaid
sequenceDiagram
    actor U as Person
    participant D as Dashboard
    participant API as PulseGuard
    participant DB as Postgres
    U->>D: email and password
    D->>API: POST /auth/login
    API->>DB: find user, check bcrypt password hash
    API-->>D: access JWT (short) and refresh token (long)
    D->>API: GET /endpoints with Authorization Bearer JWT
    API->>API: JwtFilter checks signature and expiry, reads tenant and role
    alt role is allowed
        API-->>D: 200, data of this tenant only
    else role is too low
        API-->>D: 403
    end
    D->>API: POST /auth/refresh when the JWT expires
    API-->>D: new JWT and a rotated refresh token
```

Today, in place of this: a shared admin login (HTTP Basic) for `/api-keys`, with the tenant chosen by an `X-Tenant-Id` header (see [5.12](#512-temporary-admin-login)).

### Type 2: app API key ✅ built

```mermaid
flowchart TD
    A["App sends request<br/>Authorization: Bearer pg_live_...<br/>(bank backend: payment.succeeded)"] --> B{"Right shape?"}
    B -->|"no"| X["401, same body for every failure<br/>(wrong, unknown or revoked key)"]
    B -->|"yes"| C["Find the key by its public prefix<br/>Caffeine cache, then Postgres<br/>(prefix ab12cd34ef56)"]
    C --> D{"Hash of the key equals the stored hash?<br/>always compared, dummy hash if unknown"}
    D -->|"no"| X
    D -->|"yes"| E{"Key active?"}
    E -->|"revoked"| X
    E -->|"active"| F["AuthContext<br/>tenant, key id, rate limit<br/>(tenant = SafeBank)"]
    F --> G{"URL rule needs ROLE_API_CLIENT"}
    G -->|"wrong role"| Y["403"]
    G -->|"ok"| H["Controller uses auth.tenantId()<br/>every query filters by tenant<br/>(only SafeBank's data, then 202)"]
```

### Type 3: webhook signature ⬜ planned

```mermaid
sequenceDiagram
    participant W as PulseGuard worker
    participant DB as Postgres
    participant R as Customer receiver
    W->>DB: load the endpoint row
    W->>W: decrypt secret_enc with the master key (AES-GCM)
    W->>W: SSRF check on the URL
    W->>W: signature = HMAC-SHA256 of timestamp.body using the secret
    W->>R: POST url with header X-PulseGuard-Signature t=...,v1=...
    R->>R: recompute the HMAC with its own copy of whsec, compare in constant time
    R->>R: reject if the timestamp is older than about 5 minutes (replay)
    R-->>W: 2xx means delivered, anything else means retry
```

### One graph: how secrets are created and stored, and how a call is handled

Green = built. Yellow dashed = planned. Blue cylinders = where data is stored.

```mermaid
flowchart TB
    subgraph SETUP["A. SETUP (once): how secrets are created and stored"]
        ADM["Admin person logs in<br/>today: shared admin login<br/>planned: JWT with ADMIN role"]
        MKEY["POST /api-keys"]
        GKEY["Generate key pg_live_prefix_secret<br/>256 random bits from SecureRandom"]
        HKEY["SHA-256 hash of the key"]
        SHOW1["Full key shown ONCE<br/>to the customer's app"]
        APPC["Caller of POST /endpoints<br/>today: sender app with API key<br/>planned: admin with JWT"]
        MEP["POST /endpoints<br/>url and event types"]
        GSEC["Generate webhook secret<br/>whsec_random"]
        ESEC["Encrypt with AES-256-GCM<br/>random IV, master key from config"]
        SHOW2["Secret shown ONCE<br/>to the customer's receiver"]
        ADM --> MKEY --> GKEY
        GKEY --> HKEY
        GKEY --> SHOW1
        APPC --> MEP --> GSEC
        GSEC --> ESEC
        GSEC --> SHOW2
    end

    PGK[("Postgres api_key<br/>prefix and key_hash<br/>never the key")]
    PGE[("Postgres endpoint<br/>secret_enc<br/>never the plain secret")]
    HKEY --> PGK
    ESEC --> PGE

    subgraph INGEST["B. EVERY EVENT: how an incoming call is checked"]
        CALL["Sender app<br/>POST /api/v1/events<br/>Authorization: Bearer API key"]
        SHAPE{"Key shape ok?"}
        CACHE{"In Caffeine cache?<br/>60 s"}
        LOAD["Read api_key and the tenant limit<br/>from Postgres, then cache"]
        HASH{"Hash of key equals stored hash?<br/>dummy hash if prefix unknown"}
        ACTIVE{"Key active?"}
        CTX["AuthContext<br/>tenant, key id, rate limit"]
        ROLE{"ROLE_API_CLIENT?"}
        VALID{"Body valid?"}
        RATE{"Redis sliding window<br/>under the limit?"}
        IDEM{"Redis idempotency<br/>SET NX"}
        PUB["Publish to Kafka"]
        OK["202 Accepted<br/>X-RateLimit-Remaining"]
        E401["401<br/>same body for every failure"]
        E403["403"]
        E400["400 field errors"]
        E429["429 Retry-After"]
        E409["409 in progress"]
        D200["200 duplicate<br/>original eventId"]
        CALL --> SHAPE
        SHAPE -->|"no"| E401
        SHAPE -->|"yes"| CACHE
        CACHE -->|"hit"| HASH
        CACHE -->|"miss"| LOAD --> HASH
        HASH -->|"no"| E401
        HASH -->|"yes"| ACTIVE
        ACTIVE -->|"no"| E401
        ACTIVE -->|"yes"| CTX --> ROLE
        ROLE -->|"no"| E403
        ROLE -->|"yes"| VALID
        VALID -->|"no"| E400
        VALID -->|"yes"| RATE
        RATE -->|"over"| E429
        RATE -->|"ok"| IDEM
        IDEM -->|"in progress"| E409
        IDEM -->|"duplicate"| D200
        IDEM -->|"fresh"| PUB --> OK
    end
    PGK -.->|"read on a cache miss"| LOAD

    subgraph DELIVER["C. DELIVERY: how we call the customer"]
        WRK["Worker reads the Kafka message"]
        LOAD2["Load the endpoint row"]
        DEC["Decrypt secret_enc<br/>with the master key"]
        SSRF["SSRF check on the URL"]
        SIGN["HMAC-SHA256<br/>timestamp.body with the secret"]
        SEND["POST to the customer's URL<br/>X-PulseGuard-Signature"]
        RECV["Receiver recomputes the HMAC<br/>and checks the timestamp"]
        WRK --> LOAD2 --> DEC --> SSRF --> SIGN --> SEND --> RECV
    end
    PUB --> WRK
    PGE -.->|"read"| LOAD2
    SHOW2 -.->|"the receiver keeps its own copy"| RECV

    classDef built fill:#d1fae5,stroke:#059669,color:#064e3b
    classDef planned fill:#fef3c7,stroke:#d97706,color:#78350f,stroke-dasharray:5 5
    classDef store fill:#dbeafe,stroke:#2563eb,color:#1e3a8a
    class MKEY,GKEY,HKEY,SHOW1,MEP,GSEC,ESEC,SHOW2,CALL,SHAPE,CACHE,LOAD,HASH,ACTIVE,CTX,ROLE,VALID,RATE,IDEM,PUB,E401,E403,E400,E429,E409,D200,OK built
    class ADM,APPC,WRK,LOAD2,DEC,SSRF,SIGN,SEND,RECV planned
    class PGK,PGE store
```

How to read it:

1. **Part A runs once.** A person (admin) creates an API key. We store only its **hash** and its public **prefix**, and show the full key once. A webhook endpoint creates a `whsec_` secret. We store it **encrypted** (we need it back later to sign) and show it once.
2. **Part B runs on every event.** The key's shape is checked, then the key is looked up (cache first), the hash is compared, and only then do the role, the body check, the rate limit and idempotency run. Every failure on the key itself gives the same 401.
3. **Part C runs after we accept an event.** A worker decrypts the stored secret, signs the body, and calls the customer's URL. The receiver, which holds its own copy of the secret, recomputes the signature to check it.

Why part A stores the two secrets differently: the API key is only ever **checked**, so a one-way hash is enough. The webhook secret must be **used** to sign, so it has to be recoverable, which means encryption.

---

## 2. Big picture

Two words people mix up:

- **Authentication** = *who are you?* (prove your identity)
- **Authorization** = *what are you allowed to do?* (permissions)

PulseGuard has two kinds of callers:

| Caller | Proves identity with | Allowed to call | Status |
|---|---|---|---|
| **Sender app** (a server sending events) | API key: `Authorization: Bearer pg_live_...` | `/api/v1/events`, `/api/v1/endpoints/**` | ✅ |
| **Admin** (managing API keys) | HTTP Basic, one shared login | `/api/v1/api-keys/**` | 🟡 temporary |
| **Dashboard user** (a person) | JWT after email and password login | everything in the UI, by role | ⬜ planned |

**Multi-tenant** means many customers share one system. The core rule of all the security work is: **a tenant must only ever see its own data.**

---

## 3. What is built vs planned

| # | Area | Status | Where |
|---|---|---|---|
| 1 | API key generation (random, shown once, hash stored) | ✅ | [`ApiKeyService.create`](../src/main/java/com/pulseguard/backend/service/ApiKeyService.java#L31) |
| 2 | Hashing and constant-time compare | ✅ | [`ApiKeyHasher`](../src/main/java/com/pulseguard/backend/security/ApiKeyHasher.java#L10) |
| 3 | API key auth filter | ✅ | [`ApiKeyAuthFilter`](../src/main/java/com/pulseguard/backend/security/ApiKeyAuthFilter.java#L31) |
| 4 | Caller identity object | ✅ | [`AuthContext`](../src/main/java/com/pulseguard/backend/security/AuthContext.java) |
| 5 | URL rules, stateless, CSRF off | ✅ | [`SecurityConfig`](../src/main/java/com/pulseguard/backend/config/SecurityConfig.java#L17) |
| 6 | 401 / 403 as `problem+json` | ✅ | [`ProblemDetailSecurityHandler`](../src/main/java/com/pulseguard/backend/security/ProblemDetailSecurityHandler.java#L15) |
| 7 | Tenant isolation in every query | ✅ | [`EndpointService.findOwned`](../src/main/java/com/pulseguard/backend/service/EndpointService.java#L78) |
| 8 | Timing-attack protection | ✅ | [`ApiKeyAuthFilter`](../src/main/java/com/pulseguard/backend/security/ApiKeyAuthFilter.java#L49) |
| 9 | Key lookup cache (60 s) + revoke eviction | ✅ | [`ApiKeyLookup`](../src/main/java/com/pulseguard/backend/security/ApiKeyLookup.java#L67) |
| 10 | Revoke key | ✅ | [`ApiKeyService.revoke`](../src/main/java/com/pulseguard/backend/service/ApiKeyService.java#L54) |
| 11 | Webhook secret encryption (AES-256-GCM) | ✅ | [`SecretCipher`](../src/main/java/com/pulseguard/backend/security/SecretCipher.java#L23) |
| 12 | Admin login for key management | 🟡 | [`application.properties`](../src/main/resources/application.properties#L22) |
| 13 | Idempotency keys scoped by tenant | ✅ | [`RedisIdempotencyStore`](../src/main/java/com/pulseguard/backend/redis/RedisIdempotencyStore.java#L79) |
| 14 | JWT login, refresh, roles | ⬜ | Day 21 |
| 15 | Per-tenant rate limit (429) | ✅ | [`RedisSlidingWindowLimiter`](../src/main/java/com/pulseguard/backend/redis/RedisSlidingWindowLimiter.java), [`rate_limit.lua`](../src/main/resources/scripts/rate_limit.lua) |
| 16 | HMAC signing of outgoing webhooks | ⬜ | Day 12 |
| 17 | SSRF protection, payload size limit | ⬜ | see [HLD 7.10](HLD.md#710-security) |

---

## 4. Journey of one request

Example: `GET /api/v1/endpoints?limit=50` with `Authorization: Bearer pg_live_ab12cd34ef56_<64 hex>`.

```
 Client
   │  Authorization: Bearer pg_live_<prefix>_<secret>
   ▼
┌───────────────────────────────────────────────────────────────┐
│ Spring Security filter chain (SecurityConfig)                 │
│                                                               │
│  1. ApiKeyAuthFilter                                          │
│     a. header starts with "Bearer "?   no → skip (no login)   │
│     b. key matches the format regex?   no → skip (no login)   │
│     c. ApiKeyLookup.find(prefix)  ← Caffeine cache, then DB   │
│     d. hash(key) == stored hash?  (always run, constant time) │
│     e. found AND hash ok AND active?   no → skip (no login)   │
│     f. recordUse (≤ 1 DB write/min)                           │
│     g. SecurityContext ← AuthContext(tenant, key, rate limit) │
│                                                               │
│  2. URL rules (authorizeHttpRequests)                         │
│     /api/v1/** needs ROLE_API_CLIENT                          │
│       no login        → 401 problem+json                      │
│       wrong role      → 403 problem+json                      │
└───────────────────────────────────────────────────────────────┘
   │ allowed
   ▼
 Controller   list(@AuthenticationPrincipal AuthContext auth, ...)
   │  auth.tenantId()
   ▼
 Service      endpointService.list(tenantId, limit, cursor)
   │
   ▼
 Repository   ... WHERE tenant_id = :tenantId ...
```

Key idea: **the filter never rejects.** It only logs a caller in when everything checks out. If it does not log anyone in, the URL rules produce the 401. This keeps all error responses in one place.

---

## 5. Built: each piece in detail

### 5.1 API key design

A key looks like this:

```
pg_live_  ab12cd34ef56  _  <64 hex characters>
 ^^^^^^^  ^^^^^^^^^^^^     ^^^^^^^^^^^^^^^^^^^^
 label    prefix (12 hex)  secret (256 random bits)
          NOT secret
```

- **Prefix** is a public ID. It lets us find the row with an indexed lookup (`UNIQUE` constraint on `prefix`, see [`V1__create_tables.sql`](../src/main/resources/db/migration/V1__create_tables.sql#L13)). The list API shows it, so users can tell keys apart.
- **Secret** is 32 random bytes from `SecureRandom`, so it can't be guessed.
- **Only the hash is stored** (`key_hash`, SHA-256). If the database leaks, the attacker gets hashes, not working keys.

**Why SHA-256 and not bcrypt?** bcrypt is slow on purpose because passwords are short and guessable. An API key has 256 bits of randomness, so brute force is impossible even with a fast hash. A slow hash would only add delay to every request.

### 5.2 Creating a key (show once)

[`ApiKeyService.create`](../src/main/java/com/pulseguard/backend/service/ApiKeyService.java#L31):

```java
String prefix = randomHex(6);      // 12 hex chars, not secret: used to find the row quickly
String secret = randomHex(32);     // 64 hex chars = 256 random bits
String fullKey = "pg_live_" + prefix + "_" + secret;
apiKey.setKeyHash(ApiKeyHasher.hash(fullKey));   // only the hash is stored, never the key
...
return ApiKeyResponse.from(saved, fullKey);      // the full key leaves the system here, once
```

The full key is in this one response only. The list endpoint ([`ApiKeyService.list`](../src/main/java/com/pulseguard/backend/service/ApiKeyService.java#L47)) never returns it. If the user loses it, they create a new key. We can't recover it, because we never stored it.

### 5.3 The filter: `ApiKeyAuthFilter`

File: [`ApiKeyAuthFilter.java`](../src/main/java/com/pulseguard/backend/security/ApiKeyAuthFilter.java). It extends `OncePerRequestFilter`, so it runs once per request.

**Step 1. Read the header** ([line 31](../src/main/java/com/pulseguard/backend/security/ApiKeyAuthFilter.java#L31)):

```java
String header = request.getHeader(HttpHeaders.AUTHORIZATION);
if (header != null && header.startsWith("Bearer ")) {
    authenticate(header.substring(BEARER_PREFIX.length()).trim());
}
chain.doFilter(request, response);   // always continue; no login set = 401 later
```

A `Basic ...` header (admin login) does not start with `Bearer `, so this filter skips it and the admin path works separately.

**Step 2. Check the shape first** ([line 41](../src/main/java/com/pulseguard/backend/security/ApiKeyAuthFilter.java#L41)):

```java
Pattern KEY_FORMAT = "^pg_live_([0-9a-f]{12})_[0-9a-f]{64}$"
if (!matcher.matches()) return;   // junk is dropped before any database call
```

This protects the database from garbage, and it also means random input costs us almost nothing.

**Step 3. Look up by prefix** ([line 47](../src/main/java/com/pulseguard/backend/security/ApiKeyAuthFilter.java#L47)): cache first, then database (see [5.9](#59-caffeine-cache-for-key-lookup)).

**Step 4. Compare hashes, always** ([line 49-53](../src/main/java/com/pulseguard/backend/security/ApiKeyAuthFilter.java#L49)):

```java
byte[] expectedHash = found.map(CachedKey::keyHash).orElse(DUMMY_HASH);   // unknown prefix? compare against a dummy
boolean hashMatches = ApiKeyHasher.matches(rawKey, expectedHash);
if (found.isEmpty() || !hashMatches || !found.get().active()) return;
```

**Step 5. Log the caller in** ([line 62-65](../src/main/java/com/pulseguard/backend/security/ApiKeyAuthFilter.java#L62)):

```java
AuthContext context = new AuthContext(apiKey.tenantId(), apiKey.id(), apiKey.ratePerMinute());
SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
        context, null, List.of(new SimpleGrantedAuthority("ROLE_API_CLIENT"))));
```

The token has three parts: the **principal** (who: our `AuthContext`), the **credentials** (`null`, not needed after the check), and the **authority** (`ROLE_API_CLIENT`, what the URL rules check).

### 5.4 `AuthContext` and `@AuthenticationPrincipal`

[`AuthContext`](../src/main/java/com/pulseguard/backend/security/AuthContext.java) is a Java `record`, so it is immutable. Nothing later in the request can change the tenant.

```java
public record AuthContext(UUID tenantId, UUID apiKeyId, int ratePerMinute) {}
```

Controllers receive it with one annotation, for example [`EndpointController.list`](../src/main/java/com/pulseguard/backend/controller/EndpointController.java#L35):

```java
public PageResponse<EndpointResponse> list(@AuthenticationPrincipal AuthContext auth, ...) {
    return endpointService.list(auth.tenantId(), limit, cursor);
}
```

Spring reads `SecurityContextHolder.getContext().getAuthentication().getPrincipal()` and passes it in. The same pattern is in [`EventController.ingest`](../src/main/java/com/pulseguard/backend/controller/EventController.java#L19).

### 5.5 URL rules: `SecurityConfig`

File: [`SecurityConfig.java`](../src/main/java/com/pulseguard/backend/config/SecurityConfig.java#L17).

```java
http
  .csrf(csrf -> csrf.disable())                                              // L21
  .sessionManagement(s -> s.sessionCreationPolicy(STATELESS))                // L22
  .authorizeHttpRequests(auth -> auth
      .requestMatchers("/actuator/health", "/error").permitAll()             // L24
      .requestMatchers("/api/v1/api-keys/**").hasRole("ADMIN")               // L25
      .requestMatchers("/api/v1/**").hasRole("API_CLIENT")                   // L26
      .anyRequest().denyAll())                                               // L27
  .addFilterBefore(new ApiKeyAuthFilter(apiKeyLookup), BasicAuthenticationFilter.class)   // L28
  .httpBasic(basic -> basic.authenticationEntryPoint(problems))              // L29
  .exceptionHandling(e -> e.authenticationEntryPoint(problems).accessDeniedHandler(problems));   // L30
```

What each line means:

| Setting | Why |
|---|---|
| `csrf().disable()` | CSRF attacks abuse browser cookies. We use no cookies, only a header token, so CSRF doesn't apply. |
| `STATELESS` | No server session. Every request must carry its own key. This also makes scaling to many servers easy. |
| `permitAll` for `/actuator/health`, `/error` | Health checks must work without a login. Other actuator URLs are **not** public (a test checks this). |
| **Rule order matters** | Spring uses the **first** match. The specific `/api/v1/api-keys/**` rule must come before the general `/api/v1/**` rule, or key management would need the wrong role. |
| `anyRequest().denyAll()` | Safe default: anything we did not list is blocked. A forgotten URL stays closed. |
| `addFilterBefore(..., BasicAuthenticationFilter.class)` | Our filter runs before Spring's Basic filter. |

### 5.6 401 vs 403

File: [`ProblemDetailSecurityHandler`](../src/main/java/com/pulseguard/backend/security/ProblemDetailSecurityHandler.java#L15). One class does both jobs.

| Code | Meaning | When | Method |
|---|---|---|---|
| **401** Unauthorized | "I don't know who you are" | no key, bad key, revoked key | [`commence`](../src/main/java/com/pulseguard/backend/security/ProblemDetailSecurityHandler.java#L18) |
| **403** Forbidden | "I know who you are, but you can't do this" | admin login on the data API, API key on key management | [`handle`](../src/main/java/com/pulseguard/backend/security/ProblemDetailSecurityHandler.java#L25) |

Details:

- Body is `application/problem+json` (RFC 7807), the same style as the rest of our errors ([`GlobalExceptionHandler`](../src/main/java/com/pulseguard/backend/exception/GlobalExceptionHandler.java)).
- The 401 also sends `WWW-Authenticate: Bearer`, which tells clients how to authenticate.
- **The 401 message is always the same**: "Missing or invalid credentials". It does not say "unknown key" or "revoked". Attackers must not learn which part was wrong.

### 5.7 Tenant isolation

The rule: **the tenant comes from the key, never from the request.**

1. The tenant ID is read from the database row of the key ([`ApiKeyAuthFilter` line 62](../src/main/java/com/pulseguard/backend/security/ApiKeyAuthFilter.java#L62)).
2. Controllers pass `auth.tenantId()` down. There is no `tenantId` field in any request body, path or query for the data API. A test sends a fake `X-Tenant-Id` header and checks it is ignored.
3. **Every query includes the tenant**:

```java
// EndpointRepository.java
Optional<Endpoint> findByIdAndTenantId(UUID id, UUID tenantId);     // L20
List<Endpoint> findByTenantIdOrderByCreatedAtDescIdDesc(...);        // L23, list
// findPageAfter: WHERE e.tenantId = :tenantId AND ...               // L26-32, next pages
```

4. **One helper** loads single rows, [`EndpointService.findOwned`](../src/main/java/com/pulseguard/backend/service/EndpointService.java#L78), and get/update/delete all use it:

```java
private Endpoint findOwned(UUID tenantId, UUID id) {
    return endpointRepository.findByIdAndTenantId(id, tenantId)
            .orElseThrow(() -> new NotFoundException("Endpoint not found"));
}
```

**Special case: another tenant's row returns 404, not 403.** A 403 would tell an attacker "this ID exists, it's just not yours". A 404 leaks nothing. Revoking someone else's API key behaves the same way ([`ApiKeyService.revoke`](../src/main/java/com/pulseguard/backend/service/ApiKeyService.java#L54)).

Cursor pagination is also safe: a forged cursor can only choose a position, and the `tenant_id` filter still applies ([EndpointCursor](../src/main/java/com/pulseguard/backend/util/EndpointCursor.java)).

### 5.8 Timing attacks

A **timing attack** measures how long a check takes to learn secrets. Three defences:

| Defence | Where | Why |
|---|---|---|
| Compare **hashes** with `MessageDigest.isEqual` | [`ApiKeyHasher.matches`](../src/main/java/com/pulseguard/backend/security/ApiKeyHasher.java#L18) | `isEqual` always takes the same time. Also, the attacker's input is hashed first, so they can't choose the bytes being compared. |
| **Dummy hash** for unknown prefixes | [`ApiKeyAuthFilter` line 23 and 52](../src/main/java/com/pulseguard/backend/security/ApiKeyAuthFilter.java#L23) | "Unknown prefix" and "wrong secret" do the same work, so they can't be told apart by speed. |
| **Identical 401 body** | [`ProblemDetailSecurityHandler`](../src/main/java/com/pulseguard/backend/security/ProblemDetailSecurityHandler.java#L18) | Nothing in the response reveals the reason. A test compares the bodies. |

```java
// BAD: stops at the first different character, so timing leaks information
key.equals(stored)
// GOOD: always takes the same time
MessageDigest.isEqual(hash(fullKey), storedHash)
```

When I added the cache I re-checked this: a cache hit or miss changes how fast the **row is fetched**, but the compare still runs the same way on every path. The prefix itself is not secret (the list API shows it), so knowing "this prefix was recently used" gives an attacker nothing.

### 5.9 Caffeine cache for key lookup

Without a cache, every request runs `SELECT ... WHERE prefix = ?`. At thousands of requests per second that is thousands of identical queries.

File: [`ApiKeyLookup`](../src/main/java/com/pulseguard/backend/security/ApiKeyLookup.java).

| Setting | Value | Why |
|---|---|---|
| Known keys | [60 s](../src/main/java/com/pulseguard/backend/security/ApiKeyLookup.java#L23) | A short life limits how stale the data can get |
| Unknown prefixes ("negative cache") | [5 s](../src/main/java/com/pulseguard/backend/security/ApiKeyLookup.java#L24) | A flood of made-up keys hits the database once per prefix, not once per request |
| Max entries | [10,000](../src/main/java/com/pulseguard/backend/security/ApiKeyLookup.java#L25) | Random prefixes can never fill the memory |

Flow of [`find`](../src/main/java/com/pulseguard/backend/security/ApiKeyLookup.java#L67):

```
find(prefix)
  ├─ in "unknown" cache?  → empty (no DB)
  ├─ in key cache?        → return it (no DB)
  └─ else query DB once   → found: cache it 60 s
                            not found: remember "unknown" for 5 s
```

Two details worth mentioning:

- **I cache a small immutable copy** (`CachedKey`: id, tenant, hash, active), not the JPA entity. The entity is mutable and detached from its database session, which is risky to share between threads.
- **`last_used_at` is written at most once a minute** per key, even under heavy load ([`recordUse`](../src/main/java/com/pulseguard/backend/security/ApiKeyLookup.java#L87)). It uses `compareAndSet`, so if 50 requests arrive together, exactly one wins and writes.

### 5.10 Revoking a key

[`ApiKeyService.revoke`](../src/main/java/com/pulseguard/backend/service/ApiKeyService.java#L54):

```java
apiKey.setActive(false);   // not deleted: the row stays for history, the key just stops working
evictFromCacheAfterCommit(apiKey.getPrefix());
```

- **Soft delete.** The row stays for audit history. Only `active` flips to `false`.
- **Cache eviction happens after the transaction commits** ([`evictFromCacheAfterCommit`](../src/main/java/com/pulseguard/backend/service/ApiKeyService.java#L63)). If I evicted before the commit, a request in the small gap could re-read the still-active row and cache it again for 60 s. That would make revoke not work.
- **Result:** revoke works immediately on this server.

### 5.11 Encrypting webhook secrets at rest

Each webhook endpoint has a **signing secret** (`whsec_...`). Unlike an API key, we **must read it back later** to sign outgoing webhooks. So we can't hash it. We **encrypt** it.

| | API key | Webhook secret |
|---|---|---|
| Need the original again? | No, only to check a match | **Yes**, to sign payloads |
| Protection | **Hash** (one way) | **Encrypt** (two way, needs a key) |
| Class | [`ApiKeyHasher`](../src/main/java/com/pulseguard/backend/security/ApiKeyHasher.java) | [`SecretCipher`](../src/main/java/com/pulseguard/backend/security/SecretCipher.java) |

[`SecretCipher`](../src/main/java/com/pulseguard/backend/security/SecretCipher.java#L23) uses **AES-256-GCM**:

- A **new random IV** for every encryption ([line 43](../src/main/java/com/pulseguard/backend/security/SecretCipher.java#L43)). Reusing an IV breaks GCM security.
- GCM adds a **16-byte authentication tag**, so any tampering with the stored bytes makes decryption fail ([line 76](../src/main/java/com/pulseguard/backend/security/SecretCipher.java#L76)).
- Stored layout: `[1 byte key version][12 byte IV][ciphertext + tag]`. The **version byte** lets us rotate the master key later.
- The master key comes from config ([`pulseguard.crypto.secret-key`](../src/main/resources/application.properties#L28)), 32 bytes in base64. The constructor refuses any other length ([line 34](../src/main/java/com/pulseguard/backend/security/SecretCipher.java#L34)).
- Used in [`EndpointService.create`](../src/main/java/com/pulseguard/backend/service/EndpointService.java#L95). The plain secret is returned **once** in the create response, and never again (get and list don't include it).

### 5.12 Temporary admin login

Key management needs *some* protection before JWT login exists. Right now:

- One shared login set in [`application.properties`](../src/main/resources/application.properties#L22) (`admin` / `admin123`), using HTTP Basic.
- Rule: [`/api/v1/api-keys/**` needs `ROLE_ADMIN`](../src/main/java/com/pulseguard/backend/config/SecurityConfig.java#L25).
- The caller says which tenant with an [`X-Tenant-Id` header](../src/main/java/com/pulseguard/backend/controller/ApiKeyController.java#L23). This is fine for an admin tool, but it is exactly why it is **temporary**.
- **The two worlds are separated.** Admin login can't call the data API (403), and an API key can't manage keys (403). Both are tested.

### 5.13 Input checks on the event API

[`EventController`](../src/main/java/com/pulseguard/backend/controller/EventController.java#L18) and [`EventRequest`](../src/main/java/com/pulseguard/backend/dto/request/EventRequest.java):

- `@Valid` + `@NotBlank @Size(max = 100) type` and `@NotNull payload`. A bad body gives a **400** with a per-field error map.
- Broken JSON gives a 400, not a 500.
- Unexpected errors return a generic "Something went wrong". The real error is only logged ([`GlobalExceptionHandler`](../src/main/java/com/pulseguard/backend/exception/GlobalExceptionHandler.java#L45)), so internals never leak.

### 5.14 Idempotency keys (tenant scoped)

Not login, but part of safe ingestion. [`RedisIdempotencyStore`](../src/main/java/com/pulseguard/backend/redis/RedisIdempotencyStore.java):

- Redis key is `idem:{tenantId}:{key}`, so two tenants can send the same `Idempotency-Key` without clashing or seeing each other's results.
- `SET ... NX EX` is one atomic step, so two simultaneous requests can't both win.
- Every key has a TTL, so a crash can't lock a key forever.

---

## 6. Special cases table

| Situation | What happens | Why |
|---|---|---|
| No `Authorization` header | **401** | no login set, URL rule says "needs role" |
| `Authorization: Bearer garbage` | **401**, no DB call | regex rejects the shape first |
| Right shape, prefix doesn't exist | **401**, same body | dummy hash compare, same time and same response |
| Right prefix, wrong secret | **401**, same body | hash mismatch |
| Revoked key | **401** | `active = false`; cache evicted after commit |
| Valid key, calling `/api/v1/endpoints` | **200** | has `ROLE_API_CLIENT` |
| Valid key, calling `/api/v1/api-keys` | **403** | logged in, wrong role |
| Admin Basic login, calling `/api/v1/endpoints` | **403** | admin is not an API client |
| Wrong admin password | **401** problem+json | Basic filter fails, our entry point answers |
| `Authorization: Basic ...` header | our filter skips it | it only handles `Bearer ` |
| Valid key reads another tenant's endpoint id | **404** | query includes tenant; no hint that the ID exists |
| Valid key sends a fake `X-Tenant-Id` header | ignored | tenant comes from the key |
| Valid key, URL that doesn't exist | **404** | security does not hide real 404s |
| `/actuator/health` | **200** public | needed by health checks |
| `/actuator/env` | **401** | not public |
| URL outside our rules | denied | `anyRequest().denyAll()` |
| 50 requests with one key at once | 1 DB write for `last_used_at` | `compareAndSet` |
| 10,000 requests with random fake keys | DB hit once per prefix per 5 s, memory capped | negative cache + max size |
| Key revoked, then used right away | **401** | evicted after commit |
| Key changed directly in the DB (bypassing the app) | old value for up to 60 s | accepted trade-off, documented by a test |
| Garbage pagination cursor | **400** | decode fails safely |
| Same `Idempotency-Key`, other tenant | independent | tenant is part of the Redis key |

---

## 7. Planned (not built yet)

These are in [`work_progress.md`](work_progress.md) and [`APIs.md`](APIs.md). I'd describe them as the design, not as done.

### 7.1 JWT login for the dashboard (Day 21)

```
POST /api/v1/auth/login    email + password → access token (short) + refresh token (long)
POST /api/v1/auth/refresh  refresh token → new access token
GET  /api/v1/auth/me       current user, tenant, role
```

- A **`JwtFilter`** sits next to `ApiKeyAuthFilter`. It reads a JWT, checks the signature and expiry, and builds the **same `AuthContext`**, so controllers don't change.
- **Access token is short** (minutes), so a stolen one expires fast. **Refresh token is long** and is **rotated** on use, so a stolen refresh token can be detected.
- Passwords are stored with a slow hash (**bcrypt**), because unlike API keys they are short and guessable.
- This replaces the shared admin login and the `X-Tenant-Id` header: the tenant will come from the JWT.

### 7.2 Roles

| Role | Can do |
|---|---|
| `VIEWER` | read only |
| `ADMIN` | change settings, replay deliveries, manage keys |
| `PLATFORM_ADMIN` | the platform owner: all tenants, create tenants, set rate limits |

Checked with the same `hasRole(...)` rules in `SecurityConfig` (or `@PreAuthorize`).

### 7.3 ✅ Per-tenant rate limiting (now built, Day 8)

Built. A Redis sorted set and a Lua script ([`rate_limit.lua`](../src/main/resources/scripts/rate_limit.lua)) make the check atomic across servers. Over the limit returns **429** with `Retry-After` and `X-RateLimit-Remaining`. The limit is the tenant's `rate_per_minute` (default 6000), cached with the API key and carried in `AuthContext.ratePerMinute`. Full details are in [`redis.md`](redis.md#9-use-case-2-rate-limiter). Still planned: fail-open behaviour when Redis is down.

### 7.4 Outgoing webhook signing (Day 12)

Header `X-PulseGuard-Signature: t=<timestamp>,v1=<HMAC-SHA256(timestamp + "." + body)>` using the decrypted endpoint secret. The timestamp is part of the signed text, so receivers can reject **replayed** old messages (older than about 5 minutes).

### 7.5 Other items from the threat table ([HLD 7.10](HLD.md#710-security))

- **SSRF protection:** a tenant must not register `http://169.254.169.254/`. Resolve DNS at send time, block private and loopback ranges, https only in production, no redirects.
- **Payload size limit:** about 256 KB max body and a JSON depth limit (the 413 case).

---

## 8. Decisions and trade-offs

| Decision | Why | Cost |
|---|---|---|
| API key = prefix + secret | Fast indexed lookup without leaking the secret | Prefix is visible (fine, it's an ID) |
| SHA-256, not bcrypt, for keys | 256-bit random keys can't be brute forced; stays fast on the hot path | Not suitable for human passwords (those will use bcrypt) |
| Hash keys, but **encrypt** webhook secrets | We never need the key back; we do need the webhook secret back | Encryption needs a master key to protect |
| Filter doesn't reject, only logs in | All 401/403 handling lives in one place | Need to know the pattern |
| Same 401 for every failure | No information for attackers | Harder for a client to debug (they check key and header) |
| 404 for other tenants' rows | Doesn't reveal that an ID exists | A user can't tell "missing" from "not mine" |
| Stateless + no CSRF | Token header, no cookies; scales across servers | Every request does the key check (the cache handles the cost) |
| 60 s cache | Fewer DB reads on the hot path | A change made outside the app takes up to 60 s to show |
| Evict after commit | Closes the gap where a stale row could be re-cached | Slightly more code |
| `denyAll` default | A forgotten URL is closed, not open | Must add a rule for every new area |
| Soft-delete keys | Keeps audit history | Rows are never removed |
| `ddl-auto=validate` + Flyway | Schema is changed only by reviewed migrations | Must write a migration for each change |

---

## 9. Known gaps

Say these yourself before the interviewer finds them. It shows you understand the limits.

1. **Admin login is shared and temporary** (`admin` / `admin123`), and the tenant is chosen with a header. JWT login fixes this.
2. **Secrets in `application.properties`** (DB password, admin password, master key) are for local development. Production must use environment variables or a secrets manager (the file's comment says this for the master key).
3. **The cache is per server.** With several instances, a revoke clears the cache only on the server that handled it; others may accept the key for up to 60 s. Fix: broadcast the eviction (for example through Redis pub/sub) or lower the TTL.
4. **The rate limiter has no Redis-down fallback yet.** If Redis is unreachable, event requests fail instead of failing open.
5. **No payload size limit or SSRF protection yet.**
6. **No key expiry or per-key scopes.** A key can do everything an API client can.
7. **Idempotency marker can be stolen after its TTL** if processing takes longer than the 5-minute in-progress TTL. A fix needs an owner token and a Lua script.
8. **No audit log** of who created or revoked which key (only `last_used_at` and the soft-deleted row).

---

## 10. Tests that prove it

Run with Docker started: `./mvnw test`.

| What | Test |
|---|---|
| No credentials → 401 problem+json with `WWW-Authenticate` | [`noCredentialsGivesProblemJson401`](../src/test/java/com/pulseguard/backend/api/SecurityApiTest.java#L22) |
| Wrong-shape keys rejected | [`keysInTheWrongShapeAreRejected`](../src/test/java/com/pulseguard/backend/api/SecurityApiTest.java#L32) |
| Unknown prefix rejected | [`wellFormedButUnknownKeyIsRejected`](../src/test/java/com/pulseguard/backend/api/SecurityApiTest.java#L40) |
| Wrong secret rejected | [`realPrefixWithWrongSecretIsRejected`](../src/test/java/com/pulseguard/backend/api/SecurityApiTest.java#L48) |
| Revoked key stops working at once | [`revokedKeyIsRejected`](../src/test/java/com/pulseguard/backend/api/SecurityApiTest.java#L57) |
| Cache trade-off is real and documented | [`keyLookupIsCachedSoADirectDbChangeIsNotSeenUntilTheTtlEnds`](../src/test/java/com/pulseguard/backend/api/SecurityApiTest.java#L72) |
| Every failure looks the same | [`everyKindOfFailureLooksTheSameFromOutside`](../src/test/java/com/pulseguard/backend/api/SecurityApiTest.java#L83) |
| Valid key works and `last_used_at` is set | [`validKeyWorksAndIsRecordedAsUsed`](../src/test/java/com/pulseguard/backend/api/SecurityApiTest.java#L104) |
| Admin can't call the data API (403) | [`adminLoginCannotCallTheDataApi`](../src/test/java/com/pulseguard/backend/api/SecurityApiTest.java#L127) |
| API key can't manage keys (403) | [`apiKeyCannotManageApiKeys`](../src/test/java/com/pulseguard/backend/api/SecurityApiTest.java#L135) |
| Health is public, other actuator is not | [`healthCheckIsPublic`](../src/test/java/com/pulseguard/backend/api/SecurityApiTest.java#L168), [`otherActuatorEndpointsAreNotPublic`](../src/test/java/com/pulseguard/backend/api/SecurityApiTest.java#L173) |
| Only the hash is stored | [`onlyTheHashIsStoredNeverTheKey`](../src/test/java/com/pulseguard/backend/api/ApiKeyApiTest.java#L51) |
| List never shows the key again | [`listNeverShowsTheKeyAgain`](../src/test/java/com/pulseguard/backend/api/ApiKeyApiTest.java#L65) |
| Tenant comes from the key, not a header | [`theTenantComesFromTheKeyNotFromAnyHeader`](../src/test/java/com/pulseguard/backend/api/EndpointApiTest.java#L98) |
| Other tenant can't read, patch or delete | [`anotherTenantCannotReadMyEndpoint`](../src/test/java/com/pulseguard/backend/api/EndpointApiTest.java#L125), [`...Patch...`](../src/test/java/com/pulseguard/backend/api/EndpointApiTest.java#L225), [`...Delete...`](../src/test/java/com/pulseguard/backend/api/EndpointApiTest.java#L252) |
| Webhook secret stored encrypted | [`secretIsStoredEncryptedAndCanBeDecrypted`](../src/test/java/com/pulseguard/backend/api/EndpointApiTest.java#L43) |
| Cache hits, negative cache, eviction, one `last_used` write | [`ApiKeyLookupTest`](../src/test/java/com/pulseguard/backend/security/ApiKeyLookupTest.java) |
| Cipher round trip and tamper detection | [`SecretCipherTest`](../src/test/java/com/pulseguard/backend/security/SecretCipherTest.java) |
| Idempotency: duplicate, in-progress, 20 threads, tenant scope | [`RedisIdempotencyStoreTest`](../src/test/java/com/pulseguard/backend/redis/RedisIdempotencyStoreTest.java) |

---

## 11. Interview script: minute by minute

Plan for about 25 minutes. Each block says **what to say** and **what to open**.

**0:00 - 2:00 · The goal and the threat**
Say the [60-second pitch](#1-the-60-second-pitch). Then: "The main risk in a multi-tenant system is one customer reading another's data, so tenant isolation shaped every decision."

**2:00 - 5:00 · Two kinds of callers**
Show the [table in section 2](#2-big-picture). Explain authentication vs authorization in one sentence each. Say which parts are built and which are planned (be clear and honest).

**5:00 - 8:00 · Designing the API key**
Open [`ApiKeyService.create`](../src/main/java/com/pulseguard/backend/service/ApiKeyService.java#L31). Explain prefix and secret, `SecureRandom`, show once, hash only. Answer "why not bcrypt?" yourself ([5.1](#51-api-key-design)).

**8:00 - 13:00 · Walk one request through the filter**
Open [`ApiKeyAuthFilter`](../src/main/java/com/pulseguard/backend/security/ApiKeyAuthFilter.java#L31) and go step 1 to 5 using the [diagram in section 4](#4-journey-of-one-request). Stress: "the filter never rejects, it only logs in; the URL rules decide 401 or 403."

**13:00 - 16:00 · URL rules and error responses**
Open [`SecurityConfig`](../src/main/java/com/pulseguard/backend/config/SecurityConfig.java#L17). Explain stateless, CSRF off, rule order, `denyAll`. Then [`ProblemDetailSecurityHandler`](../src/main/java/com/pulseguard/backend/security/ProblemDetailSecurityHandler.java#L15): 401 vs 403 and the identical body.

**16:00 - 19:00 · Tenant isolation**
Open [`EndpointController.list`](../src/main/java/com/pulseguard/backend/controller/EndpointController.java#L35), then [`EndpointService.findOwned`](../src/main/java/com/pulseguard/backend/service/EndpointService.java#L78). Say "tenant from the key, in every query, 404 not 403."

**19:00 - 21:00 · Timing attacks**
Section [5.8](#58-timing-attacks). Show the dummy hash and `isEqual`. Keep it short.

**21:00 - 24:00 · Cache and revoke**
Open [`ApiKeyLookup`](../src/main/java/com/pulseguard/backend/security/ApiKeyLookup.java#L67). Explain 60 s, the negative cache, the memory cap, and **evict after commit** ([5.10](#510-revoking-a-key)). Mention the multi-server trade-off before they ask.

**24:00 - 25:00 · What's next**
"Next is JWT login with roles and refresh rotation, then rate limiting and HMAC signing." End with the [known gaps](#9-known-gaps) you would fix first.

**Spare material if there's time:** [secret encryption](#511-encrypting-webhook-secrets-at-rest) (hash vs encrypt), [idempotency](#514-idempotency-keys-tenant-scoped), and the [tests](#10-tests-that-prove-it).

---

## 12. Likely questions and short answers

**Why hash API keys?** If the database leaks, the attacker gets hashes, not working keys. Same reason passwords are hashed.

**Why not bcrypt for API keys?** The key has 256 random bits, so guessing is impossible even with a fast hash. bcrypt would only slow every request. Passwords are different (short, guessable), so those will use bcrypt.

**What is the prefix for?** A fast indexed lookup, so I don't hash-compare against every key. It is public and not a secret.

**What is a timing attack, and how do you stop it?** Measuring response time to learn secrets. I compare hashes with `MessageDigest.isEqual` (constant time), I always compare even for unknown prefixes (dummy hash), and every failure returns the same 401 body.

**What is the difference between 401 and 403?** 401: I don't know who you are. 403: I know who you are, but you aren't allowed.

**Why 404 and not 403 for another tenant's data?** A 403 confirms the resource exists. A 404 reveals nothing.

**How do you guarantee tenant isolation?** The tenant comes from the key, never from the request. Every repository method filters by `tenant_id`. Single-row access goes through one helper (`findOwned`). Tests prove another tenant gets 404 on read, patch and delete.

**Why is CSRF disabled?** CSRF abuses browser cookies that are sent automatically. We use no cookies, only an `Authorization` header that a malicious page can't add.

**Why stateless?** No server session, so any server can answer any request, and scaling is simple.

**What if a key is leaked?** Revoke it. `active` becomes false and the cache entry is evicted after the commit, so it stops working immediately on that server (and within 60 s elsewhere).

**Why evict after commit, not before?** Evicting before could let a request re-read the old active row and cache it again, which would undo the revoke.

**What's the downside of the cache?** Up to 60 s of staleness for changes made outside the app, and per-server caches. I'd broadcast evictions or shorten the TTL for a multi-server setup.

**Hashing vs encryption?** Hash is one way (API keys: I only need to check a match). Encryption is two way (webhook secrets: I need the original to sign). Encryption needs a master key; I use AES-256-GCM with a random IV and a version byte for key rotation.

**Why GCM?** It encrypts and also authenticates, so tampering is detected. A random IV per encryption is required.

**How will JWT fit in?** A `JwtFilter` next to `ApiKeyAuthFilter` that builds the same `AuthContext`. Controllers and services don't change.

**Short access tokens and refresh rotation, why?** A stolen access token expires fast. Rotating refresh tokens lets us detect reuse of a stolen one.

**What would you do first with more time?** Replace the shared admin login with JWT and roles, add rate limiting, and add the SSRF and payload-size protections.

---

## 13. Try it yourself (curl)

Start the app, then (replace values):

```bash
# 1. Admin creates an API key for a tenant (temporary Basic login + tenant header)
curl -u admin:admin123 -H "X-Tenant-Id: <tenant-uuid>" -H "Content-Type: application/json" \
     -d '{"name":"payments"}' http://localhost:8080/api/v1/api-keys
# → the response contains "key": "pg_live_..."  (shown only this once)

# 2. Use the key
curl -H "Authorization: Bearer pg_live_..." http://localhost:8080/api/v1/endpoints          # 200

# 3. No key / wrong key
curl -i http://localhost:8080/api/v1/endpoints                                              # 401 problem+json
curl -i -H "Authorization: Bearer pg_live_000000000000_$(printf '0%.0s' {1..64})" \
     http://localhost:8080/api/v1/endpoints                                                 # 401, same body

# 4. Wrong role
curl -i -u admin:admin123 http://localhost:8080/api/v1/endpoints                            # 403
curl -i -H "Authorization: Bearer pg_live_..." http://localhost:8080/api/v1/api-keys        # 403

# 5. Revoke, then try again
curl -u admin:admin123 -H "X-Tenant-Id: <tenant-uuid>" -X DELETE http://localhost:8080/api/v1/api-keys/<key-id>   # 204
curl -i -H "Authorization: Bearer pg_live_..." http://localhost:8080/api/v1/endpoints       # 401
```
