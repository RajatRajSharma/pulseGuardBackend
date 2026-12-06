package com.pulseguard.backend.kafka;

import com.pulseguard.backend.config.KafkaTopicConfig;
import com.pulseguard.backend.delivery.DeliveryDispatcher;
import com.pulseguard.backend.delivery.DeliveryMessage;
import com.pulseguard.backend.port.RetryPublisher;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.MockConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Runs the poll loop against Kafka's MockConsumer, so no broker is needed.
 * Work done by the "delivery threads" is replaced by futures that the test completes in any order it likes.
 */
class DeliveryPollLoopTest {

    private static final TopicPartition TP0 = new TopicPartition(KafkaTopicConfig.WEBHOOK_EVENTS, 0);

    private final JsonMapper mapper = JsonMapper.builder().build();
    private final MockConsumer<String, String> consumer = new MockConsumer<>("earliest");
    private final DeliveryDispatcher dispatcher = mock(DeliveryDispatcher.class);
    private final RetryPublisher deadLetters = mock(RetryPublisher.class);
    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-07T10:00:00Z"));
    private final Clock clock = new Clock() {
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now.get(); }
    };
    /** One future per dispatched message, in the order the loop dispatched them (= offset order on one partition). */
    private final List<CompletableFuture<Void>> started = new CopyOnWriteArrayList<>();
    private DeliveryPollLoop loop;

    @BeforeEach
    void setUp() {
        when(deadLetters.publishRaw(any(), any(), any(), any())).thenReturn(CompletableFuture.completedFuture(null));
        when(dispatcher.dispatch(any())).thenAnswer(call -> {
            CompletableFuture<Void> future = new CompletableFuture<>();
            started.add(future);
            return future;
        });
    }

    @AfterEach
    void tearDown() {
        started.forEach(future -> future.complete(null));   // let everything finish so the loop can stop quickly
        if (loop != null) {
            loop.stop();
        }
    }

    private DeliveryPollLoop.Settings settings(int pauseAbove, int resumeBelow, Duration drainTimeout) {
        return new DeliveryPollLoop.Settings(true, "test-poll", List.of(KafkaTopicConfig.WEBHOOK_EVENTS),
                Duration.ofMillis(10), pauseAbove, resumeBelow, drainTimeout, Duration.ofMillis(50));
    }

    private void startWith(DeliveryPollLoop.Settings settings, int validRecords) {
        loop = new DeliveryPollLoop(() -> consumer, mapper, dispatcher, deadLetters, clock, settings);
        consumer.schedulePollTask(() -> {
            consumer.rebalance(List.of(TP0));
            consumer.updateBeginningOffsets(Map.of(TP0, 0L));
            for (int offset = 0; offset < validRecords; offset++) {
                consumer.addRecord(new ConsumerRecord<>(TP0.topic(), 0, offset, "key", validJson()));
            }
        });
        loop.start();
    }

    private String jsonDueAt(Instant notBefore) {
        DeliveryMessage first = DeliveryMessage.firstAttempt(UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), "payment.succeeded", "{}", now.get());
        return mapper.writeValueAsString(first.nextAttempt(notBefore));
    }

    private String validJson() {
        return mapper.writeValueAsString(DeliveryMessage.firstAttempt(UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), "payment.succeeded", "{}", Instant.now()));
    }

    private Long committed() {
        OffsetAndMetadata offset = consumer.committed(Set.of(TP0)).get(TP0);
        return offset == null ? null : offset.offset();
    }

    private void waitUntilStarted(int count) {
        await().atMost(Duration.ofSeconds(5)).until(() -> started.size() >= count);
    }

    private void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void outOfOrderCompletionNeverCommitsPastAGap() {
        startWith(settings(1000, 500, Duration.ofSeconds(2)), 4);
        waitUntilStarted(4);

        started.get(1).complete(null);
        started.get(2).complete(null);
        pause(300);
        assertThat(committed()).isNull();                  // offset 0 is unfinished: nothing is safe

        started.get(0).complete(null);
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(committed()).isEqualTo(3L));   // 3 is unfinished

        started.get(3).complete(null);
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(committed()).isEqualTo(4L));
    }

    @Test
    void unreadableMessageDoesNotBlockTheCommit() {
        loop = new DeliveryPollLoop(() -> consumer, mapper, dispatcher, deadLetters, clock, settings(1000, 500, Duration.ofSeconds(2)));
        consumer.schedulePollTask(() -> {
            consumer.rebalance(List.of(TP0));
            consumer.updateBeginningOffsets(Map.of(TP0, 0L));
            consumer.addRecord(new ConsumerRecord<>(TP0.topic(), 0, 0, "key", "this is not json"));
            consumer.addRecord(new ConsumerRecord<>(TP0.topic(), 0, 1, "key", validJson()));
        });
        loop.start();
        waitUntilStarted(1);

        started.get(0).complete(null);

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(committed()).isEqualTo(2L));
        verify(dispatcher, times(1)).dispatch(any());
    }

    @Test
    void unreadableMessageIsKeptInTheDeadLetterTopicWithItsOrigin() {
        loop = new DeliveryPollLoop(() -> consumer, mapper, dispatcher, deadLetters, clock, settings(1000, 500, Duration.ofSeconds(2)));
        consumer.schedulePollTask(() -> {
            consumer.rebalance(List.of(TP0));
            consumer.updateBeginningOffsets(Map.of(TP0, 0L));
            consumer.addRecord(new ConsumerRecord<>(TP0.topic(), 0, 0, "key", "this is not json"));
        });
        loop.start();

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(committed()).isEqualTo(1L));
        verify(deadLetters).publishRaw(eq(KafkaTopicConfig.DLQ), eq("key"), eq("this is not json"), argThat(headers ->
                "0".equals(headers.get("x-source-offset")) && TP0.topic().equals(headers.get("x-source-topic"))));
    }

    @Test
    void unreadableMessageIsNotCommittedUntilTheDeadLetterIsSaved() {
        CompletableFuture<Void> saved = new CompletableFuture<>();
        when(deadLetters.publishRaw(any(), any(), any(), any())).thenReturn(saved);
        loop = new DeliveryPollLoop(() -> consumer, mapper, dispatcher, deadLetters, clock, settings(1000, 500, Duration.ofSeconds(2)));
        consumer.schedulePollTask(() -> {
            consumer.rebalance(List.of(TP0));
            consumer.updateBeginningOffsets(Map.of(TP0, 0L));
            consumer.addRecord(new ConsumerRecord<>(TP0.topic(), 0, 0, "key", "this is not json"));
        });
        loop.start();
        pause(300);
        assertThat(committed()).isNull();

        saved.complete(null);
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(committed()).isEqualTo(1L));
    }

    @Test
    void aMessageThatIsNotDueYetIsHeldBackAndDeliveredWhenItsTimeComes() {
        Instant due = now.get().plusSeconds(60);
        String held = jsonDueAt(due);
        String behind = validJson();
        loop = new DeliveryPollLoop(() -> consumer, mapper, dispatcher, deadLetters, clock, settings(1000, 500, Duration.ofSeconds(2)));
        consumer.schedulePollTask(() -> {
            consumer.rebalance(List.of(TP0));
            consumer.updateBeginningOffsets(Map.of(TP0, 0L));
            consumer.addRecord(new ConsumerRecord<>(TP0.topic(), 0, 0, "key", held));
            consumer.addRecord(new ConsumerRecord<>(TP0.topic(), 0, 1, "key", behind));   // behind the held one
        });
        loop.start();

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(consumer.paused()).containsExactly(TP0));
        pause(300);
        assertThat(started).isEmpty();                       // neither message was handed over: order is kept
        assertThat(consumer.position(TP0)).isZero();         // rewound to the held message, so nothing is skipped

        // A real broker sends the rewound messages again. MockConsumer forgets what it has returned, so add them again.
        consumer.schedulePollTask(() -> {
            consumer.addRecord(new ConsumerRecord<>(TP0.topic(), 0, 0, "key", held));
            consumer.addRecord(new ConsumerRecord<>(TP0.topic(), 0, 1, "key", behind));
        });
        pause(100);
        now.set(due);
        await().atMost(Duration.ofSeconds(5)).until(() -> started.size() >= 2);
        assertThat(consumer.paused()).isEmpty();
    }

    @Test
    void aHeldPartitionStaysPausedWhenBackpressureEnds() {
        Instant due = now.get().plusSeconds(60);
        loop = new DeliveryPollLoop(() -> consumer, mapper, dispatcher, deadLetters, clock, settings(2, 1, Duration.ofSeconds(2)));
        TopicPartition tp1 = new TopicPartition(KafkaTopicConfig.WEBHOOK_EVENTS, 1);
        consumer.schedulePollTask(() -> {
            consumer.rebalance(List.of(TP0, tp1));
            consumer.updateBeginningOffsets(Map.of(TP0, 0L, tp1, 0L));
            consumer.addRecord(new ConsumerRecord<>(tp1.topic(), 1, 0, "key", jsonDueAt(due)));
            consumer.addRecord(new ConsumerRecord<>(TP0.topic(), 0, 0, "key", validJson()));
            consumer.addRecord(new ConsumerRecord<>(TP0.topic(), 0, 1, "key", validJson()));
        });
        loop.start();
        waitUntilStarted(2);
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(consumer.paused()).containsExactlyInAnyOrder(TP0, tp1));

        started.get(0).complete(null);
        started.get(1).complete(null);                       // backpressure ends

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(consumer.paused()).containsExactly(tp1));
    }

    @Test
    void failedSaveIsRetriedAndTheOffsetIsCommittedOnlyAfterItWorks() {
        when(dispatcher.dispatch(any()))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("db down")))
                .thenReturn(CompletableFuture.completedFuture(null));

        startWith(settings(1000, 500, Duration.ofSeconds(2)), 1);

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(committed()).isEqualTo(1L));
        verify(dispatcher, times(2)).dispatch(any());
    }

    @Test
    void readingPausesWhenTooManyAreUnfinishedAndResumesWhenFewAreLeft() {
        startWith(settings(3, 1, Duration.ofSeconds(2)), 4);
        waitUntilStarted(4);

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(consumer.paused()).containsExactly(TP0));

        started.get(0).complete(null);
        started.get(1).complete(null);                      // 2 unfinished: above the resume level (1)
        pause(300);
        assertThat(consumer.paused()).containsExactly(TP0);

        started.get(2).complete(null);                      // 1 unfinished: at the resume level
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(consumer.paused()).isEmpty());
    }

    @Test
    void revokedPartitionWaitsForRunningDeliveriesThenCommitsThem() {
        startWith(settings(1000, 500, Duration.ofSeconds(5)), 2);
        waitUntilStarted(2);
        started.get(0).complete(null);

        // Kafka calls onPartitionsRevoked on the poll thread, so the test asks the poll thread to do it.
        consumer.schedulePollTask(() -> loop.rebalanceListener().onPartitionsRevoked(List.of(TP0)));
        pause(300);                                          // the revoke is now waiting for offset 1
        started.get(1).complete(null);

        // Without the wait, the revoke would have committed only 1 and dropped the tracker.
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(committed()).isEqualTo(2L));
    }

    @Test
    void revokeGivesUpAfterTheDrainTimeoutAndDoesNotCommitUnfinishedWork() {
        startWith(settings(1000, 500, Duration.ofMillis(200)), 1);
        waitUntilStarted(1);                                 // offset 0 never finishes

        consumer.schedulePollTask(() -> loop.rebalanceListener().onPartitionsRevoked(List.of(TP0)));
        pause(800);

        assertThat(committed()).isNull();                    // the new owner will repeat it: at-least-once
        assertThat(loop.isRunning()).isTrue();               // the loop was not stuck by the revoke
    }

    @Test
    void lostPartitionsAreForgottenWithoutCommitting() {
        startWith(settings(1000, 500, Duration.ofSeconds(2)), 1);
        waitUntilStarted(1);

        consumer.schedulePollTask(() -> loop.rebalanceListener().onPartitionsLost(List.of(TP0)));
        pause(300);
        started.get(0).complete(null);                       // finishes after the partition was lost
        pause(300);

        assertThat(committed()).isNull();                    // committing a lost partition is not allowed
    }
}
