# Things to Learn (Days 1–6)

Short notes on the new ideas used so far, each with a flow and a tiny snippet. Read the topic, then open the file it points to and find the lines.

| # | Topic | Where in the code | Plan item |
|---|-------|-------------------|-----------|
| 1 | [Cursor pagination](#1-cursor-pagination) | `EndpointRepository`, `EndpointService.list`, `util/EndpointCursor` | Day 4 |
| 2 | [Secret encryption (AES-GCM)](#2-secret-encryption-at-rest-aes-gcm) | `security/SecretCipher` | Day 4 |
| 3 | [API keys: generate, hash, show once](#3-api-keys-generate-hash-show-once) | `ApiKeyService`, `security/ApiKeyHasher` | Day 5 |
| 4 | [Spring Security filter chain](#4-spring-security-filter-chain) | `config/SecurityConfig`, `security/ApiKeyAuthFilter` | Day 6 |
| 5 | [Caffeine cache + timing leaks](#5-caffeine-cache--timing-leaks) | `security/ApiKeyLookup` | Day 6 |
| 6 | [How to write "Learned / Stuck"](#6-how-to-write-learned--stuck) | `docs/work_progress.md` | every day |
| 7 | [Redis basics + idempotency](#7-redis-basics--idempotency) | `redis/RedisIdempotencyStore`, `port/IdempotencyStore` | Day 7 |

---

## 1. Cursor pagination

**Problem:** a tenant may have 100,000 endpoints. We can't return them all in one response, so we return them in pages.

### Two ways to page

| | Offset (`?page=3`) | Cursor (`?cursor=abc`) |
|---|---|---|
| Idea | "skip the first 100 rows, give me 50" | "give me 50 rows **after this one**" |
| Cost | DB still reads and throws away the skipped rows. Slower on every later page | Jumps straight to the spot using an index. Same speed for every page |
| New rows arriving | A row can show up twice or be skipped | Never repeats or skips |
| Jump to page 50 | Yes | No, only "next" |

We use cursor pagination because the data is large and always growing.

### The flow

```
Client                         Server                              Database
  | GET /endpoints?limit=2       |                                    |
  |----------------------------->| ask for limit+1 = 3 rows           |
  |                              |----------------------------------->|
  |                              |<-- 3 rows (newest first) ----------|
  |                              | 3 > 2  → there IS a next page      |
  |                              | drop the 3rd row                   |
  |                              | cursor = (createdAt, id) of row #2 |
  |<-- items[2], nextCursor -----|                                    |
  |                                                                   |
  | GET /endpoints?limit=2&cursor=<nextCursor>                        |
  |----------------------------->| rows AFTER that (createdAt, id)    |
  |<-- items[1], nextCursor=null | 1 row only → last page             |
```

### The 3 ideas to remember

1. **Sort by two columns: `created_at DESC, id DESC`.** Two rows can have the exact same time. The `id` breaks the tie, so no row is skipped or repeated.
2. **The "after this row" condition:**
   ```sql
   WHERE tenant_id = :t
     AND (created_at < :c OR (created_at = :c AND id < :id))
   ORDER BY created_at DESC, id DESC
   LIMIT 3          -- page size 2 + 1
   ```
3. **The "+1 trick":** ask for one extra row. If it comes back, a next page exists. This avoids a slow `COUNT(*)`.

### Other details

- The **cursor** is just `createdAt|id` turned into base64 text. The client treats it as a meaningless token and passes it back unchanged.
- A forged cursor can't leak anything: the `tenant_id` filter is always applied.
- A garbage cursor returns `400` (`BadRequestException`).
- `limit` is kept between 1 and 100 (default 50).
- The index `(tenant_id, created_at DESC, id DESC)` (migration `V3`) matches the query exactly, so the DB reads only the rows it returns.

### Check yourself
- Why can offset pagination show the same row twice?
- What would go wrong if we sorted by `created_at` only?
- Why fetch `limit + 1` rows?

---

## 2. Secret encryption at rest (AES-GCM)

**Problem:** each endpoint has a signing secret (`whsec_...`). PulseGuard must **read it back later** to sign every webhook. If the database leaks, plain-text secrets would let anyone forge messages. So we store it encrypted.

### Hash vs encrypt

| | Hash (SHA-256) | Encrypt (AES-GCM) |
|---|---|---|
| Reversible? | **No** | **Yes**, with the key |
| Used for | API keys: we only need to *check* them | Webhook secrets: we need the original to *sign* |

### AES-GCM in 3 words: key, IV, tag

- **Key:** 32 random bytes (256 bits). One master key for the whole app. It's in `application.properties` for dev and in the env var `PULSEGUARD_CRYPTO_SECRET_KEY` in production.
- **IV** (nonce, 12 bytes): a fresh random value for **every** encryption. Encrypting the same text twice gives different bytes. **Never reuse an IV with the same key**, it breaks the security.
- **Tag** (16 bytes): GCM adds a signature over the data. If anyone changes even one bit of the stored bytes, decryption throws an error. "GCM" = encryption **plus** tamper detection.

### What is stored in the `secret_enc` column

```
[ 1 byte key version ][ 12 bytes IV ][ ciphertext + 16 byte tag ]
```
The version byte lets us change the master key later and still read old rows.

### The flow

```
encrypt("whsec_abc")                         decrypt(bytes)
  random IV ──┐                                read version, IV, rest
  key ────────┼─► AES-GCM ─► ciphertext+tag     key ─► AES-GCM ─► "whsec_abc"
  plaintext ──┘   store [ver][IV][ct+tag]       tag wrong? ─► exception
```

### Code to look at (`SecretCipher`)
```java
cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv)); // 128-bit tag
byte[] out = cipher.doFinal(plainText.getBytes(UTF_8));
```
A `Cipher` object is not thread-safe, so a new one is created for every call.

### Limits (be honest in interviews)
- If someone steals the **database and the key** together, the secrets are exposed. Real systems keep the key in a KMS/vault.
- Losing the key means losing every stored secret.
- Random 96-bit IVs are safe for a very large number of messages per key, but not unlimited (about 4 billion). Key rotation (the version byte) is how you stay safe.

### Check yourself
- Why can't we just hash the webhook secret?
- What happens if two encryptions reuse the same IV?
- What does the "tag" protect against?

---

## 3. API keys: generate, hash, show once

**Goal:** a sender app proves who it is with a key. We must never be able to leak a key, even if the database leaks.

### The key format

```
pg_live_ 8b419d8c1f2a _ e74e2fad3d71e1bc0a8a...64 hex chars
 fixed    └ prefix ┘     └────────── secret ──────────────┘
          12 hex, NOT secret         256 random bits
```
- **Prefix:** a public label used to find the row quickly (indexed, unique).
- **Secret:** 32 random bytes from `SecureRandom`, written as hex.
- We use **hex**, not base64, because base64 can contain `_` and would break splitting the key on `_`.

### Create flow (the key is shown once)

```
POST /api-keys
   │  prefix = random 6 bytes, secret = random 32 bytes
   │  fullKey = "pg_live_" + prefix + "_" + secret
   │  store: prefix, SHA-256(fullKey)      ← the key itself is never stored
   ▼
Response contains fullKey   ← the only time it ever appears
List / get later: prefix, name, active, lastUsedAt, NO key
```

### Verify flow (every request)

```
Authorization: Bearer pg_live_<prefix>_<secret>
   │ 1. shape check (regex)         wrong shape → stop, no DB call
   │ 2. find row by prefix          (indexed lookup)
   │ 3. SHA-256(request key) == stored hash ?   (constant-time compare)
   │ 4. row.active ?                (revoked keys stop working)
   ▼ all yes → logged in as that key's tenant
```

### Why SHA-256 and not BCrypt?

| | Passwords | Our API keys |
|---|---|---|
| Who picks it | A human, so guessable | `SecureRandom`, 256 bits |
| Hash needed | **Slow** (BCrypt), so guessing is expensive | A **fast** hash is enough: guessing 2^256 values is impossible |
| Per request | Rare (login) | Every request, so speed matters |

### Small things worth knowing
- **`SecureRandom`**, not `Random`: `Random` is predictable.
- **`MessageDigest.isEqual`**: compares in constant time (see topic 5).
- **Revoke = `active = false`**, not delete. History stays, and the key stops working.
- **`last_used_at`** is updated at most once a minute per key, with a single `UPDATE` statement (so it can't overwrite a revoke that happens at the same moment).
- A prefix collision is possible but tiny: 12 hex characters = 48 bits.

### Check yourself
- If an attacker copies the whole `api_key` table, can they call the API? Why not?
- Why is the key returned only on create?
- Why is a fast hash fine here but not for passwords?

---

## 4. Spring Security filter chain

**Idea:** before a request reaches your controller, it passes through a chain of **filters**. Each filter does one job (read credentials, check permissions, ...). Security is built from these filters.

### The big picture

```
HTTP request
   │
   ▼
Tomcat → Spring Security's FilterChainProxy → picks our SecurityFilterChain
                                               │
        ┌──────────────────────────────────────┘
        ▼  filters run in this order (simplified)
   1. SecurityContextHolderFilter   a fresh, empty "who is logged in" for this request
   2. ApiKeyAuthFilter   ◄── OURS   reads Bearer key, sets "logged in as tenant X"
   3. BasicAuthenticationFilter     reads "Basic admin:password"
   4. ExceptionTranslationFilter    turns security errors into 401 / 403
   5. AuthorizationFilter           checks the URL rules from SecurityConfig
        │
        ▼ allowed
   DispatcherServlet → your Controller
```

### The words to know

| Word | Meaning |
|------|---------|
| **Filter** | Code that runs before the controller and can stop the request |
| **Authentication** | "Who is this?" plus their roles. Our filter creates one holding an `AuthContext` |
| **SecurityContextHolder** | A holder for the current request's Authentication |
| **Authority / role** | A permission label. `ROLE_API_CLIENT`, `ROLE_ADMIN` |
| **401 Unauthorized** | "I don't know who you are" → `AuthenticationEntryPoint` |
| **403 Forbidden** | "I know who you are, but you can't do this" → `AccessDeniedHandler` |

### Our rules (`SecurityConfig`), first match wins

```java
.requestMatchers("/actuator/health", "/error").permitAll()
.requestMatchers("/api/v1/api-keys/**").hasRole("ADMIN")   // before the line below!
.requestMatchers("/api/v1/**").hasRole("API_CLIENT")
.anyRequest().denyAll()
```
- **Order matters:** put the specific rule first. If `/api/v1/**` came first, it would match key management too.
- `hasRole("ADMIN")` means the authority `ROLE_ADMIN`.
- **Stateless:** no session cookie. Every request must carry its own key.
- **CSRF disabled:** CSRF protects browser cookies; our API has none.

### What our filter does
```java
// ApiKeyAuthFilter (short version)
if (key looks valid && hash matches && key is active) {
    SecurityContextHolder.getContext().setAuthentication(
        new UsernamePasswordAuthenticationToken(authContext, null, List.of(ROLE_API_CLIENT)));
}
chain.doFilter(request, response);   // always continue; rules decide the 401
```
The filter never rejects a request itself. It only **logs the caller in** if the key is valid. If it doesn't, the request continues unauthenticated and the URL rules produce the 401.

Controllers read the caller with `@AuthenticationPrincipal AuthContext auth`.

### Walk-throughs

| Request | What happens | Result |
|---------|--------------|--------|
| `GET /endpoints`, no header | Filter sets nothing → rule needs `API_CLIENT` → not logged in | **401** |
| `GET /endpoints`, valid key | Filter logs in as `API_CLIENT` → rule passes | **200** |
| `GET /endpoints`, `Basic admin:...` | Logged in as `ADMIN` → rule needs `API_CLIENT` | **403** |
| `GET /api-keys`, valid API key | Logged in as `API_CLIENT` → rule needs `ADMIN` | **403** |
| `GET /actuator/health` | `permitAll` | **200** |

### What to read (about 30 minutes)
In the Spring Security reference docs: the **Servlet Applications → Architecture** chapter (filters, `FilterChainProxy`, `SecurityFilterChain`) and the **Authorization → authorize HTTP requests** section. Then re-read `SecurityConfig` and `ApiKeyAuthFilter`.

### Check yourself
- Why does our filter always call `chain.doFilter`, even for a bad key?
- What is the difference between 401 and 403 in our app?
- Why does rule order matter?

---

## 5. Caffeine cache + timing leaks

> **Status:** built. Cache = `security/ApiKeyLookup` (60 s for known keys, 5 s for unknown prefixes, max 10,000 entries). The filter uses it; `ApiKeyService.revoke` evicts after commit. Unit tests: `ApiKeyLookupTest`.

### 5a. Why a cache

Right now every request does `SELECT ... WHERE prefix = ?` to check the key. At 2,000 requests/second that is 2,000 identical lookups for the same few keys. A **cache** keeps recent answers in memory.

```
request → cache hit?  ── yes → use it            (microseconds)
                      └─ no  → query the DB → store in cache for 60 seconds
```

**Caffeine** is a fast in-memory cache library for Java.
```java
Cache<String, ApiKey> cache = Caffeine.newBuilder()
        .expireAfterWrite(Duration.ofSeconds(60))   // forget after 60 s
        .maximumSize(10_000)                        // never grow forever
        .build();

ApiKey key = cache.get(prefix, p -> repo.findByPrefix(p).orElse(null));  // null is not cached
```

### The trade-offs (the real learning)

| Problem | Why | Fix |
|---------|-----|-----|
| **Revoked key still works for up to 60 s** | The cache doesn't know the DB changed | On revoke call `cache.invalidate(prefix)` |
| **Only one app instance is told** | With 2 instances, the other keeps the old value | Keep the TTL short, or later broadcast the change (e.g. Redis) |
| **Random keys flood the DB** | Unknown prefixes are never cached, so each one hits the DB | Cache "not found" for a few seconds |
| **`last_used_at` logic** | Our "update once a minute" check reads a cached, stale value and could write on every request | Track the last write in the cache entry |

### 5b. Timing leaks

A **timing attack** measures how long a check takes to learn secret information.

```java
// BAD: stops at the first different character
key.equals(stored)        // wrong 1st char = fast, wrong 10th char = a bit slower
```
With enough careful measurements, an attacker could guess a secret one character at a time.

**What we already do (`ApiKeyAuthFilter`):**
1. **Compare hashes with `MessageDigest.isEqual`**, which always takes the same time. Also, because we hash the attacker's input first, they can't control the bytes being compared, so the timing tells them nothing useful.
2. **Same work for unknown keys.** If the prefix doesn't exist we still hash and compare against a dummy value. Otherwise "unknown prefix" would answer faster than "wrong secret", and an attacker could find which prefixes exist.
3. **Same 401 body** for missing, garbage, unknown, wrong-secret and revoked keys. A test checks they are identical.

**To review when adding the cache:** a cache hit must not make "known key" visibly faster than "unknown key" in a way that leaks anything. Keep the dummy compare on the miss path.

### Check yourself
- What is the downside of a 60-second cache for a security check?
- Why compare **hashes** instead of the raw keys?
- Why do we hash even when the prefix isn't found?

---

## 6. How to write "Learned / Stuck"

Every day in `work_progress.md` ends with:
```
- Learned / Stuck:
```
This line is for **you**, not for me. Write it at the end of the day, in your own words, in one or two lines.

### Format
```
Learned: <the one idea that finally made sense, in plain words>
Stuck:   <what still confuses me>  (or "nothing")
```

### Rule of thumb
If you can't say it in one plain sentence, you haven't understood it yet. Go back to the topic and the "Check yourself" questions.

### Examples of the *style* (don't copy, write your own)

| Day | A good line looks like |
|-----|------------------------|
| 4 | "Cursor pagination remembers the last row, not a page number. Fetching one extra row tells me if there's a next page." |
| 4 | "Encrypt when I need the original back, hash when I only need to check it." |
| 5 | "The API key is shown once because only its hash is stored." |
| 6 | "My filter doesn't reject anything. It only logs the caller in; the URL rules decide 401 vs 403." |
| 6 | "Stuck: how does the cache know a key was revoked on another server?" |

A "Stuck" line is useful: bring it to the next AI review and ask about exactly that.

---

## 7. Redis basics + idempotency

Redis is an in-memory key-value store. Try these in `docker exec -it pulseguard-redis redis-cli`.

| Command | Meaning | Try it |
|---------|---------|--------|
| `SET k v NX EX 10` | Set only if `k` does not exist (`NX`), and delete it after 10 s (`EX`). One atomic step. | `SET lock a NX EX 10` → `OK`; again → `(nil)` |
| `EXPIRE k 60` / `TTL k` | Give a key a lifetime / see the seconds left (`-1` none, `-2` gone). | `EXPIRE lock 60`, `TTL lock` |
| `ZADD z 100 a` | Add member `a` to a sorted set with score 100. | `ZADD z 100 a 200 b` |
| `ZREMRANGEBYSCORE z 0 150` | Delete members with score 0..150. | removes `a` |
| `ZCARD z` | Count members. | `1` |

The last three are the sliding-window rate limiter (Day 8): score = request time, remove old ones, count the rest.

### How idempotency uses `SET NX`

```
begin(key):  SET idem:{tenant}:{key} IN_PROGRESS NX EX 300
               OK    -> Fresh        (we own it; process the event)
               (nil) -> GET the key
                          "IN_PROGRESS"  -> InProgress  (409)
                          "DONE:<id>"    -> Duplicate   (200 + original id)
complete():  SET idem:{tenant}:{key} DONE:<eventId> EX 86400
abandon():   DEL idem:{tenant}:{key}
```

- `NX` makes the claim atomic: if two requests arrive together, Redis lets exactly one win.
- The TTL on `IN_PROGRESS` means a crashed server cannot lock a key forever.
- Known gap: if our marker expires while we are still working, another request can claim the key, and our later `abandon()` would delete their marker. Fixing it needs an owner token and a Lua script; the 5-minute TTL makes it rare.

### Check yourself
- Why is `SET NX EX` safer than `GET` then `SET`?
- What happens to a key if the app crashes after `begin()`?
- Why is the tenant id part of the Redis key?
