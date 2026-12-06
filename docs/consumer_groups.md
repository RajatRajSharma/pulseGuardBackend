# Consumer groups and rebalancing (what `DeliveryConsumer` does)

## What is built

```mermaid
flowchart LR
    subgraph topic["topic webhook-events (6 partitions)"]
        P0[partition 0]
        P1[partition 1]
        P2[partition 2]
        P3[partition 3]
        P4[partition 4]
        P5[partition 5]
    end
    subgraph group["group pulseguard-dispatcher"]
        A["worker A<br/>DeliveryConsumer"]
        B["worker B<br/>DeliveryConsumer"]
    end
    P0 --> A
    P1 --> A
    P2 --> A
    P3 --> B
    P4 --> B
    P5 --> B
    A -->|signed POST| R[(receiver URL)]
    B -->|signed POST| R
    A -->|record result| DB[(Postgres<br/>delivery, delivery_attempt)]
    B -->|record result| DB
    DB -.->|then commit offset| topic
```

## Consumer group

- A **consumer group** is a set of app instances that share one `group.id` (`pulseguard-dispatcher`).
- Kafka gives every partition to **exactly one** member of the group. So each message is handled by one worker, and a second worker adds speed instead of sending duplicates.
- The most useful workers equal the number of partitions (6). A 7th worker would sit idle.
- A different group id would get its own full copy of every message. That is how a second system (for example analytics) could read the same topic without disturbing delivery.
- The message key is the endpoint id, so one endpoint's messages are always in one partition and are handled by one worker in order.

## Offsets and commit

- Each partition is a numbered log. The group's **committed offset** per partition is "everything before this number is finished".
- `enable.auto.commit=false` and `ack-mode=manual`: `DeliveryConsumer` commits (`ack.acknowledge()`) only after the result is saved in Postgres.
- If the worker dies between sending and committing, the next worker starts from the old offset. The endpoint may get the same webhook twice, but a delivery is never lost. This is **at-least-once**.
- `delivery_attempt` has a unique key `(delivery_id, attempt_no, delivery_created_at)` and the insert uses `ON CONFLICT DO NOTHING`, so the second save of the same attempt changes nothing. Receivers can use `X-PulseGuard-Delivery-Id` to ignore a repeated call.
- `max.poll.records=50` and a batch listener: one poll returns up to 50 messages. They are delivered in parallel on virtual threads (see `virtual_threads.md`) and the offset is committed once, after all of them are saved.

## Rebalancing

A **rebalance** is Kafka re-dividing the partitions among the group members. It happens when:

| Trigger | Example |
|---------|---------|
| A member joins | You start a second worker |
| A member leaves or crashes | Worker B is stopped; no heartbeat for `session.timeout.ms` |
| A member is too slow | No `poll()` within `max.poll.interval.ms` (default 5 min); Kafka assumes it is stuck |
| Partitions change | The topic gets more partitions |

```mermaid
sequenceDiagram
    participant A as worker A
    participant K as Kafka (group coordinator)
    participant B as worker B
    Note over A,K: A owns partitions 0-5
    B->>K: join group
    K->>A: rebalance: give up your partitions
    A->>K: finish current message, commit offset, rejoin
    K->>A: you own 0, 1, 2
    K->>B: you own 3, 4, 5
    Note over B: B starts from the committed offsets
```

What this means for our code:
- During a rebalance the consumers stop reading for a moment, then continue. Nothing is lost.
- Because the offset is committed only after the save, the partition that moves to B restarts at the last committed offset. The batch A was working on, if it was not committed, is handled again by B. These are the duplicates the unique attempt key absorbs.
- Not built yet: the commit waits for the whole batch, so one slow endpoint delays the commit of its batch. A rebalance listener that waits for in-flight deliveries, plus an offset tracker that commits only the contiguous finished offsets, comes next (LLD §7.3).

## When the database is down

`KafkaConsumerConfig` retries the same message every second without limit. The offset is not committed, the partition stops moving, and the backlog grows in Kafka (not in memory). When the database returns, processing continues from the same message.

## Try it end to end (needs Docker and the dev profile)

```bash
docker compose up -d
./mvnw spring-boot:run -Dspring-boot.run.profiles=dev

# 1. Create an endpoint pointing at the mock receiver (replace <KEY> with an API key)
curl -s -X POST localhost:8080/api/v1/endpoints \
  -H "Authorization: Bearer <KEY>" -H "Content-Type: application/json" \
  -d '{"url":"http://localhost:8080/mock/ok","eventTypes":["payment.succeeded"]}'

# 2. Send an event
curl -s -i -X POST localhost:8080/api/v1/events \
  -H "Authorization: Bearer <KEY>" -H "Content-Type: application/json" \
  -d '{"type":"payment.succeeded","payload":{"amount":10}}'
```

Then check the rows (use the Postgres container name from `docker-compose.yaml`):

```sql
SELECT id, status, attempt_count FROM delivery ORDER BY created_at DESC LIMIT 5;
SELECT delivery_id, attempt_no, http_status, latency_ms, error_class FROM delivery_attempt ORDER BY at DESC LIMIT 5;
```

Expected: one `DELIVERED` delivery and one attempt with `http_status = 200`. Use `/mock/fail500` as the URL to get `RETRYING` with `http_status = 500`.

See the group and its lag:

```bash
docker compose exec kafka /opt/kafka/bin/kafka-consumer-groups.sh \
  --bootstrap-server localhost:9092 --describe --group pulseguard-dispatcher
```
