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
| **Graceful degradation** | If a helper is down, keep the core working. | Rate limiter falls back to in-memory when Redis is down. |
| **Dead-letter queue (DLQ)** | A place for messages that cannot succeed, so they do not block others. | A delivery that used all attempts ends as failed for good (the DLQ topic itself is not built yet). |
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
| All 5 attempts fail | Saved as failed for good with the reason "retries exhausted" | The last error is stored with the delivery. |
| Receiver sends `Retry-After: 120` | We wait the longer of our delay and the hint | We respect what the receiver asked for. |
| Database is down while saving | The same delivery is tried again after a short delay; the offset is **not** committed | The offset only moves after a saved result. |
| Retry topic cannot be reached | The dispatch fails and the whole job is tried again | The receiver may get it twice (at-least-once), but the retry is not lost. |
| App crashes | After restart, Kafka gives us messages from the last committed offset | We commit only below the first unfinished message. |
| Rebalance (another worker joins) | Revoked partitions are drained and committed before they move | The new owner does not repeat finished work. |
| Too many deliveries at once | Reading from Kafka pauses; polling goes on so the group still sees us | Kafka keeps the messages; we just read them later. |
| One endpoint is very slow | Its own semaphore fills up; other endpoints still have permits | Bulkhead. Per-endpoint permit is taken **before** the global one. |
| Unreadable message | Logged and skipped | It would block its partition forever otherwise. |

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
- The retry message carries `notBefore`. The consumer that waits until that time is the next step; it must
  `pause()` the partition and not call `Thread.sleep` on the poll thread, or Kafka thinks the consumer is dead.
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

## 8. Not built yet (so you do not assume it exists)

- The consumer that reads the retry topics and waits for `notBefore`.
- The `webhook-dlq` topic and the status `DLQ` for exhausted deliveries.
- The circuit breaker per endpoint (stop calling a dead receiver) and the SSRF guard.
- Replay of failed deliveries.

## 9. Questions to practise

- Why is a retry published **after** the attempt is saved, and what is the cost of that order?
- What goes wrong if all 1000 failed deliveries retry at exactly +5 s? (Thundering herd; jitter.)
- Why can a retry topic not use `Thread.sleep` to wait for `notBefore`?
- Why is the per-endpoint permit taken before the global permit?
- What is the difference between `onPartitionsRevoked` and `onPartitionsLost`, and why can we commit in only one?
