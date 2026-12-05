// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.tracing;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A multi-producer, single-consumer ring buffer of parallel primitive arrays (struct-of-arrays),
 * sized to a power of two and allocated once at construction — zero allocation on the hot
 * publish/drain path. Producers never block: if the consumer falls behind and a producer wraps
 * onto a not-yet-drained slot, that slot's old data is overwritten and counted in
 * {@link #droppedCount()} rather than blocking the producer thread.
 *
 * <p><strong>Known limitation:</strong> overflow safety is guaranteed only when a producer's
 * claim-to-publish window (atomic increment, array writes, and one release barrier) completes
 * before the ring fully laps back onto that slot. Under a pathological stall—such as a GC pause
 * or scheduler preemption—spanning exactly one full lap, a second producer could begin writing
 * the same slot while the first is still in flight, producing a torn record rather than merely
 * stale data. This is accepted as residual risk: the buffer carries diagnostics-only trace data
 * (never consensus-critical state), and the trigger window is astronomically unlikely at the
 * ring capacities used in production (millions of slots).
 */
public final class TraceRingBuffer {

    private static final VarHandle PUBLISHED = MethodHandles.arrayElementVarHandle(int[].class);

    private final int mask;
    private final long[] selfIds;
    private final long[] parentIds;
    private final byte[] points;
    private final long[] timestamps;
    private final long[] threadIds;
    private final int[] published;
    private final AtomicLong claimCursor = new AtomicLong(0);
    private final AtomicLong droppedCount = new AtomicLong(0);
    private long drainedCursor = 0;

    public TraceRingBuffer(final int capacityPowerOfTwo) {
        if (Integer.bitCount(capacityPowerOfTwo) != 1) {
            throw new IllegalArgumentException("capacity must be a power of two, was " + capacityPowerOfTwo);
        }
        this.mask = capacityPowerOfTwo - 1;
        this.selfIds = new long[capacityPowerOfTwo];
        this.parentIds = new long[capacityPowerOfTwo];
        this.points = new byte[capacityPowerOfTwo];
        this.timestamps = new long[capacityPowerOfTwo];
        this.threadIds = new long[capacityPowerOfTwo];
        this.published = new int[capacityPowerOfTwo];
    }

    /** Called by any number of producer threads. Never blocks. */
    public void publish(
            final long selfId, final long parentId, final byte point, final long timestampNanos, final long threadId) {
        final long claimed = claimCursor.getAndIncrement();
        final int slot = (int) (claimed & mask);
        if ((int) PUBLISHED.getVolatile(published, slot) == 1) {
            droppedCount.incrementAndGet();
        }
        selfIds[slot] = selfId;
        parentIds[slot] = parentId;
        points[slot] = point;
        timestamps[slot] = timestampNanos;
        threadIds[slot] = threadId;
        PUBLISHED.setRelease(published, slot, 1);
    }

    /**
     * Called by exactly one consumer thread. Drains up to {@code maxRecords} contiguous
     * already-published slots starting at the last drain position, stopping early if it catches
     * up to a slot a producer hasn't finished publishing yet.
     *
     * @return how many records were actually drained
     */
    public int drainTo(final TraceRecordConsumer consumer, final int maxRecords) {
        int drained = 0;
        while (drained < maxRecords) {
            final int slot = (int) (drainedCursor & mask);
            if ((int) PUBLISHED.getVolatile(published, slot) == 0) {
                break;
            }
            consumer.accept(selfIds[slot], parentIds[slot], points[slot], timestamps[slot], threadIds[slot]);
            PUBLISHED.setRelease(published, slot, 0);
            drainedCursor++;
            drained++;
        }
        return drained;
    }

    /** Count of records overwritten before they were drained (ring wrapped onto unread data). */
    public long droppedCount() {
        return droppedCount.get();
    }
}
