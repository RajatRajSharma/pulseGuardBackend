# Resilience in PulseGuard: what it is and what we built

Resilience means: when something breaks (a receiver is down, the database is slow, the app crashes, Kafka moves
partitions), the system **keeps its promises**. Ours: *an accepted event is delivered at least once, in a bounded
time, and one bad endpoint never hurts the others.*

## 1. The basic ideas

| Idea | One-line meaning | Where it is in PulseGuard |
|---|---|---|
| **At-least-once delivery** | A message may arrive twice, never zero times. | Offsets are committed only after the result is saved. |
| **Idempotency** | Doing the same thing twice has the same effect as once. | `delivery_attempt` unique key + `ON CONFLICT DO NOTHING`; `Idempotency-Key` on ingest. |
| **Timeout** | Never wait forever for a slow peer. | Redis 200 ms, HTTP sender timeouts. |
| **Retry with backoff** | Try again, but wait longer each time. | `ExponentialTierPolicy` + retry topics (Day 16). |
| **Jitter** | Add randomness so retries do not arrive all at once. | ±20% on every retry delay. |
| **Bulkhead** | Separate resource pools, so one failure cannot use up everything. | Per-endpoint semaphore + global semaphore in `DeliveryDispatcher`. |
| **Backpressure** | When we are overloaded, slow the input instead of dying. | `DeliveryPollLoop` pauses reading at 1000 unfinished, resumes at 500. |
| **Circuit breaker** | Stop calling a receiver that keeps failing; test it with one call after a cooldown. | `RedisBreakerStore` + three Lua scripts, state shared by all workers (section 10). |
| **Graceful degradation** | If a helper is down, keep the core working. | Rate limiter falls back to in-memory when Redis is down. |
| **Dead-letter queue (DLQ)** | A place for messages that cannot succeed, so they do not block others. | `webhook-dlq` gets deliveries that failed for good and unreadable messages (section 9). |
| **Poison message** | A message that always fails to process. | Unreadable JSON is logged and skipped, so it cannot block its partition. |

## 2. Delivery guarantees, in plain words

- **At-most-once**: commit first, process after. A crash loses the message. We do *not* do this.
- **At-least-once**: process first, commit after. A crash repeats the message. **This is what we do.**
- **Exactly-once**: really "at-least-once + idempotent receiver". We give receivers the `deliveryId` and a signed
  timestamp so they can remove duplicates; we cannot promise it from our side alone.

## 3. How a message survives each failure

```
POST /events -> Kafka webhook-events -> poll thread -> virtual thread -> HTTP to receiver
                                                              |
                                              save attempt in DB, then (if it failed) publish to a retry topic
```

| What breaks | What happens | Why nothing is lost |
|---|---|---|
| Receiver returns 503 / times out | Attempt saved as `RETRYING`; the job goes to `webhook-retry-5s`, then `1m`, `10m`, `1h` | The retry message is in Kafka, which stores it on disk. |
| Receiver returns 404 / redirect | `Permanent`: saved as failed for good, no retry | Retrying cannot help, so we stop early. |
| All 5 attempts fail | Saved as failed for good (`DLQ`) with the reason "retries exhausted", and copied to `webhook-dlq` | The last error is stored with the delivery, and the message waits in the dead-letter topic for a replay. |
| Receiver sends `Retry-After: 120` | We wait the longer of our delay and the hint | We respect what the receiver asked for. |
| Database is down while saving | The same delivery is tried again after a short delay; the offset is **not** committed | The offset only moves after a saved result. |
| Retry topic cannot be reached | The dispatch fails and the whole job is tried again | The receiver may get it twice (at-least-once), but the retry is not lost. |
| App crashes | After restart, Kafka gives us messages from the last committed offset | We commit only below the first unfinished message. |
| Rebalance (another worker joins) | Revoked partitions are drained and committed before they move | The new owner does not repeat finished work. |
| Too many deliveries at once | Reading from Kafka pauses; polling goes on so the group still sees us | Kafka keeps the messages; we just read them later. |
| An endpoint fails 10 times in a row | The breaker opens: calls are skipped, messages are parked on `webhook-retry-1m` with the same attempt number | No attempt is used up, so the messages are not pushed to the dead-letter topic by an outage. |
| Redis (breaker) is down | Every call is allowed | Deliveries go on; timeouts and retries still limit the damage. |
| One endpoint is very slow | Its own semaphore fills up; other endpoints still have permits | Bulkhead. Per-endpoint permit is taken **before** the global one. |
| Unreadable message | Copied untouched to `webhook-dlq`, then skipped | It would block its partition forever otherwise; the copy keeps it for a person to look at. |

## 4. Retry schedule (Day 16)

| Attempt that just failed | Next wait (before jitter) | Retry topic |
|---|---|---|
| 1 | 5 s | `webhook-retry-5s` |
| 2 | 1 min | `webhook-retry-1m` |
| 3 | 10 min | `webhook-retry-10m` |
| 4 | 1 h | `webhook-retry-1h` |
| 5 | none: delivery ends as failed | none |

- `max-attempts` is `pulseguard.delivery.retry.max-attempts` (5 = the first try + 4 retries).
- Jitter: the wait is multiplied by a random number from 0.8 to 1.2.
- Why one topic per wait time? A message waiting an hour in the same topic as a 5-second message would block
  everything behind it (Kafka reads a partition in order). Separate topics keep each wait independent.
- The retry message carries `notBefore`. The retry loop waits until that time with `pause()` and `seek` (section 8),
  and never with `Thread.sleep` on the poll thread, or Kafka thinks the consumer is dead.
- Key = endpoint id, so one endpoint's retries stay in order.

## 5. The offset watermark (why we need `OffsetTracker`)

Deliveries finish out of order: message 7 can finish before message 5. If we commit 8 when 7 is done, a crash
loses message 5. So we commit only the **highest offset below which everything is done** (a contiguous
watermark):

```
offsets:   5   6   7   8   9
done:      no  yes yes no  yes     -> commit 5   (5 is the first not done)
after 5 done:                      -> commit 8   (8 is the next not done)
```

Only the poll thread talks to the Kafka consumer (it is not thread-safe). Delivery threads only call `markDone`.

## 6. Rebalance in one paragraph

When a worker joins or leaves, Kafka moves partitions between workers. Before a partition leaves us,
`onPartitionsRevoked` waits (up to `drain-timeout`) for its running deliveries, commits, and forgets the
tracker. If the partition was already taken away (`onPartitionsLost`), committing is not allowed, so we only forget
it; the new owner repeats the unfinished messages. That is safe because of at-least-once + idempotent saves.

## 7. Things to remember when you extend this

1. Save the result **before** you commit the offset or queue the retry.
2. Every write that can repeat needs a unique key (`ON CONFLICT`).
3. Never block the poll thread (no sleep, no slow I/O); use pause/resume.
4. Inject `Clock` wherever time matters, so tests do not sleep.
5. Put a limit on everything: time, concurrency, attempts, queue size.
6. Classify errors first (retryable or permanent); only then decide how to retry.

## 8. Waiting for `notBefore` without blocking (Day 17)

The retry loop is the same `DeliveryPollLoop`, started a second time on the four retry topics (its own consumer
group, because a group must not mix loops that read different topics). When it reads a message whose
`notBefore` is still in the future it does three things, and never sleeps:

1. `seek` the partition back to that message, so it is read again later and not lost;
2. `pause` that partition, so Kafka sends nothing more from it;
3. remember the time. Each loop turn, partitions whose time has come are `resume`d.

Polling continues for the other partitions, so the consumer stays in the group (a consumer that does not call
`poll` for `max.poll.interval.ms` is thrown out). The rest of that partition's records in the same batch are
ignored, because they are behind the held message and will be fetched again after the seek. Two pauses can overlap
(waiting for a time, and backpressure), so the general resume skips partitions that still wait.

## 9. The dead-letter topic (Day 17)

`webhook-dlq` receives two kinds of message:

| What | When | Shape |
|---|---|---|
| A delivery that failed for good | status 4xx that cannot succeed, redirect, endpoint missing/disabled, or attempts used up | The `DeliveryMessage` JSON of the last attempt. The reason is in the `delivery_attempt` row. Status in the database is `DLQ`. |
| An unreadable message (poison pill) | JSON that cannot be parsed | The original text, untouched, with headers `x-source-topic`, `x-source-partition`, `x-source-offset`, `x-error`. |

Order of steps: save the result in the database, then publish to the dead-letter topic, then the offset can be
committed. If publishing fails, the whole message is tried again, so a failed delivery is never silently dropped.
Messages in Kafka are kept for the topic's retention (7 days by default), so replay has to happen in that time.

## 10. The circuit breaker (Day 18)

Retries protect one message. The breaker protects the **endpoint and us**: when a receiver is clearly down, we stop
calling it, so we do not fill our threads and sockets with calls that will time out, and we do not hammer a
receiver that is trying to recover.

```
            10 failures in a row
   CLOSED ------------------------> OPEN
     ^                                |  cooldown over (60 s, doubles, max 30 min)
     |  probe works                   v
     +-------------------------- HALF_OPEN --- probe fails ---> OPEN (cooldown x 2)
```

- **State lives in Redis** (hash `cb:{endpointId}`: `state`, `failures`, `openedAt`, `cooldownMs`, `probeAt`), so all
  workers share one view of the endpoint. A breaker kept in each worker's memory would need 10 failures per worker.
- **Three Lua scripts** (`breaker_acquire`, `breaker_failure`, `breaker_success`). Redis runs a script as one
  step, so check-and-change cannot be split.
- **Single probe:** when the cooldown ends, 50 workers may ask at the same moment. The acquire script changes
  `OPEN` to `HALF_OPEN` in the same step that decides, so exactly one gets `PROBE` and the rest get `REJECT`.
- **Probe that never reports back** (the worker crashed): after `probe-timeout` another worker may probe, so the
  breaker cannot stay half open forever.
- **Late results while OPEN** (calls that started before it opened) are ignored. Otherwise one late success would
  close a breaker that has not proved anything.
- **What counts as a failure:** timeout, connection error, 5xx, 429 (`Retryable`). A 4xx such as 404 is an answer:
  the receiver is alive, so it counts as reachable. An exception from the sender counts as a failure.
- **A refused call is not an attempt.** The dispatcher saves nothing and parks the same message, with the same attempt
  number, on `webhook-retry-1m`. If the breaker is still open when it comes back, it is parked again. So a down
  endpoint cannot use up the retry budget of its messages and push them to the dead-letter topic.
- **Redis down:** the store "fails open": every call is allowed. A breaker is an optimisation; losing it for a
  while must not stop deliveries. (Same choice as the rate limiter.)
- A successful probe deletes the key: nothing is left behind for a healthy endpoint, and the next trip starts at the
  base cooldown again. The key expires after twice the maximum cooldown, so removed endpoints clean themselves up.
- Settings: `pulseguard.breaker.failure-threshold`, `base-cooldown`, `max-cooldown`, `probe-timeout`.

## 11. SSRF guard (Day 19)

SSRF (server-side request forgery): the customer picks the webhook URL, and our server makes the request. Without a
check the customer can point it at **our** network: `http://169.254.169.254/` (cloud credentials),
`http://localhost:6379/` (our Redis), `http://10.0.0.5/admin`.

`SsrfGuard` resolves the host itself and refuses the call if **any** address it resolves to is internal. It blocks
loopback, private ranges, link-local (including `169.254.169.254`), carrier-grade NAT (`100.64/10`, Alibaba metadata),
multicast, reserved and documentation ranges, IPv6 unique-local (`fc00::/7`, AWS `fd00:ec2::254`), and IPv6 forms that
carry an IPv4 address (`::ffff:127.0.0.1`, `::127.0.0.1`, NAT64 `64:ff9b::`, 6to4 `2002::`). Only `http` and `https`
are allowed, and no `user@` part in the URL. A host that cannot be resolved is blocked too.

`GuardedWebhookSender` is the outermost sender: a blocked target is refused before the secret is decrypted or anything
is sent. It is a **permanent** failure (the same URL will be blocked again), so the delivery goes to the dead-letter
topic and the circuit breaker is not touched.

Bypass attempts and why they fail:

| Attempt | Why it fails |
|---|---|
| `127.1`, `2130706433`, `0x7f000001` (other ways to write 127.0.0.1) | We check the address the system resolves, not the text. Either it becomes 127.0.0.1 and is blocked, or it does not resolve and is blocked. |
| `0177.0.0.1` (octal in other tools) | Java reads it as decimal 177.0.0.1. The HTTP client uses the same parser, so guard and client agree where the request goes. |
| `127.0.0.1.nip.io`, a name that points to an internal address | The resolved address is checked, not the name. |
| A name with one public and one private address | Every address is checked, because the client may use any. |
| `::ffff:127.0.0.1`, `::127.0.0.1`, NAT64, 6to4 | The IPv4 address inside is extracted and checked. |
| `http://good.example@127.0.0.1/` | URLs with `user@` are refused. |
| `file:`, `gopher:`, `jar:` URLs | Only http and https. |
| A redirect from a public URL to an internal one | The HTTP client never follows redirects (`followRedirects(NEVER)`). |
| `metadata.google.internal` and similar names | They resolve to `169.254.169.254`, which is blocked. |
| IPv6 zone ids (`fe80::1%eth0`) | Refused. |

**What is NOT closed:** DNS rebinding. The guard resolves a name, then the HTTP client resolves it again to connect;
a hostile DNS server could answer differently the second time. The JVM caches a successful lookup for 30 seconds, so
the second lookup normally returns the checked address, but that is a mitigation, not a guarantee. A full fix connects to
the checked IP directly (with the original host kept for the `Host` header and TLS name), which the JDK `HttpClient`
does not support without a custom resolver. Also, URLs are checked when sent, not when the endpoint is created, because
DNS can change after creation anyway.

**Development mode:** `pulseguard.delivery.allow-private-targets=true` (set in `application.properties` for local
development, where the mock receiver runs on localhost) also allows loopback and private ranges. Link-local and the
metadata address stay blocked in both modes. Production must set it to `false` (the default when absent).

## 12. Endpoint states (Day 19)

| State | Meaning | New events | Queued events |
|---|---|---|---|
| `ACTIVE` | Normal | queued | sent |
| `PAUSED_BY_BREAKER` | The circuit breaker is open | **still queued** | parked until the breaker lets a probe through |
| `DISABLED` | Switched off by a person | not queued | not sent (saved as failed for good and dead-lettered) |

- `ACTIVE → PAUSED_BY_BREAKER` when the breaker opens; `PAUSED_BY_BREAKER → ACTIVE` when the probe works. Both are
  conditional updates (`UPDATE ... WHERE state = :from`), so the breaker can never switch a `DISABLED` endpoint back on.
- **Paused endpoints must keep receiving events.** The matcher uses `ACTIVE` and `PAUSED_BY_BREAKER`. If it used only
  `ACTIVE`, every event during an outage would be dropped at ingest instead of waiting for recovery.
- `POST /endpoints/{id}/enable`: sets `ACTIVE` and clears the breaker in Redis. `POST /endpoints/{id}/disable`: sets
  `DISABLED`. Both clear the matching cache. All three new calls are tenant-scoped: another tenant's id gives 404.
- `POST /endpoints/{id}/test`: sends one signed `pulseguard.test` event now and returns
  `{delivered, httpStatus, latencyMs, error}`. Nothing is saved and the breaker is not told. It is not a transaction,
  so no database connection is held while a slow receiver answers.
- Not done: a rate limit on `/test`. It makes an outbound request per call, so it should get one.

## 13. Replay, audit and alerts (Day 20)

**Replay makes a new delivery; it never edits the old one.** The failed delivery keeps its history. A replay inserts a
new `PENDING` delivery (`replay_of` points at the original), then publishes it to the main topic from attempt 1, so
it gets the full retry ladder again. The payload is copied byte for byte, so the signature is over the same text.

- `POST /api/v1/deliveries/{id}/replay` (header `Idempotency-Key` optional, 1-128 chars) and
  `POST /api/v1/deliveries/replay` (`{endpointId, limit}`, default 500, max 1000). Both answer `202`.
- Only `DLQ` deliveries can be replayed. A missing or disabled endpoint gives `409`. A paused endpoint is allowed:
  the breaker will park the message until a probe works.
- Tenant-scoped: another tenant's delivery id gives `404`, the same as a missing one (no IDOR, no hint it exists).
- `replayed_at` on the original stops a bulk replay from sending the same delivery twice. `replay_audit` records who
  (API key id), what (original and new id), when, the idempotency key and the `bulk_id` that groups a bulk run.
- Same `Idempotency-Key` again returns the first result and sends nothing. The key is unique per tenant (partial
  unique index), so two requests at the same moment cannot both win. A key reused for another delivery gives `409`.
- **Save first, then publish.** If publishing fails, the new delivery and audit row are removed and the original is
  marked replayable again (`undoReplay`), then the client gets `503` and can retry. A PENDING row with no message
  behind it would be a delivery nobody ever sends.
- Bulk stops at the first publish failure and reports `{replayed, failed, more}`. `more = true` means the limit was
  reached and calling again will continue.

**Alerts (draft).** `GET/PUT /api/v1/alert-settings` stores `{enabled, email, onDeadLetter, onEndpointPaused}` per
tenant. The dispatcher calls `AlertService` when a delivery is dead-lettered and when it is the call that really
paused an endpoint (the conditional update changed a row). An alert that fails is logged and ignored: it must never
fail or repeat a delivery that is already done.

- A cooldown (`pulseguard.alerts.cooldown`, default 5 minutes) per tenant, endpoint and kind keeps 1000 failures
  from sending 1000 emails. It is in memory, so with several instances each one alerts once per cooldown.
- The notifier is `LoggingAlertNotifier`: it writes a WARN line. No email is sent yet. A real channel needs its own
  SSRF guard if it posts to a customer-given URL.

**Chaos run (manual).** 1) start the stack, create an endpoint pointing at a receiver you control; 2) send events,
then stop the receiver; 3) watch attempts go 5s, 1m, 10m, 1h and the delivery reach `DLQ` (topic `webhook-dlq`),
and the breaker open (endpoint `PAUSED_BY_BREAKER`); 4) start the receiver and `POST /endpoints/{id}/enable`;
5) `POST /deliveries/{id}/replay` and see it arrive. `ReplayFlowTest` runs the same story in memory.

## 14. Not built yet (so you do not assume it exists)

- Roles. Replay, bulk replay and `PUT /alert-settings` are open to any valid API key of the tenant. "Admin only"
  needs the JWT roles of Day 21.
- A real alert channel (email) and a shared cooldown across instances.
- Closing the DNS rebinding gap completely (see section 11).
- A rate limit on `POST /endpoints/{id}/test`.

## 15. Questions to practise

- Why does a replay create a new delivery instead of resetting the old one?
- What stops a bulk replay, run twice, from sending every delivery twice?
- Why is the new row saved before the message is published, and what undoes it if publishing fails?
- Why does a delivery of another tenant give `404` and not `403`?
 the DNS rebinding gap completely (see section 11).
- A rate limit on `POST /endpoints/{id}/test`.

- Why must "check the state" and "become the probe" be one Lua script and not two Redis calls?
- Why is a refused call not counted as an attempt, and what would happen to a down endpoint's messages if it were?
- Why does a 404 not count as a failure for the breaker, and a 503 does?
- What happens if the probe's worker crashes in the middle of the call?
- Why is it right to let every call through when Redis is down?
- Why is a partition `seek`ed back when its message is early, instead of just skipping the message?
- Why does the retry loop need its own consumer group?
- What would happen to the group if the retry loop called `Thread.sleep(60_000)` on the poll thread?
- Why does an unreadable message go to the dead-letter topic before its offset is committed?
- Why is a retry published **after** the attempt is saved, and what is the cost of that order?
- What goes wrong if all 1000 failed deliveries retry at exactly +5 s? (Thundering herd; jitter.)
- Why can a retry topic not use `Thread.sleep` to wait for `notBefore`?
- Why is the per-endpoint permit taken before the global permit?
- What is the difference between `onPartitionsRevoked` and `onPartitionsLost`, and why can we commit in only one?
