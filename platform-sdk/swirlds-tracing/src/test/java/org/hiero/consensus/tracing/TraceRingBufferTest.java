// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.tracing;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class TraceRingBufferTest {

    @Test
    void publishAndDrainSingleThreadRoundTrips() {
        final TraceRingBuffer ring = new TraceRingBuffer(16);
        ring.publish(1L, 2L, (byte) 3, 100L, 7L);
        ring.publish(4L, 5L, (byte) 6, 200L, 7L);

        final List<long[]> drained = new ArrayList<>();
        final int count = ring.drainTo(
                (selfId, parentId, point, ts, threadId) ->
                        drained.add(new long[] {selfId, parentId, point, ts, threadId}),
                10);

        assertEquals(2, count);
        assertArrayEquals(new long[] {1L, 2L, 3L, 100L, 7L}, drained.get(0));
        assertArrayEquals(new long[] {4L, 5L, 6L, 200L, 7L}, drained.get(1));
        assertEquals(0L, ring.droppedCount());
    }

    @Test
    void drainReturnsZeroWhenNothingPublished() {
        final TraceRingBuffer ring = new TraceRingBuffer(16);
        final int count = ring.drainTo((selfId, parentId, point, ts, threadId) -> {}, 10);
        assertEquals(0, count);
    }

    @Test
    void concurrentProducersAllRecordsDrainWithoutLoss() throws InterruptedException {
        final int producers = 8;
        final int perProducer = 5_000;
        final TraceRingBuffer ring = new TraceRingBuffer(1 << 16);
        final ExecutorService pool = Executors.newFixedThreadPool(producers);
        final CountDownLatch done = new CountDownLatch(producers);

        for (int p = 0; p < producers; p++) {
            pool.submit(() -> {
                for (int i = 0; i < perProducer; i++) {
                    ring.publish(1L, 0L, (byte) 1, i, 7L);
                }
                done.countDown();
            });
        }
        done.await();
        pool.shutdown();

        final AtomicInteger totalDrained = new AtomicInteger();
        int drainedThisRound;
        do {
            drainedThisRound =
                    ring.drainTo((selfId, parentId, point, ts, threadId) -> totalDrained.incrementAndGet(), 10_000);
        } while (drainedThisRound > 0);

        assertEquals(producers * perProducer, totalDrained.get());
        assertEquals(0L, ring.droppedCount());
    }

    @Test
    void overflowDropsWithoutBlockingOrThrowing() {
        final TraceRingBuffer ring = new TraceRingBuffer(4);
        for (int i = 0; i < 10; i++) {
            ring.publish(i, 0L, (byte) 0, i, 7L);
        }
        assertTrue(ring.droppedCount() > 0);
    }
}
