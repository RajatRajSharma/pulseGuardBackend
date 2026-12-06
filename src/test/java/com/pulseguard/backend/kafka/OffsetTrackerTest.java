package com.pulseguard.backend.kafka;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;

class OffsetTrackerTest {

    private final OffsetTracker tracker = new OffsetTracker();

    private void register(long from, long toInclusive) {
        for (long o = from; o <= toInclusive; o++) {
            tracker.register(o);
        }
    }

    /** Commits what is committable and returns it, like the poll thread does. */
    private Long commit() {
        var next = tracker.committable();
        next.ifPresent(tracker::committed);
        return next.isPresent() ? next.getAsLong() : null;
    }

    @Test
    void nothingRegisteredMeansNothingToCommit() {
        assertThat(tracker.committable()).isEmpty();
    }

    @Test
    void inOrderCompletionCommitsOnePastTheLastFinished() {
        register(100, 102);
        tracker.markDone(100);
        assertThat(commit()).isEqualTo(101L);
        tracker.markDone(101);
        tracker.markDone(102);
        assertThat(commit()).isEqualTo(103L);
    }

    @Test
    void outOfOrderCompletionNeverCommitsPastAGap() {
        register(100, 105);

        tracker.markDone(103);   // finished first
        tracker.markDone(105);
        tracker.markDone(101);
        assertThat(commit()).isNull();                // 100 is still unfinished: nothing is safe to commit

        tracker.markDone(100);
        assertThat(commit()).isEqualTo(102L);         // 100, 101 done; 102 unfinished is the gap

        tracker.markDone(102);
        assertThat(commit()).isEqualTo(104L);         // 103 was already done; 104 unfinished is the gap

        tracker.markDone(104);
        assertThat(commit()).isEqualTo(106L);         // everything finished
    }

    @Test
    void watermarkNeverMovesBackwards() {
        register(0, 2);
        tracker.markDone(0);
        tracker.markDone(1);
        assertThat(commit()).isEqualTo(2L);

        register(3, 4);                                // new messages arrive while 2 is unfinished
        assertThat(commit()).isNull();                 // still 2: already committed, nothing new
    }

    @Test
    void sameOffsetIsNotCommittedTwice() {
        register(0, 0);
        tracker.markDone(0);
        assertThat(commit()).isEqualTo(1L);
        assertThat(commit()).isNull();
    }

    @Test
    void failedCommitCanBeTriedAgain() {
        register(0, 1);
        tracker.markDone(0);
        tracker.markDone(1);
        assertThat(tracker.committable()).hasValue(2L);
        // the commit failed, so committed() was not called: the same offset is offered again
        assertThat(tracker.committable()).hasValue(2L);
    }

    @Test
    void gapsInKafkaOffsetsDoNotBlockTheCommit() {
        tracker.register(10);
        tracker.register(14);                          // offsets 11-13 do not exist (for example a transaction marker)
        tracker.markDone(10);
        tracker.markDone(14);

        assertThat(commit()).isEqualTo(15L);
    }

    @Test
    void markDoneTwiceIsHarmless() {
        register(0, 1);
        tracker.markDone(0);
        tracker.markDone(0);
        assertThat(commit()).isEqualTo(1L);
    }

    @Test
    void hasPendingFollowsUnfinishedWork() {
        register(0, 1);
        assertThat(tracker.hasPending()).isTrue();
        tracker.markDone(0);
        tracker.markDone(1);
        assertThat(tracker.hasPending()).isFalse();
    }

    @Test
    void manyThreadsFinishingInRandomOrderEndWithEverythingCommitted() throws Exception {
        int count = 5000;
        register(0, count - 1);
        List<Long> order = new ArrayList<>();
        for (long o = 0; o < count; o++) {
            order.add(o);
        }
        Collections.shuffle(order);

        CountDownLatch start = new CountDownLatch(1);
        long[] lastSeenOverall = {-1};
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (long offset : order) {
                pool.submit(() -> {
                    start.await();
                    tracker.markDone(offset);
                    return null;
                });
            }
            // The poll thread keeps committing while the others finish; it must never get ahead of a gap.
            start.countDown();
            long lastSeen = -1;
            while (tracker.hasPending()) {
                Long next = commit();
                if (next != null) {
                    assertThat(next).isGreaterThan(lastSeen);
                    lastSeen = next;
                }
            }
            lastSeenOverall[0] = lastSeen;
        }

        // The last commit inside the loop may already have been the final one; then there is nothing new to commit.
        Long last = commit();
        assertThat(last != null ? last : lastSeenOverall[0]).isEqualTo((long) count);
    }
}
