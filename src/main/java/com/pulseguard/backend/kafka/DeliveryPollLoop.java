package com.pulseguard.backend.kafka;

import com.pulseguard.backend.config.KafkaTopicConfig;
import com.pulseguard.backend.delivery.DeliveryDispatcher;
import com.pulseguard.backend.delivery.DeliveryMessage;
import com.pulseguard.backend.port.RetryPublisher;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRebalanceListener;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Reads delivery jobs from Kafka and hands each one to a virtual thread (LLD §7).
 *
 * A Kafka consumer is not thread-safe, so ONE thread, the poll thread, does everything that touches it:
 * polling, committing offsets, pausing and resuming. Delivery threads only call {@link OffsetTracker#markDone}.
 * Every loop turn the poll thread commits, per partition, the highest offset below which all deliveries are finished.
 *
 * Crash safety is at-least-once: a delivery can be repeated after a crash, never lost.
 */
public class DeliveryPollLoop implements SmartLifecycle {

    /**
     * @param pauseAbove   stop reading new messages while this many deliveries are unfinished
     * @param resumeBelow  start reading again when unfinished deliveries drop to this number or fewer
     * @param drainTimeout longest wait for unfinished deliveries before giving up a partition or stopping
     * @param retryDelay   wait before trying again when saving a delivery failed (for example the database is down)
     */
    public record Settings(boolean enabled, String name, List<String> topics, Duration pollTimeout,
                           int pauseAbove, int resumeBelow, Duration drainTimeout, Duration retryDelay) {}

    private static final Logger log = LoggerFactory.getLogger(DeliveryPollLoop.class);

    private final Supplier<Consumer<String, String>> consumerSupplier;
    private final ObjectMapper mapper;
    private final DeliveryDispatcher dispatcher;
    private final RetryPublisher deadLetters;
    private final Clock clock;
    private final Settings settings;

    private final AtomicInteger unfinished = new AtomicInteger();   // changed by delivery threads, read by the poll thread
    private volatile boolean running;
    private Thread pollThread;

    // Used by the poll thread only.
    private final Map<TopicPartition, OffsetTracker> trackers = new HashMap<>();
    private Consumer<String, String> consumer;
    private boolean paused;
    /** Partitions whose next message is not due yet, with the time it becomes due. They are paused until then. */
    private final Map<TopicPartition, Instant> waiting = new HashMap<>();

    public DeliveryPollLoop(Supplier<Consumer<String, String>> consumerSupplier, ObjectMapper mapper,
                            DeliveryDispatcher dispatcher, RetryPublisher deadLetters, Clock clock, Settings settings) {
        this.consumerSupplier = consumerSupplier;
        this.mapper = mapper;
        this.dispatcher = dispatcher;
        this.deadLetters = deadLetters;
        this.clock = clock;
        this.settings = settings;
    }

    // ---------------------------------------------------------------- lifecycle

    @Override
    public boolean isAutoStartup() {
        return settings.enabled();   // tests switch the worker off so they need no broker
    }

    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        pollThread = Thread.ofPlatform().name(settings.name()).start(this::run);
    }

    @Override
    public synchronized void stop() {
        running = false;
        if (pollThread != null) {
            try {
                pollThread.join(settings.drainTimeout().plusSeconds(10).toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    // ---------------------------------------------------------------- the poll thread

    private void run() {
        try (Consumer<String, String> c = consumerSupplier.get()) {
            consumer = c;
            c.subscribe(settings.topics(), rebalanceListener);
            while (running) {
                try {
                    resumeDue();
                    ConsumerRecords<String, String> records = c.poll(settings.pollTimeout());
                    Set<TopicPartition> held = new HashSet<>();   // partitions that must wait: skip the rest of their records
                    for (ConsumerRecord<String, String> record : records) {
                        TopicPartition tp = new TopicPartition(record.topic(), record.partition());
                        if (!held.contains(tp) && !accept(record)) {
                            held.add(tp);
                        }
                    }
                    commitFinished(trackers.keySet());
                    adjustPause();
                } catch (RuntimeException e) {
                    log.error("Poll loop error, continuing", e);
                    sleep(Duration.ofSeconds(1));
                }
            }
            // Stopping: give running deliveries a bounded time, then commit what is finished.
            waitForPending(trackers.keySet());
            commitFinished(trackers.keySet());
        } finally {
            running = false;
        }
    }

    /**
     * Registers the offset, then starts the delivery.
     *
     * @return false when the message is not due yet. The partition is then paused and rewound to this message,
     *         and the caller must ignore the later records of the same partition (they are read again later).
     */
    private boolean accept(ConsumerRecord<String, String> record) {
        TopicPartition tp = new TopicPartition(record.topic(), record.partition());
        DeliveryMessage message = parse(record);
        Instant notBefore = message == null ? null : message.notBefore();
        if (notBefore != null && notBefore.isAfter(clock.instant())) {
            consumer.seek(tp, record.offset());
            consumer.pause(List.of(tp));
            waiting.put(tp, notBefore);
            return false;
        }

        OffsetTracker tracker = trackers.computeIfAbsent(tp, key -> new OffsetTracker());
        long offset = record.offset();
        tracker.register(offset);

        if (message == null) {
            // A message that cannot be read will never become readable. Keep it in the dead-letter topic, then move on,
            // otherwise it blocks its partition forever.
            untilSucceeds(() -> deadLetters.publishRaw(KafkaTopicConfig.DLQ, record.key(), record.value(), Map.of(
                            "x-source-topic", record.topic(),
                            "x-source-partition", String.valueOf(record.partition()),
                            "x-source-offset", String.valueOf(record.offset()),
                            "x-error", "unreadable message")),
                    "Unreadable message " + tp + "@" + offset)
                    .whenComplete((ok, error) -> {
                        if (error == null) {
                            tracker.markDone(offset);
                        }
                    });
            return true;
        }
        unfinished.incrementAndGet();
        deliverUntilSaved(message).whenComplete((ok, error) -> {
            unfinished.decrementAndGet();
            if (error == null) {
                tracker.markDone(offset);   // the only thing a delivery thread does with the tracker
            }
            // On error (only when stopping) the offset stays unfinished, so it is not committed and is read again.
        });
        return true;
    }

    private DeliveryMessage parse(ConsumerRecord<String, String> record) {
        try {
            return mapper.readValue(record.value(), DeliveryMessage.class);
        } catch (RuntimeException e) {   // bad JSON, or no value at all
            log.error("Unreadable message at {}-{}@{}", record.topic(), record.partition(), record.offset(), e);
            return null;
        }
    }

    /**
     * Delivers, and if saving the result fails (database down) tries again after a delay, until it works or the loop stops.
     * The offset is never marked done for an unsaved result.
     */
    private CompletableFuture<Void> deliverUntilSaved(DeliveryMessage message) {
        return untilSucceeds(() -> dispatcher.dispatch(message), "Delivery " + message.deliveryId());
    }

    /** Runs the action; if it fails, runs it again after the retry delay, until it works or the loop stops. */
    private CompletableFuture<Void> untilSucceeds(Supplier<CompletableFuture<Void>> action, String what) {
        return action.get().exceptionallyCompose(error -> {
            if (!running) {
                return CompletableFuture.failedFuture(error);
            }
            log.warn("{} failed, trying again in {}: {}", what, settings.retryDelay(), error.toString());
            Executor delayed = CompletableFuture.delayedExecutor(settings.retryDelay().toMillis(), TimeUnit.MILLISECONDS);
            return CompletableFuture.supplyAsync(() -> (Void) null, delayed).thenCompose(x -> untilSucceeds(action, what));
        });
    }

    /** Starts reading again the partitions whose waiting time is over. */
    private void resumeDue() {
        if (waiting.isEmpty()) {
            return;
        }
        Instant now = clock.instant();
        List<TopicPartition> due = waiting.entrySet().stream()
                .filter(entry -> !entry.getValue().isAfter(now)).map(Map.Entry::getKey).toList();
        due.forEach(waiting::remove);
        if (!paused && !due.isEmpty()) {   // while paused for backpressure, the general resume covers them
            consumer.resume(due);
        }
    }

    /** Commits, for the given partitions, the offset below which everything is finished. */
    private void commitFinished(Collection<TopicPartition> partitions) {
        Map<TopicPartition, OffsetAndMetadata> toCommit = new HashMap<>();
        for (TopicPartition tp : partitions) {
            OffsetTracker tracker = trackers.get(tp);
            if (tracker == null) {
                continue;
            }
            OptionalLong offset = tracker.committable();
            if (offset.isPresent()) {
                toCommit.put(tp, new OffsetAndMetadata(offset.getAsLong()));
            }
        }
        if (toCommit.isEmpty()) {
            return;
        }
        try {
            consumer.commitSync(toCommit);
            toCommit.forEach((tp, offset) -> trackers.get(tp).committed(offset.offset()));
        } catch (RuntimeException e) {
            // For example the partition moved to another worker. The next commit covers it, or the other worker repeats it.
            log.warn("Offset commit failed, will try again: {}", e.toString());
        }
    }

    /** Backpressure: when too many deliveries are unfinished, stop reading. Polling goes on, so the group keeps us as a member. */
    private void adjustPause() {
        int now = unfinished.get();
        if (!paused && now >= settings.pauseAbove()) {
            consumer.pause(consumer.assignment());
            paused = true;
            log.warn("Paused reading: {} deliveries unfinished", now);
        } else if (paused && now <= settings.resumeBelow()) {
            Set<TopicPartition> toResume = new HashSet<>(consumer.paused());
            toResume.removeAll(waiting.keySet());   // those still wait for their time
            consumer.resume(toResume);
            paused = false;
            log.info("Resumed reading: {} deliveries unfinished", now);
        }
    }

    /** Waits, up to the drain timeout, until the given partitions have no unfinished deliveries. */
    private void waitForPending(Collection<TopicPartition> partitions) {
        long deadline = System.nanoTime() + settings.drainTimeout().toNanos();
        while (System.nanoTime() < deadline && partitions.stream().anyMatch(this::hasPending)) {
            sleep(Duration.ofMillis(20));
        }
    }

    private boolean hasPending(TopicPartition tp) {
        OffsetTracker tracker = trackers.get(tp);
        return tracker != null && tracker.hasPending();
    }

    private static void sleep(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ---------------------------------------------------------------- rebalance

    /** Kafka calls these methods on the poll thread, from inside poll(). */
    private final ConsumerRebalanceListener rebalanceListener = new ConsumerRebalanceListener() {

        /** Partitions are about to move to another worker. Finish and commit them first, so the new owner does not repeat them. */
        @Override
        public void onPartitionsRevoked(Collection<TopicPartition> revoked) {
            waitForPending(revoked);
            commitFinished(revoked);
            revoked.forEach(waiting::remove);
            revoked.forEach(trackers::remove);   // a delivery still running keeps its own reference and only calls markDone
        }

        /** The partitions are already owned by someone else, so committing is not allowed. Only forget them. */
        @Override
        public void onPartitionsLost(Collection<TopicPartition> lost) {
            lost.forEach(waiting::remove);
            lost.forEach(trackers::remove);
        }

        /** New partitions start paused if reading is currently paused. */
        @Override
        public void onPartitionsAssigned(Collection<TopicPartition> assigned) {
            if (paused) {
                consumer.pause(assigned);
            }
        }
    };

    /** For tests, which call the callbacks from the poll thread because MockConsumer does not call them itself. */
    ConsumerRebalanceListener rebalanceListener() {
        return rebalanceListener;
    }
}
