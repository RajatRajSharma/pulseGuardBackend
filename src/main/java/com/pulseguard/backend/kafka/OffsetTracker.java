package com.pulseguard.backend.kafka;

import java.util.OptionalLong;
import java.util.concurrent.ConcurrentSkipListSet;

/**
 * Tracks the finished work of ONE partition so the committed offset never jumps over an unfinished message.
 *
 * Deliveries finish in any order: with offsets 100..105 in flight, 103 may finish first. Committing 104 then
 * would lose 100, 101 and 102 if the app crashed now. So the safe offset to commit is the lowest offset that
 * is still unfinished (Kafka's committed offset means "everything before this is done").
 *
 * Threads:
 * <ul>
 *   <li>the poll thread calls {@link #register}, {@link #committable}, {@link #committed} (and owns the Kafka consumer);</li>
 *   <li>delivery threads call only {@link #markDone}.</li>
 * </ul>
 * The set of unfinished offsets is concurrent. The two plain fields are read and written by the poll thread only.
 */
public final class OffsetTracker {

    /** Offsets that were handed out and not yet finished. */
    private final ConcurrentSkipListSet<Long> pending = new ConcurrentSkipListSet<>();

    private long nextToRegister = -1;   // highest registered offset + 1, or -1 when nothing was registered
    private long lastCommitted = -1;    // last offset successfully committed, or the starting offset before the first commit

    /** Poll thread: a message with this offset was handed to a delivery thread. */
    public void register(long offset) {
        if (nextToRegister < 0) {
            lastCommitted = offset;     // the first message read is where this group already stands: committing it again adds nothing
        }
        pending.add(offset);
        nextToRegister = Math.max(nextToRegister, offset + 1);
    }

    /** Any thread: the delivery of this offset is finished and saved. Safe to call twice. */
    public void markDone(long offset) {
        pending.remove(offset);
    }

    /**
     * Poll thread: the offset to commit now, or empty if nothing new can be committed.
     * It is the lowest unfinished offset, or, when nothing is unfinished, one past the last registered offset.
     * It does not change any state: call {@link #committed} after the commit succeeded.
     */
    public OptionalLong committable() {
        if (nextToRegister < 0) {
            return OptionalLong.empty();
        }
        // ceiling(0) is the smallest element (offsets are never negative) and returns null, instead of throwing,
        // when a delivery thread has just removed the last one.
        Long lowestUnfinished = pending.ceiling(0L);
        long watermark = lowestUnfinished != null ? lowestUnfinished : nextToRegister;
        return watermark > lastCommitted ? OptionalLong.of(watermark) : OptionalLong.empty();
    }

    /** Poll thread: remember that this offset was committed. */
    public void committed(long offset) {
        lastCommitted = Math.max(lastCommitted, offset);
    }

    /** True while at least one registered message is unfinished. */
    public boolean hasPending() {
        return !pending.isEmpty();
    }
}
