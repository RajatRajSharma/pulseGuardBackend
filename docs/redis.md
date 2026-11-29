# Redis in PulseGuard: what, why, where, how

Everything about Redis in this project: the basics first, then each use case, the Docker setup, the commands, the files, and how to defend it in an interview.
File names are links. Click one to open the code at that line.

> **Legend:** ✅ built and tested · 🕐 planned, not built yet (still explained, so you can defend the design)

---

## Table of contents

1. [Redis in 30 seconds](#1-redis-in-30-seconds)
2. [Small things to know first (glossary)](#2-small-things-to-know-first)
3. [Why PulseGuard uses Redis (use cases)](#3-why-pulseguard-uses-redis)
4. [Where Redis sits in a request](#4-where-redis-sits-in-a-request)
5. [Docker: how Redis runs here](#5-docker-how-redis-runs-here)
6. [Redis commands: basic and the ones we use](#6-redis-commands)
7. [Client setup in Spring (Lettuce)](#7-client-setup-in-spring)
8. [✅ Use case 1: Idempotency keys (built)](#8-use-case-1-idempotency-keys)
9. [✅ Use case 2: Rate limiter (built)](#9-use-case-2-rate-limiter)
10. [🕐 Use case 3: Circuit breaker state (planned)](#10-use-case-3-circuit-breaker-state)
11. [What if Redis is down?](#11-what-if-redis-is-down)
12. [All files and their status](#12-all-files-and-their-status)
13. [Tests](#13-tests)
14. [Decisions and trade-offs](#14-decisions-and-trade-offs)
15. [Known gaps](#15-known-gaps)
16. [Practice in redis-cli (your Day 7 learning item)](#16-practice-in-redis-cli)
17. [Interview script: minute by minute (20 min)](#17-interview-script-minute-by-minute)
18. [Likely questions and short answers](#18-likely-questions-and-short-answers)

---

## 1. Redis in 30 seconds

**Redis is a very fast database that keeps its data in memory (RAM).** You store things as `key → value`. Reading or writing takes well under a millisecond.

- It is **not** our main database. Postgres is the source of truth. Kafka is the message queue.
- Redis holds **small, short-lived, shared state** that many servers need to agree on right now: "has this request already been seen?", "how many requests did this tenant send in the last minute?", "is this endpoint's circuit open?".
- Data can disappear (restart, eviction, TTL), and that is acceptable for this kind of state.

---

## 2. Small things to know first

| Term | Plain meaning |
|---|---|
| **In-memory** | Data lives in RAM, so access is extremely fast. Size is limited by RAM. |
| **Key / value** | Like a giant dictionary. Value can be a string, hash, list, set, or sorted set. |
| **Data types we care about** | **String** (`SET`/`GET`): used for idempotency. **Sorted set / ZSET** (`ZADD`): used for the rate limiter. **Hash** (`HSET`): used for circuit breaker state. |
| **TTL (time to live)** | A timer on a key. When it hits zero, Redis deletes the key by itself. This keeps memory clean and unlocks stuck keys. |
| **Atomic** | A command either fully happens or not at all, and nothing can run in the middle of it. |
| **Single-threaded commands** | Redis runs commands one at a time. So one command can never be interrupted by another. This is why `SET NX` is a safe "lock". |
| **Lua script** | A small script Redis runs as **one atomic unit** (many commands, no interruption). We use it when we need "check then change" to be race free. |
| **RESP** | Redis's simple text protocol. You don't need to know it. |
| **Lettuce** | The Java Redis client library Spring Boot uses by default. One connection is shared safely by many threads. |
| **`StringRedisTemplate`** | Spring's helper class for talking to Redis with string keys and values. Spring Boot creates it for us. |
| **RDB / AOF** | Two ways Redis can save data to disk. We treat our Redis data as **disposable**, so we don't depend on them. |
| **Eviction** | Redis deleting keys when memory is full. Our keys all have a TTL, so they clean themselves. |
| **Sentinel / Cluster** | Production setups: Sentinel = automatic failover; Cluster = data split across nodes. Mentioned in the HLD, not set up here. |
| **Testcontainers** | A test library that starts a real Redis in Docker for a test, then removes it. |

---

## 3. Why PulseGuard uses Redis

PulseGuard runs as **many identical servers** (gateways) behind a load balancer. Some facts must be shared between them, instantly, with almost no delay. That is Redis's job here.

| # | Use case | What Redis stores | Status | Why Redis and not something else |
|---|---|---|---|---|
| 1 | **Idempotency keys** (no duplicate events) | `idem:{tenant}:{key}` → `IN_PROGRESS` or `DONE:<eventId>` | ✅ built | Shared across servers; `SET NX` is atomic; TTL auto-cleans; sub-millisecond |
| 2 | **Rate limiting** (events per minute per tenant) | `rl:{tenant}` → sorted set of request times | ✅ built (Day 8) | Must be shared and atomic across servers; ephemeral; very fast |
| 3 | **Circuit breaker state** (per webhook endpoint) | `cb:{endpointId}` → hash with state, failures, openedAt | 🕐 planned (Day 18) | All workers must see the same state, or each worker would keep hammering a dead endpoint |

### Why not just use X instead?

| Alternative | Why it does not fit |
|---|---|
| **Postgres** | Too slow for every request at thousands per second; this state is temporary, so writing it to disk is wasted work. (Postgres is the **backup** plan for idempotency: a unique index.) |
| **In-memory in each server** (e.g. Caffeine) | Each server has its own copy. With 3 servers, a tenant could send 3× the limit, and a duplicate event sent to a different server would not be noticed. Caffeine is fine for the API key cache because staleness there is harmless. |
| **Kafka** | It is a queue for events, not a place to ask "does this key exist?". |

**What Redis is NOT used for:** storing events, endpoints, API keys, or tenants (Postgres), and moving events between components (Kafka).

---

## 4. Where Redis sits in a request

Planned order for `POST /api/v1/events` ([LLD 5.2](LLD.md#52-orchestration), [HLD 7.1](HLD.md)):

```
Client ── Bearer API key ──►
  1. Auth filter            (Postgres/Caffeine)    ✅  who is the tenant?
  2. Rate limiter           (Redis ZSET + Lua)     ✅  too many requests? → 429
  3. Idempotency begin      (Redis SET NX)         ✅* Fresh / InProgress / Duplicate
        Duplicate  → 200 with the original eventId   (stop here)
        InProgress → 409                             (stop here)
  4. Find matching endpoints (Postgres + cache)    ✅
  5. Publish to Kafka       (wait for broker ack)  ✅
  6a. Success  → idempotency complete(eventId) → 202 Accepted
  6b. Failure  → idempotency abandon()         → 503 (client may retry)
```

**Why this order:** a throttled request should cost the least, so the rate limit is first. A duplicate should not cost a Kafka write, so idempotency is checked before publishing.

**Why `abandon()` on failure matters:** if publishing fails and we kept the key, the client's retry would be treated as a duplicate and the event would be silently lost. Deleting the key lets the retry go through.

\* Wired in by `IngestEventService`. The Kafka publish (step 5) and the endpoint lookup (step 4) are built too; the delivery worker that reads Kafka is Week 3 🕐.

---

## 5. Docker: how Redis runs here

### What Docker is (one line)

Docker runs software in an isolated **container** (a small box with its own files). You don't install Redis on Windows; you run a ready-made Redis image.

### The Redis service

File: [`docker-compose.yaml`](../docker-compose.yaml#L26) (lines 26-36)

```yaml
redis:
  image: redis:7                    # the official Redis, version 7
  container_name: pulseguard-redis  # a fixed name so commands are easy
  ports:
    - "6379:6379"                   # your PC port 6379 -> container port 6379
  healthcheck:
    test: ["CMD", "redis-cli", "ping"]   # Docker asks Redis "ping"; it must answer "PONG"
    interval: 5s
    timeout: 3s
    retries: 10
```

| Line | Meaning |
|---|---|
| `image: redis:7` | Which program and version to run. Pinning the version means the same Redis on every machine. |
| `ports: "6379:6379"` | Left = port on your PC, right = port inside the container. Our app connects to `localhost:6379`. If something else already uses 6379 on your PC, change the left number (e.g. `6380:6379`) and the app's port setting. |
| `healthcheck` | Docker marks the container "healthy" only when `PING` works. Other services can wait for that. |
| **No volume** | Unlike Postgres, Redis has no named volume, because our Redis data is disposable. |

### The app's connection

In [`application.properties`](../src/main/resources/application.properties#L12): `host=localhost`, `port=6379`. The app runs on your PC and reaches the container through the published port.

### Commands (PowerShell, from the `backend` folder)

```powershell
docker compose up -d redis                   # start only Redis in the background
docker ps                                    # is pulseguard-redis running and "healthy"?
docker logs pulseguard-redis                 # see Redis logs
docker exec -it pulseguard-redis redis-cli   # open the Redis command line
docker exec pulseguard-redis redis-cli ping  # one-off check, answers PONG
docker compose stop redis                    # stop it (to test "Redis is down")
docker compose down                          # stop and remove all services in the file
```

### Docker in tests

[`RedisIdempotencyStoreTest`](../src/test/java/com/pulseguard/backend/redis/RedisIdempotencyStoreTest.java#L28) uses **Testcontainers**: it starts its own throwaway `redis:7` on a random port, runs the tests, and deletes it. So tests never touch your dev Redis. **Docker Desktop must be running** for these tests; if it isn't, the tests fail at startup.

---

## 6. Redis commands

### Basic commands (know these cold)

| Command | What it does | Example |
|---|---|---|
| `PING` | Is the server alive? | `PING` → `PONG` |
| `SET k v` / `GET k` | Store / read a string | `SET name rajat` |
| `DEL k` | Delete a key | `DEL name` |
| `EXISTS k` | 1 if present, else 0 | |
| `EXPIRE k 60` | Delete `k` in 60 seconds | |
| `TTL k` | Seconds left (`-1` no expiry, `-2` key doesn't exist) | |
| `SET k v EX 10` | Set and expire in one step | |
| `SET k v NX` | Set **only if it does not exist** | |
| `INCR k` | Add 1 atomically (counters) | |
| `HSET h f v` / `HGET h f` | Hash (a mini object) | |
| `ZADD z score member` | Add to a sorted set | |
| `ZCARD z` | Count members | |
| `ZREMRANGEBYSCORE z min max` | Remove members whose score is in a range | |
| `SCAN 0 MATCH idem:*` | Safely list keys (use instead of `KEYS *` in production) | |
| `EVAL` / `EVALSHA` | Run a Lua script atomically | |

### Which ones PulseGuard uses

| Command | Spring call in our code | Where | Status |
|---|---|---|---|
| `SET key IN_PROGRESS NX EX 300` | `opsForValue().setIfAbsent(key, value, ttl)` | [`begin`](../src/main/java/com/pulseguard/backend/redis/RedisIdempotencyStore.java#L42) | ✅ |
| `GET key` | `opsForValue().get(key)` | [`begin`](../src/main/java/com/pulseguard/backend/redis/RedisIdempotencyStore.java#L48) | ✅ |
| `SET key DONE:<id> EX 86400` | `opsForValue().set(key, value, ttl)` | [`complete`](../src/main/java/com/pulseguard/backend/redis/RedisIdempotencyStore.java#L70) | ✅ |
| `DEL key` | `redis.delete(key)` | [`abandon`](../src/main/java/com/pulseguard/backend/redis/RedisIdempotencyStore.java#L76) | ✅ |
| `TIME`, `ZREMRANGEBYSCORE`, `ZCARD`, `ZADD`, `ZRANGE`, `PEXPIRE` inside a Lua script | `redis.execute(script, keys, args)` (sends `EVALSHA`) | [`rate_limit.lua`](../src/main/resources/scripts/rate_limit.lua), [`RedisSlidingWindowLimiter`](../src/main/java/com/pulseguard/backend/redis/RedisSlidingWindowLimiter.java) | ✅ |
| `HINCRBY`, `HSET`, `HGET` inside Lua scripts | `EVALSHA` | `RedisBreakerStore` | 🕐 |

The key trick is **`SET ... NX EX`**: one atomic command that means "claim this key only if nobody has it, and auto-expire it". It is the heart of our idempotency.

---

## 7. Client setup in Spring

**Dependency:** `spring-boot-starter-data-redis` in [`pom.xml`](../pom.xml#L75). It brings Spring Data Redis and the **Lettuce** client.

Spring Boot **auto-configures** the connection and a `StringRedisTemplate` from the properties. So there is no connection bean to write.

[`application.properties`](../src/main/resources/application.properties#L11):

```properties
spring.data.redis.host=localhost
spring.data.redis.port=6379
spring.data.redis.connect-timeout=500ms   # give up connecting after 0.5 s
spring.data.redis.timeout=200ms           # give up on a command after 0.2 s

pulseguard.idempotency.in-progress-ttl=5m
pulseguard.idempotency.result-ttl=24h
```

**Why short timeouts:** Redis is on the hot path of every event. If Redis is slow or down, we want to fail fast (200 ms), not hang a request thread for 60 seconds.

Our own settings:

- [`IdempotencyProperties`](../src/main/java/com/pulseguard/backend/config/IdempotencyProperties.java#L10): a record that reads `pulseguard.idempotency.*` (the two TTLs, with defaults).
- [`RedisConfig`](../src/main/java/com/pulseguard/backend/config/RedisConfig.java#L13): switches that record on with `@EnableConfigurationProperties`.

---

## 8. Use case 1: Idempotency keys

### The problem

A client sends an event, the network times out, the client **retries** the same request. Without protection we create the event twice, so the customer gets two webhooks (for example two "payment succeeded" messages).

### The solution

The client sends a header `Idempotency-Key: abc-123`. We remember that key for 24 hours. The same key again returns the **original** result and does not create a new event.

### Files

| File | Role | Status |
|---|---|---|
| [`IdempotencyStore`](../src/main/java/com/pulseguard/backend/port/IdempotencyStore.java) | The interface (a "port"): `begin`, `complete`, `abandon` | ✅ |
| [`IdempotencyResult`](../src/main/java/com/pulseguard/backend/port/IdempotencyResult.java) | The 3 outcomes: `Fresh`, `InProgress`, `Duplicate(eventId)` | ✅ |
| [`RedisIdempotencyStore`](../src/main/java/com/pulseguard/backend/redis/RedisIdempotencyStore.java) | The Redis implementation | ✅ |
| [`IngestEventService`](../src/main/java/com/pulseguard/backend/service/IngestEventService.java) | Calls it in order: rate limit, idempotency, publish, complete or abandon | ✅ |
| [`EventController`](../src/main/java/com/pulseguard/backend/controller/EventController.java) | Maps the outcome to 200 (duplicate) / 202 (new) / 409 (in progress) | ✅ |

**Why an interface (port)?** The rest of the app depends on `IdempotencyStore`, not on Redis. Tests can use a fake, and the Postgres fallback can be added later without touching callers. This is the "ports and adapters" idea from the [LLD](LLD.md).

### What is stored in Redis

```
key   = idem:{tenantId}:{idempotencyKey}
value = "IN_PROGRESS"        (expires after 5 minutes)
     or "DONE:{eventId}"     (expires after 24 hours)
```

The **tenant ID is in the key**, so two tenants can use the same `Idempotency-Key` text without clashing, and one tenant can never see another's result.

### The life of a key

```
begin()  → Fresh        you own it; process the event
            ├─ success → complete(eventId)   later begin() → Duplicate(eventId)
            └─ failure → abandon()           later begin() → Fresh (client may retry)
begin()  → InProgress   another request holds the key right now (answer 409)
begin()  → Duplicate    already processed (answer 200 with the original eventId)
```

### `begin()` step by step

[`RedisIdempotencyStore.begin`](../src/main/java/com/pulseguard/backend/redis/RedisIdempotencyStore.java#L36):

```java
for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
    // 1. try to claim: SET key IN_PROGRESS NX EX <ttl>   (atomic: only one caller wins)
    Boolean claimed = redis.opsForValue().setIfAbsent(redisKey, IN_PROGRESS, properties.inProgressTtl());
    if (Boolean.TRUE.equals(claimed)) return new Fresh();

    // 2. somebody else has it: read what they stored
    String current = redis.opsForValue().get(redisKey);

    // 3. it vanished between step 1 and 2 (expired or abandoned): try to claim again
    if (current == null) continue;

    // 4. finished earlier → duplicate, return the original event id
    if (current.startsWith(DONE_PREFIX)) return new Duplicate(UUID.fromString(current.substring(5)));

    // 5. still running → in progress
    return new InProgress();
}
return new InProgress();   // gave up after 3 tries
```

Every small decision, and why:

| Detail | Why |
|---|---|
| **`SET NX EX` in one command** | The alternative `GET` then `SET` has a gap; two requests could both see "missing" and both proceed. `NX` makes Redis pick exactly one winner. |
| **Two states** (`IN_PROGRESS`, `DONE:id`) | Handles two identical requests arriving at the same moment: the second sees `IN_PROGRESS` and gets 409 instead of creating a second event. |
| **TTL on `IN_PROGRESS` (5 min)** | If the server crashes after claiming, the key unlocks itself. Without TTL the key would be stuck forever. |
| **TTL on `DONE` (24 h)** | Long enough to cover normal client retries, short enough to bound memory. |
| **Retry loop (3 attempts)** | Covers the rare case where the key expires between our two Redis calls. |
| **`Boolean.TRUE.equals(claimed)`** | `setIfAbsent` can return `null` in some modes; this is null safe. |
| **`complete` overwrites** with the long TTL | Switches from the short lock lifetime to the 24 h result lifetime. |

### How it is used ✅

[`IngestEventService.ingest`](../src/main/java/com/pulseguard/backend/service/IngestEventService.java), simplified:

```java
// only when the client sent an Idempotency-Key
claim = idempotency.begin(tenant, key);
Duplicate -> return 200 with the original eventId, duplicate=true
InProgress -> throw 409
Fresh -> continue
try { publish to Kafka and wait for the acks }
catch (RuntimeException e) { idempotency.abandon(tenant, key); throw e; }   // 503 for a Kafka failure
idempotency.complete(tenant, key, eventId);                                 // then 202
```

Edge cases handled there: Redis down during `begin` gives 503 (we can't tell if it's a duplicate, so we don't guess); `complete` failing after a successful publish is logged but the client still gets its 202; `abandon` failing never hides the original error.

### Limits you should admit

- **TTL is a window, not a guarantee.** After 24 hours the same key is treated as new. The HLD plans a Postgres unique index `(tenant_id, idempotency_key)` as a hard backstop 🕐.
- If processing takes longer than the 5-minute `IN_PROGRESS` TTL, another request can claim the key, and the first request's later `abandon()` would delete the second one's marker. A fix needs an owner token and a Lua script 🕐. The 5-minute TTL makes it rare.

---

## 9. Use case 2: Rate limiter

> ✅ **Built (Day 8).** The failure policy (fail open) is still 🕐 planned.

### The problem

One tenant must not flood the system (by accident or on purpose). Each tenant has a limit, for example 100 events per minute. Over the limit gets **429 Too Many Requests** with a `Retry-After` header.

### Why Redis

The limit is **per tenant across all servers**. With in-memory counters, 3 servers would allow 3× the limit. Redis is the one shared place, and it is fast enough for every request.

### Algorithm choice ([HLD 7.2](HLD.md))

| Option | Verdict |
|---|---|
| Fixed window counter | ❌ A tenant can send 2× the limit around the window edge |
| **Sliding window log (sorted set)** | ✅ Exact. Memory grows with the limit (fine for per-tenant limits) |
| Sliding window counter (2 weighted buckets) | ✅ Cheaper for huge limits, approximate |
| Token bucket | Alternative; allows bursts |
| Local in-memory | ❌ Breaks with more than one server |

### How the sliding window log works

Each request is one entry in a sorted set `rl:{tenant}`: **score = time, member = unique id**.

The script is [`scripts/rate_limit.lua`](../src/main/resources/scripts/rate_limit.lua). Redis runs it as one uninterrupted step:

```lua
-- KEYS[1] = rl:{tenantId}   ARGV: window_ms, limit, unique member id
local time = redis.call('TIME')                                       -- 1. one clock: Redis' own time
local now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)
redis.call('ZREMRANGEBYSCORE', KEYS[1], 0, now - window)              -- 2. drop entries older than the window
local count = redis.call('ZCARD', KEYS[1])                            -- 3. count what's left
if count < limit then
  redis.call('ZADD', KEYS[1], now, ARGV[3])                           -- 4a. allowed: record this request
  redis.call('PEXPIRE', KEYS[1], window)                              --     idle tenants clean themselves up
  return { 1, limit - count - 1, 0 }
end
-- 4b. blocked: retry-after = when the OLDEST entry leaves the window
```

| Detail | Why |
|---|---|
| **Lua script** | "Count, then add" must be one atomic step. Without it, 2 servers could both see 99 of 100 and both allow a request. |
| **Unique member id** (a UUID from Java) | If two requests in the same millisecond used the same member, they'd overwrite each other and be undercounted. |
| **`PEXPIRE`** | Keys for tenants that stopped sending traffic disappear. |
| **`EVALSHA` + `NOSCRIPT` fallback** | Spring sends the script's hash (small). If Redis forgot the script, Spring sends the full script once and retries. |
| **`redis.call('TIME')`** | All servers share Redis' clock, so a server with a wrong clock can't cheat or break the window. |
| **Blocked requests are not recorded** | A client that keeps hammering can't extend its own block. |
| **Key `rl:{tenantId}`** | The braces make it a hash tag, so the key stays in one slot if Redis Cluster is used later. |

### The window, in detail (all handled by Redis)

**What "window" means here:** the last 60 seconds *counted backwards from right now*. It is not "this calendar minute". Every request looks at the 60 seconds before it.

**Where the window lives:** in one Redis sorted set per tenant, `rl:{tenantId}`. Nothing about the window is kept in the Java app, so every server sees the same window.

| Part of the sorted set | What we put there | Why |
|---|---|---|
| **Member** | A random UUID per request | Must be unique, or two requests in the same millisecond would overwrite each other and be undercounted |
| **Score** | The request time in milliseconds (from Redis `TIME`) | Lets Redis sort by time and delete a time range with one command |
| **Size of the set** | = number of requests inside the window | `ZCARD` is the counter |

**What Redis does on each request (inside the one script):**

1. `TIME` → current time `now` (Redis' own clock).
2. `ZREMRANGEBYSCORE key 0 (now - window)` → deletes every entry older than 60 s. This is the moment the window "slides".
3. `ZCARD key` → how many requests are still inside the window.
4. If `count < limit`: `ZADD key now <uuid>` and `PEXPIRE key window` → allowed.
5. Otherwise: `ZRANGE key 0 0 WITHSCORES` → the oldest entry; `retryAfter = oldest + window - now`.

**Worked example** (limit 3 per 60 s):

| Time | Request | Entries in the set before | What happens | Result |
|---|---|---|---|---|
| t = 0 s | 1 | none | add `t=0` | ✅ allowed, remaining 2 |
| t = 10 s | 2 | `0` | add `t=10` | ✅ allowed, remaining 1 |
| t = 20 s | 3 | `0, 10` | add `t=20` | ✅ allowed, remaining 0 |
| t = 30 s | 4 | `0, 10, 20` | full; oldest is `0`; retry after `0 + 60 - 30` = 30 s | ❌ **429**, `Retry-After: 30` |
| t = 61 s | 5 | `0` is older than 60 s, so it is removed → `10, 20` | room for 1 | ✅ allowed, remaining 0 |
| t = 71 s | 6 | `10` removed → `20, 61` | room for 1 | ✅ allowed |

Notice request 4 was **not recorded**, so being blocked doesn't push your own retry time further away.

**Why this beats a fixed window ("100 per calendar minute"):** with a fixed window a client can send 100 requests at 12:00:59 and 100 more at 12:01:00, so 200 in two seconds. A sliding window always looks at the real last 60 seconds, so that can't happen.

**How the key cleans itself up:** every allowed request runs `PEXPIRE key 60000`. If the tenant goes quiet for 60 s, the whole key disappears and costs nothing. A blocked request does not refresh the expiry.

**Memory cost:** one entry per request inside the window, so at most `limit` entries per tenant. With the default of 6000 per minute that is up to about 6000 small entries (on the order of a few hundred KB) for a tenant that is at its limit. This is why the HLD says a sliding window **log** suits per-tenant limits, and a sliding window **counter** (two weighted buckets) suits huge limits.

**Edge cases handled:**

| Case | What happens |
|---|---|
| Two requests in the same millisecond | Different UUID members, so both are counted |
| 1000 requests at once | Redis runs the script one at a time, so exactly `limit` get through (tested) |
| Limit is 0 | Always blocked; `retryAfter` = the whole window |
| Several servers with different clocks | Not a problem: the script uses Redis `TIME` |
| Client keeps retrying while blocked | Blocked requests aren't recorded, so the block can't be extended |
| Tenant limit changed in the database | New limit applies after the API key cache refreshes (up to 60 s) |
| Redis restarts and loses data | All windows reset, so tenants briefly get a fresh budget |
| Redis unreachable | Fail open: the in-memory fallback limiter decides (✅). With an `Idempotency-Key`, the request gets 503 instead, because we can't check for duplicates |

**Known limits of this approach:**

- Accuracy comes from storing every request, so very large limits cost memory (see above).
- The window length is fixed at 1 minute in code ([`EventController`](../src/main/java/com/pulseguard/backend/controller/EventController.java)); only the limit is per tenant.
- There is one limit per tenant, not one per API key or per endpoint.

**See it yourself in `redis-cli`** (after sending a few events with a real key):

```
SCAN 0 MATCH rl:*                      # find the tenant's key
ZRANGE rl:{<tenant-uuid>} 0 -1 WITHSCORES   # every request in the window, with its time in ms
ZCARD  rl:{<tenant-uuid>}                  # how many count against the limit right now
PTTL   rl:{<tenant-uuid>}                  # ms until the whole key expires (about 60000 after a request)
```

Run `ZCARD` again after 60 s without traffic and you will see the key gone.

### How it is wired

| Piece | File | Job |
|---|---|---|
| Port | [`RateLimiter`](../src/main/java/com/pulseguard/backend/port/RateLimiter.java), [`RateLimitDecision`](../src/main/java/com/pulseguard/backend/port/RateLimitDecision.java) | `tryAcquire(tenantId, limit, window)` → `allowed, remaining, retryAfter` |
| Redis adapter | [`RedisSlidingWindowLimiter`](../src/main/java/com/pulseguard/backend/redis/RedisSlidingWindowLimiter.java) | Loads the script, sends window, limit and a unique id, reads the 3 numbers back |
| Where the limit comes from | [`ApiKeyLookup`](../src/main/java/com/pulseguard/backend/security/ApiKeyLookup.java) → [`AuthContext.ratePerMinute`](../src/main/java/com/pulseguard/backend/security/AuthContext.java) | The tenant's `rate_per_minute` (default 6000) is cached with the API key for 60 s, so there's no extra DB read per request |
| Caller | [`EventController.ingest`](../src/main/java/com/pulseguard/backend/controller/EventController.java) | Calls the limiter; throws `RateLimitedException` when blocked |
| 429 response | [`GlobalExceptionHandler.handleRateLimited`](../src/main/java/com/pulseguard/backend/exception/GlobalExceptionHandler.java) | `429` problem+json, `Retry-After` (whole seconds, rounded up), `X-RateLimit-Remaining: 0` |

Accepted requests (202) carry `X-RateLimit-Remaining: <n>` so clients can slow down before they hit the limit.

Small details: a malformed body is rejected (400) **before** the limiter runs, so bad requests don't use up quota. A change to `tenant.rate_per_minute` takes up to 60 s to apply, because of the key cache.

### Failure policy: fail open ✅

If Redis is down, do we reject everyone (fail closed) or accept (fail open)? For an ingest API, **losing a customer's event is worse than briefly over-admitting**, so we fail open. [`ResilientRateLimiter`](../src/main/java/com/pulseguard/backend/redis/ResilientRateLimiter.java) is the limiter the rest of the app uses (`@Primary`):

1. It tries [`RedisSlidingWindowLimiter`](../src/main/java/com/pulseguard/backend/redis/RedisSlidingWindowLimiter.java).
2. If that throws (Redis down or slow, the call times out after 200 ms), it uses [`InMemoryRateLimiter`](../src/main/java/com/pulseguard/backend/redis/InMemoryRateLimiter.java): the same sliding window, kept in this server's memory.
3. It logs once when it switches, logs once when Redis is back, and counts every fallback in the metric `pulseguard.ratelimiter.fallback`.

Limit of the fallback: each server only sees its own requests, so with N servers a tenant can send up to N times its limit while Redis is down.

---

## 10. Use case 3: Circuit breaker state

> 🕐 **Planned for Day 18.** Not built.

### The problem

A customer's webhook URL is down. Our workers would keep retrying it and waste time and resources. A **circuit breaker** stops sending for a while, then tests carefully.

```
CLOSED ──10 failures in a row──► OPEN ──cool-down over──► HALF_OPEN
   ▲                                                          │
   └──────────── probe succeeds ──────────────────────────────┤
                         probe fails → OPEN again (longer cool-down)
```

### Why Redis

State must be **shared by all workers**. With a per-server breaker, each of N workers would have to fail 10 times before stopping, hammering the dead endpoint N times over.

### How

A hash `cb:{endpointId}` with `state, failures, openedAt, cooldownMs`. Changes are Lua scripts so they are atomic. The important one is `tryAcquire`: when the cool-down ends, **exactly one** worker becomes the "probe" and the others are rejected. Without atomicity, every worker would become the probe.

Planned files: `RedisBreakerStore` + Lua 🕐.

---

## 11. What if Redis is down?

| Feature | Plan | Today |
|---|---|---|
| Idempotency | Fall back to a Postgres unique index on `(tenant_id, idempotency_key)` 🕐 | No fallback: `begin` fails after 200 ms and the request gets **503** (retry with the same key). Requests without an `Idempotency-Key` are unaffected |
| Rate limit | Fail open with a local limiter (`ResilientRateLimiter`) ✅ | Built: requests keep flowing, limited per server |
| Circuit breaker | Per-instance fallback 🕐 | Not built |
| Auth (API keys) | Not affected: uses Caffeine + Postgres | ✅ unaffected |

Why this matters: Redis is a dependency of the hot path, so the **timeouts are short** (see [section 7](#7-client-setup-in-spring)) and the failure policies are decided in advance. Try it: `docker compose stop redis`, then call the idempotency code and see how fast it fails.

---

## 12. All files and their status

| File | Purpose | Status |
|---|---|---|
| [`docker-compose.yaml`](../docker-compose.yaml#L26) | Runs Redis 7 | ✅ |
| [`pom.xml`](../pom.xml#L75) | `spring-boot-starter-data-redis` | ✅ |
| [`application.properties`](../src/main/resources/application.properties#L11) | Host, port, timeouts, TTLs | ✅ |
| [`config/RedisConfig`](../src/main/java/com/pulseguard/backend/config/RedisConfig.java) | Registers our properties | ✅ |
| [`config/IdempotencyProperties`](../src/main/java/com/pulseguard/backend/config/IdempotencyProperties.java) | The two TTLs | ✅ |
| [`port/IdempotencyStore`](../src/main/java/com/pulseguard/backend/port/IdempotencyStore.java) | Interface | ✅ |
| [`port/IdempotencyResult`](../src/main/java/com/pulseguard/backend/port/IdempotencyResult.java) | `Fresh`, `InProgress`, `Duplicate` | ✅ |
| [`redis/RedisIdempotencyStore`](../src/main/java/com/pulseguard/backend/redis/RedisIdempotencyStore.java) | Redis implementation | ✅ |
| [`test/.../RedisIdempotencyStoreTest`](../src/test/java/com/pulseguard/backend/redis/RedisIdempotencyStoreTest.java) | 7 tests with a real Redis (Docker) | ✅ written; needs Docker to run |
| [`test/.../RedisIdempotencyStoreUnitTest`](../src/test/java/com/pulseguard/backend/redis/RedisIdempotencyStoreUnitTest.java) | 7 tests with a fake Redis, no Docker | ✅ passing |
| [`service/IngestEventService`](../src/main/java/com/pulseguard/backend/service/IngestEventService.java) (rate limit → idempotency → publish → complete/abandon) | Wires everything | ✅ |
| [`port/RateLimiter`](../src/main/java/com/pulseguard/backend/port/RateLimiter.java), [`port/RateLimitDecision`](../src/main/java/com/pulseguard/backend/port/RateLimitDecision.java) | Rate limiter interface and answer | ✅ |
| [`redis/RedisSlidingWindowLimiter`](../src/main/java/com/pulseguard/backend/redis/RedisSlidingWindowLimiter.java), [`scripts/rate_limit.lua`](../src/main/resources/scripts/rate_limit.lua) | Redis implementation and the atomic script | ✅ |
| [`exception/RateLimitedException`](../src/main/java/com/pulseguard/backend/exception/RateLimitedException.java) and its 429 handler | `429` + `Retry-After` + `X-RateLimit-Remaining` | ✅ |
| [`test/.../RedisSlidingWindowLimiterTest`](../src/test/java/com/pulseguard/backend/redis/RedisSlidingWindowLimiterTest.java) | 8 tests including 1000 parallel calls | ✅ written; needs Docker to run |
| [`redis/ResilientRateLimiter`](../src/main/java/com/pulseguard/backend/redis/ResilientRateLimiter.java), [`redis/InMemoryRateLimiter`](../src/main/java/com/pulseguard/backend/redis/InMemoryRateLimiter.java) | Fail-open decorator and its local fallback | ✅ |
| `redis/RedisBreakerStore` + Lua | Circuit breaker state | 🕐 Day 18 |
| Postgres unique-index fallback for idempotency | Hard guarantee and Redis-down fallback | 🕐 |

---

## 13. Tests

| What | Test | Needs Docker |
|---|---|---|
| First use of a key is `Fresh` | [`firstUseOfAKeyIsFresh`](../src/test/java/com/pulseguard/backend/redis/RedisIdempotencyStoreTest.java#L48) | yes |
| Same key again, before completion → `InProgress` | [`sameKeyAgainBeforeCompletionIsInProgress`](../src/test/java/com/pulseguard/backend/redis/RedisIdempotencyStoreTest.java#L53) | yes |
| Same key after completion → `Duplicate` with the same event id | [`sameKeyAfterCompletionIsADuplicateWithTheOriginalEventId`](../src/test/java/com/pulseguard/backend/redis/RedisIdempotencyStoreTest.java#L60) | yes |
| Abandoned key can be reused | [`abandonedKeyCanBeUsedAgain`](../src/test/java/com/pulseguard/backend/redis/RedisIdempotencyStoreTest.java#L70) | yes |
| Two tenants, same key text → no clash | [`sameKeyTextForTwoTenantsDoesNotCollide`](../src/test/java/com/pulseguard/backend/redis/RedisIdempotencyStoreTest.java#L78) | yes |
| Keys always have a TTL | [`keysAlwaysExpireSoACrashedRequestCannotLockAKeyForever`](../src/test/java/com/pulseguard/backend/redis/RedisIdempotencyStoreTest.java#L85) | yes |
| **20 threads at once → exactly 1 `Fresh`, 19 `InProgress`** | [`manyRequestsAtTheSameTimeOnlyOneIsFresh`](../src/test/java/com/pulseguard/backend/redis/RedisIdempotencyStoreTest.java#L97) | yes |
| Decision logic with a fake Redis (retry loop, give-up after 3, TTLs) | [`RedisIdempotencyStoreUnitTest`](../src/test/java/com/pulseguard/backend/redis/RedisIdempotencyStoreUnitTest.java) | no |

Run: `./mvnw test -Dtest=RedisIdempotencyStoreTest` (Docker Desktop running) and `./mvnw test -Dtest=RedisIdempotencyStoreUnitTest` (no Docker).

---

## 14. Decisions and trade-offs

| Decision | Why | Cost |
|---|---|---|
| Redis for shared hot-path state | Fast, shared across servers, native TTL, atomic commands | One more thing to run and keep healthy |
| `SET NX EX` for the idempotency lock | One atomic command, no race | Only a 24 h window, not a permanent guarantee |
| Two-state value (`IN_PROGRESS` / `DONE`) | Safe for simultaneous duplicates | Slightly more logic |
| Tenant id inside the key | No cross-tenant clashes or leaks | Longer keys |
| Short Redis timeouts (200 ms) | A slow Redis can't stall all requests | A brief hiccup can cause an error |
| Interface (`IdempotencyStore`) with Redis behind it | Testable, replaceable, lets a Postgres fallback plug in | One extra layer |
| Lua for check-then-change | Atomic across servers | Lua scripts are harder to test and debug |
| No persistence (disposable data) | Simpler, faster | After a Redis restart, some keys are forgotten (idempotency window resets) |
| Redis `TIME` inside the script, not each server's clock | One clock for everyone | Needs Redis 5+ (we run 7) |
| Fail open for the rate limiter ✅ | Never lose a customer's event | May briefly allow more than the limit |
| Spring Boot auto-configured client | Less code | Settings come from properties only |

---

## 15. Known gaps

Say these first, before an interviewer finds them.

1. **Events are accepted and queued, but nothing delivers them yet.** The Kafka messages are produced; the worker that reads them and calls the customer's URL is Week 3 🕐.
2. **Idempotency has no Redis-down fallback.** With an `Idempotency-Key` and Redis down the request gets 503. The Postgres unique-index fallback is planned, not built 🕐.
3. **Circuit breaker is not built** 🕐. The rate limiter is built and fails open.
4. **Marker theft after TTL** (see [section 8](#limits-you-should-admit)): an owner token plus a Lua script would fix it 🕐.
5. **Single Redis node.** No Sentinel or Cluster; the HLD describes them for production. With Cluster, keys that a Lua script touches together must share a hash tag like `{tenant}`.
6. **No memory limit or eviction policy set.** We rely on TTLs. Production should set `maxmemory` and a policy.
7. **No password or TLS** on Redis. Fine locally, not for production.
8. **No metrics** (hit rate, latency, errors) on the Redis calls yet.
9. **The Redis integration tests have not been run on this machine yet** (Docker was off). Only the unit tests have passed.

---

## 16. Practice in redis-cli

This is your "learn Redis basics" item. Open the CLI:

```powershell
docker compose up -d redis
docker exec -it pulseguard-redis redis-cli
```

**A. Strings, TTL, and the lock trick (idempotency)**

```
SET lock IN_PROGRESS NX EX 10      # OK     (you claimed it)
SET lock IN_PROGRESS NX EX 10      # (nil)  (someone already has it)
GET lock                           # "IN_PROGRESS"
TTL lock                           # seconds left, counting down
SET lock DONE:abc-123 EX 86400     # replace with the result and a long TTL
DEL lock                           # abandon
GET lock                           # (nil)
```

**B. Sorted set (rate limiter)**

```
ZADD rl:t1 1000 a 2000 b 3000 c    # score = time, member = request id
ZCARD rl:t1                        # 3
ZREMRANGEBYSCORE rl:t1 0 1500      # removes "a" (older than the window)
ZCARD rl:t1                        # 2
```

**C. Hash (circuit breaker)**

```
HSET cb:ep1 state CLOSED failures 0
HINCRBY cb:ep1 failures 1
HGETALL cb:ep1
```

**D. See what our code creates** (send an event with an `Idempotency-Key` first):

```
SCAN 0 MATCH idem:*
GET idem:<tenant-uuid>:k1
```

Questions to answer in your own words: why is `SET NX EX` safer than `GET` then `SET`? What happens to a key if the server crashes right after `begin()`?

---

## 17. Interview script: minute by minute

About 20 minutes. Each block says what to say and what to open.

**0:00 - 2:00 · What Redis is, and the rule I followed**
"Redis is an in-memory key-value store. I use it only for small, shared, short-lived state that many servers must agree on. Postgres stays the source of truth and Kafka is the queue." Show [section 3](#3-why-pulseguard-uses-redis).

**2:00 - 4:00 · Why not the alternatives**
Use the table in [section 3](#why-not-just-use-x-instead): Postgres is too slow and the state is temporary, per-server memory breaks with more than one server, Kafka is a queue.

**4:00 - 7:00 · Docker and setup**
Open [`docker-compose.yaml`](../docker-compose.yaml#L26): image, port mapping, healthcheck, no volume (disposable data). Then [`application.properties`](../src/main/resources/application.properties#L11): Lettuce, and the short 200 ms timeout and why.

**7:00 - 9:00 · Basic commands**
`SET`, `GET`, `EXPIRE`, `TTL`, `DEL`, then `SET NX EX`. Show the [table in section 6](#6-redis-commands) and mapping to Spring's `setIfAbsent`.

**9:00 - 15:00 · Idempotency, the built feature**
State the problem (client retries). Open [`RedisIdempotencyStore.begin`](../src/main/java/com/pulseguard/backend/redis/RedisIdempotencyStore.java#L36). Walk the 5 steps. Cover: why atomic `NX`, why two states, why TTLs, why the tenant is in the key, why `abandon()` on failure. Mention the retry loop.

**15:00 - 17:00 · Proof**
Show the 20-thread test ([`manyRequestsAtTheSameTimeOnlyOneIsFresh`](../src/test/java/com/pulseguard/backend/redis/RedisIdempotencyStoreTest.java#L97)): exactly one winner. Mention the Testcontainers real-Redis test plus the fast unit test.

**17:00 - 19:00 · What's next (clearly labelled planned)**
The rate limiter is already built (sorted set + Lua, atomic, unique members, 429 with `Retry-After`); the fail-open fallback and the shared circuit breaker are designed but not built. Say that clearly.

**19:00 - 20:00 · Gaps**
Idempotency has no Postgres fallback (503 when Redis is down), the in-memory rate limit fallback is per server, single Redis node, no auth/TLS. End with what you would do first: add the Postgres unique index backstop.

---

## 18. Likely questions and short answers

**What is Redis and why is it fast?** An in-memory key-value store. RAM access plus simple data structures and single-threaded command execution (no locks) make it very fast.

**Why not use Postgres for this?** Too slow per request at this volume, and the data is temporary. Postgres is still my backup for idempotency (a unique index).

**Why not an in-memory map in each server?** Each server would have its own copy. A duplicate sent to another server wouldn't be noticed, and rate limits would multiply by the number of servers.

**What does `SET NX EX` do?** Sets a key only if it doesn't exist and gives it a lifetime, as one atomic step. Exactly one of many simultaneous callers wins.

**Why not `GET` then `SET`?** Two requests can both see "missing" before either writes, so both proceed. That is a race condition.

**What if the server crashes after claiming the key?** The `IN_PROGRESS` marker has a 5-minute TTL, so it unlocks itself and the client's retry succeeds.

**What if publishing to Kafka fails?** `abandon()` deletes the key, so the retry is processed instead of being wrongly treated as a duplicate.

**Why is the tenant id in the key?** So tenants can't clash or read each other's results.

**Is a 24-hour TTL a guarantee?** No, it's a window. A hard guarantee needs a Postgres unique index, which is planned.

**Why Lua scripts?** To make "check then change" atomic across servers. Redis runs a script as one uninterrupted unit.

**Why a sorted set for the rate limiter?** Score = timestamp, so I can remove old entries by score and count the rest. That gives an exact sliding window.

**Where does the window live?** Entirely in Redis, as one sorted set per tenant. The Java app keeps no window state, so every server sees the same one.

**How does the window "slide"?** On every request the script deletes entries with a score older than `now - 60 s`, then counts what is left. Nothing runs in the background.

**What is the downside of a sliding window log?** One entry per request, so memory grows with the limit. For very large limits I would switch to a sliding window counter (two weighted buckets). It sits behind the `RateLimiter` interface, so the change doesn't touch callers.

**How is `Retry-After` computed?** The oldest entry in the window leaves it at `oldest + window`, so `retryAfter = oldest + window - now`, rounded up to whole seconds.

**Fail open or fail closed if Redis is down?** Fail open with a local fallback limiter. Losing a customer's event is worse than briefly letting too many through.

**Why a shared circuit breaker state?** With per-server breakers each worker must fail separately, so a dead endpoint is hit N times as often.

**Why a 200 ms timeout?** Redis is on the hot path. A slow Redis must fail fast instead of stalling every request thread.

**How do you test it?** A real Redis in Docker via Testcontainers (including a 20-thread race), plus a fast unit test with a fake Redis for the decision logic.

**What do you do about Redis persistence?** Nothing, on purpose. The data is disposable. After a restart idempotency memory resets, which the Postgres backstop would cover.

**How would you scale Redis?** Replicas with Sentinel for failover, or Cluster for size. With Cluster, keys used together in one Lua script need a shared hash tag like `{tenant}`.

**Why `SCAN` and not `KEYS`?** `KEYS` blocks Redis while it scans everything. `SCAN` goes in small steps and is safe in production.
