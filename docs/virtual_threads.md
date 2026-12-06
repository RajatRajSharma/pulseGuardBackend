# Virtual threads and bulkheads in the delivery worker

## What is built

```mermaid
flowchart LR
    K[Kafka poll thread<br/>DeliveryConsumer] -->|dispatch each message| X
    subgraph X["virtual threads (one per message, not pooled)"]
        V1[message A to endpoint 1]
        V2[message B to endpoint 1]
        V3[message C to endpoint 2]
    end
    V1 & V2 --> E1["endpoint 1 permits<br/>maxConcurrency"]
    V3 --> E2["endpoint 2 permits<br/>maxConcurrency"]
    E1 & E2 --> G["global permits<br/>5000"]
    G --> H[(HTTP send)]
    H --> DB[(save result)]
    DB -.->|all done| C[commit offset]
```

- `DeliveryConsumer` takes a batch (up to 50 records), calls `DeliveryDispatcher.dispatch` for each, waits for all, then commits.
- `DeliveryDispatcher` runs each message on `Executors.newVirtualThreadPerTaskExecutor()`.
- Each virtual thread takes a permit of its **endpoint**, then a **global** permit, sends, and releases both in `finally`.

## Why virtual threads

- A normal (platform) thread is an OS thread: expensive, so a pool of about 200 is the usual limit. While it waits for a slow receiver it sits idle but cannot be used by anything else.
- A virtual thread is a cheap object scheduled by the JVM. When it blocks on I/O, the JVM parks it and the OS thread runs another virtual thread. Waiting costs almost nothing, so thousands can wait on slow receivers at once, and the code stays simple blocking code (no callbacks).
- Do not pool virtual threads. They are made per task.

## Why two limits

A platform pool limited the load for free. Virtual threads do not, so the limits are explicit:

| Limit | Protects | Without it |
|-------|----------|------------|
| Per endpoint (`maxConcurrency`) | The customer's server | We could send hundreds of parallel calls to one small receiver |
| Global (`pulseguard.delivery.max-in-flight`) | Our sockets and memory | Many endpoints together could open too many connections |

**Order: endpoint first, then global.** If the global permit were taken first, messages waiting for a busy endpoint would sit on global permits and healthy endpoints would starve. This is tested in `DeliveryDispatcherTest.oneSlowEndpointDoesNotBlockHealthyOnes`.

## Review: thread safety and pinning

**Thread safety**
- Shared state is only `gates` (a `ConcurrentHashMap`) and the two kinds of `Semaphore`. `gates.compute` is atomic per key, so two threads never create two permit sets for one endpoint. `Gate` is an immutable record.
- A changed `maxConcurrency` creates a new permit set for new messages. Threads that already hold a permit release the old set they still reference, so no permit is lost or double-released.
- `Endpoint` is read from several threads but never changed by the worker. It was loaded outside a transaction, so it is a detached copy and no lazy loading happens.
- Permits are released in `finally` in both layers, and `permitsAreReleasedWhenTheSenderThrows` checks that a throwing sender does not leak a permit.

**Pinning (a virtual thread stuck to its OS thread)**
- Our code has no `synchronized` block around I/O. We only use `Semaphore` and `ConcurrentHashMap`, which park the virtual thread correctly.
- Pinning happens when a virtual thread blocks inside `synchronized` (or a native call). On Java 21 to 23 that holds the OS thread; Java 24+ (JEP 491) fixed `synchronized`. This machine runs Java 25, but `pom.xml` targets 21: if you deploy on 21, the PostgreSQL driver and other libraries that use `synchronized` around socket I/O can pin. Check with `-Djdk.tracePinnedThreads=full`.
- The JDK `HttpClient` blocking `send` is safe on virtual threads.

**Known limits (on purpose, for now)**
1. The commit waits for the whole batch, so one slow endpoint delays the commit of its batch (up to the 5 s request timeout, longer if it also queues behind its own limit). Other deliveries are not delayed. The offset tracker removes this.
2. If one delivery in a batch fails to save, the whole batch is read again. Successful ones are sent twice; the unique attempt key keeps the data right, the receiver sees a repeat (it can use `X-PulseGuard-Delivery-Id`).
3. `gates` has one small entry per endpoint that received traffic and is never cleaned.
4. Each message loads its endpoint from the database. A cache (like the one used for ingest) can be added later.
5. A paused partition and backpressure (`pause()/resume()`) are not built. The batch size (50) is the only bound on work per poll.
