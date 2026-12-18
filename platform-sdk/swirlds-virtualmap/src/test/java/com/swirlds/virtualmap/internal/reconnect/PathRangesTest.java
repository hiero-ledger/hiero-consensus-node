// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.internal.reconnect;

import static com.swirlds.virtualmap.MerklePathUtils.INVALID_PATH;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.swirlds.virtualmap.internal.reconnect.TopToBottomTraversalOrder.PathRanges;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicIntegerArray;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@DisplayName("TopToBottomTraversalOrder.PathRanges")
class PathRangesTest {

    @Test
    @DisplayName("Paths are taken in the order of ranges, then the queue is empty")
    void fifoOrder() {
        final PathRanges ranges = new PathRanges();
        assertTrue(ranges.isEmpty());
        assertEquals(INVALID_PATH, ranges.poll());

        ranges.add(5, 7);
        ranges.add(20, 20);
        ranges.add(10, 11);
        assertEquals(6, ranges.size());
        assertArrayEquals(new long[] {5, 6, 7, 20, 10, 11}, ranges.toArray());

        assertEquals(5, ranges.poll());
        assertEquals(6, ranges.poll());
        assertEquals(4, ranges.size());
        assertArrayEquals(new long[] {7, 20, 10, 11}, ranges.toArray());

        assertEquals(7, ranges.poll());
        assertEquals(20, ranges.poll());
        assertEquals(10, ranges.poll());
        assertEquals(11, ranges.poll());
        assertEquals(INVALID_PATH, ranges.poll());
        assertEquals(INVALID_PATH, ranges.poll());
        assertTrue(ranges.isEmpty());
        assertEquals(0, ranges.toArray().length);
    }

    @Test
    @DisplayName("A range added after the queue is drained is taken")
    void addAfterDrain() {
        final PathRanges ranges = new PathRanges();
        ranges.add(1, 1);
        assertEquals(1, ranges.poll());
        assertEquals(INVALID_PATH, ranges.poll());
        ranges.add(100, 101);
        assertFalse(ranges.isEmpty());
        assertEquals(100, ranges.poll());
        assertEquals(101, ranges.poll());
        assertEquals(INVALID_PATH, ranges.poll());
    }

    @Test
    @DisplayName("A range is removed by the poll that takes its last path")
    void removedOnLastPath() {
        final PathRanges ranges = new PathRanges();
        final long[] paths = new long[4];

        // A batch claim that ends exactly at the last path of the range
        ranges.add(1, 4);
        assertEquals(4, ranges.poll(paths, 0, 4));
        assertArrayEquals(new long[] {1, 2, 3, 4}, paths);
        assertEquals(0, ranges.rangeCount());
        assertTrue(ranges.isEmpty());
        assertEquals(0, ranges.poll(paths, 0, 4));
        assertEquals(INVALID_PATH, ranges.poll());

        // A single poll of the last path
        ranges.add(10, 11);
        assertEquals(10, ranges.poll());
        assertEquals(1, ranges.rangeCount());
        assertEquals(11, ranges.poll());
        assertEquals(0, ranges.rangeCount());

        // A batch claim past the end of the range, then into the next range
        ranges.add(20, 21);
        ranges.add(30, 32);
        assertEquals(3, ranges.poll(paths, 0, 3));
        assertArrayEquals(new long[] {20, 21, 30}, Arrays.copyOf(paths, 3));
        assertEquals(1, ranges.rangeCount());
        assertArrayEquals(new long[] {31, 32}, ranges.toArray());
    }

    @Test
    @DisplayName("Batch polls take paths in order, across ranges, and put them at the given index")
    void batchPoll() {
        final PathRanges ranges = new PathRanges();
        final long[] paths = new long[10];
        assertEquals(0, ranges.poll(paths, 0, 10), "Empty queue");

        ranges.add(5, 7);
        ranges.add(20, 20);
        ranges.add(10, 13);
        Arrays.fill(paths, -1);
        assertEquals(2, ranges.poll(paths, 1, 2));
        assertArrayEquals(new long[] {-1, 5, 6, -1}, Arrays.copyOf(paths, 4));
        assertEquals(6, ranges.size());

        Arrays.fill(paths, -1);
        assertEquals(4, ranges.poll(paths, 0, 4), "Takes the rest of 5-7, all of 20, and the start of 10-13");
        assertArrayEquals(new long[] {7, 20, 10, 11, -1}, Arrays.copyOf(paths, 5));
        assertEquals(12, ranges.poll(), "Single polls continue after batch polls");
        assertEquals(1, ranges.poll(paths, 0, 10));
        assertEquals(13, paths[0]);
        assertEquals(0, ranges.poll(paths, 0, 10));
        assertEquals(INVALID_PATH, ranges.poll());
        assertTrue(ranges.isEmpty());
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    @DisplayName("Concurrent batch and single polls take every path exactly once")
    void concurrentBatchAndSinglePolls() throws Exception {
        final int pathCount = 400_000;
        final PathRanges ranges = new PathRanges();
        final Random random = new Random(42);
        for (long first = 0; first < pathCount; ) {
            // Mostly drill-down sized ranges, sometimes a large seed range
            final int size = (random.nextInt(100) == 0) ? 1 + random.nextInt(4096) : 1 + random.nextInt(8);
            final long last = Math.min(pathCount - 1, first + size - 1);
            ranges.add(first, last);
            first = last + 1;
        }
        final AtomicIntegerArray taken = new AtomicIntegerArray(pathCount);
        final AtomicBoolean failed = new AtomicBoolean();
        final List<Runnable> tasks = new ArrayList<>();
        for (int t = 0; t < 16; t++) {
            final int thread = t;
            tasks.add(() -> {
                final Random threadRandom = new Random(thread);
                final long[] paths = new long[40];
                while (true) {
                    if (thread % 4 == 0) {
                        final long path = ranges.poll();
                        if (path == INVALID_PATH) {
                            return;
                        }
                        taken.incrementAndGet((int) path);
                    } else {
                        // Put paths at a random index, check nothing is written outside [from, from + count)
                        final int from = threadRandom.nextInt(8);
                        final int max = 1 + threadRandom.nextInt(32);
                        Arrays.fill(paths, -1);
                        final int count = ranges.poll(paths, from, max);
                        if ((count < 0) || (count > max)) {
                            failed.set(true);
                            return;
                        }
                        for (int i = 0; i < paths.length; i++) {
                            final boolean inside = (i >= from) && (i < from + count);
                            if (inside != (paths[i] >= 0)) {
                                failed.set(true);
                                return;
                            }
                        }
                        if (count == 0) {
                            return;
                        }
                        for (int i = from; i < from + count; i++) {
                            taken.incrementAndGet((int) paths[i]);
                        }
                    }
                }
            });
        }
        runConcurrently(tasks);

        assertFalse(failed.get(), "A batch poll returned a wrong count or wrote outside its paths");
        assertTakenOnce(taken);
        assertTrue(ranges.isEmpty());
        assertEquals(0, ranges.rangeCount());
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    @DisplayName("Concurrent polls of single-path ranges take every path exactly once")
    void concurrentDrainOfSinglePathRanges() throws Exception {
        // Single-path ranges maximize races for exhausted ranges: every second poll of a range is past its end
        final int pathCount = 200_000;
        final PathRanges ranges = new PathRanges();
        for (int path = 0; path < pathCount; path++) {
            ranges.add(path, path);
        }
        final AtomicIntegerArray taken = new AtomicIntegerArray(pathCount);
        runConcurrently(16, () -> {
            long path;
            while ((path = ranges.poll()) != INVALID_PATH) {
                taken.incrementAndGet((int) path);
            }
        });
        assertTakenOnce(taken);
        assertTrue(ranges.isEmpty());
        assertEquals(0, ranges.rangeCount());
        assertEquals(INVALID_PATH, ranges.poll());
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    @DisplayName("Concurrent adds and polls take every added path exactly once")
    void concurrentAddsAndPolls() throws Exception {
        final int producers = 8;
        final int consumers = 8;
        final int pathsPerProducer = 50_000;
        final PathRanges ranges = new PathRanges();
        final AtomicIntegerArray taken = new AtomicIntegerArray(producers * pathsPerProducer);
        final CountDownLatch producersDone = new CountDownLatch(producers);
        final AtomicBoolean failed = new AtomicBoolean();

        final List<Runnable> tasks = new ArrayList<>();
        for (int p = 0; p < producers; p++) {
            final int producer = p;
            tasks.add(() -> {
                // Each producer adds ranges of 1 to 8 paths, like drill-down, in its own part of the path space
                final Random random = new Random(producer);
                long next = (long) producer * pathsPerProducer;
                final long end = next + pathsPerProducer;
                while (next < end) {
                    final long last = Math.min(end - 1, next + random.nextInt(8));
                    ranges.add(next, last);
                    next = last + 1;
                }
                producersDone.countDown();
            });
        }
        for (int c = 0; c < consumers; c++) {
            tasks.add(() -> {
                while (true) {
                    // Check if producers are done before polling, so the queue can't get new paths after the
                    // last poll returns nothing
                    final boolean last = producersDone.getCount() == 0;
                    final long path = ranges.poll();
                    if (path != INVALID_PATH) {
                        if ((path < 0) || (path >= taken.length())) {
                            failed.set(true);
                            return;
                        }
                        taken.incrementAndGet((int) path);
                    } else if (last) {
                        return;
                    } else {
                        Thread.onSpinWait();
                    }
                }
            });
        }
        runConcurrently(tasks);

        assertFalse(failed.get(), "A path that was never added was taken");
        assertTakenOnce(taken);
        assertTrue(ranges.isEmpty());
        assertEquals(0, ranges.rangeCount());
    }

    private static void runConcurrently(final int threads, final Runnable task) throws Exception {
        final List<Runnable> tasks = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            tasks.add(task);
        }
        runConcurrently(tasks);
    }

    private static void runConcurrently(final List<Runnable> tasks) throws Exception {
        final ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
        try {
            final CountDownLatch start = new CountDownLatch(1);
            final List<Future<?>> futures = new ArrayList<>();
            for (final Runnable task : tasks) {
                futures.add(pool.submit(() -> {
                    start.await();
                    task.run();
                    return null;
                }));
            }
            start.countDown();
            for (final Future<?> future : futures) {
                future.get();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private static void assertTakenOnce(final AtomicIntegerArray taken) {
        for (int path = 0; path < taken.length(); path++) {
            assertEquals(1, taken.get(path), "Path " + path + " taken " + taken.get(path) + " times");
        }
    }
}
