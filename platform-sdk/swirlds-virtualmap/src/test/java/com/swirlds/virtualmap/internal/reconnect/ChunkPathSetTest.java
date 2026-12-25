// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.internal.reconnect;

import static com.swirlds.virtualmap.MerklePathUtils.getLeftGrandChildPath;
import static com.swirlds.virtualmap.MerklePathUtils.getRightGrandChildPath;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ChunkPathSetTest {

    // A tree with about 4B leaves: leaves at ranks 31 and 32, chunk roots at rank 9 (paths 511 to 1022)
    private static final int CHUNK_ROOT_RANK = 9;
    private static final long FIRST_CHUNK_ROOT = (1L << CHUNK_ROOT_RANK) - 1;

    @ParameterizedTest(name = "root {0}, height {1}")
    @CsvSource({
        "511, 22", // the leftmost chunk root, leaves at the first leaf rank
        "511, 23", // the same root, leaves at the last leaf rank (see crossesRankBoundary)
        "1022, 23", // the rightmost chunk root
        "700, 23", // a chunk in the middle
        "1, 9", // a small tree, chunk root rank 1
    })
    @DisplayName("The first and last paths of every rank are kept apart, and their neighbors outside are rejected")
    void rankBoundaries(final long root, final int height) {
        final ChunkPathSet set = new ChunkPathSet(root, height);
        for (int distance = 1; distance <= height; distance++) {
            final long first = getLeftGrandChildPath(root, distance);
            final long last = getRightGrandChildPath(root, distance);
            assertFalse(set.contains(first));
            assertTrue(set.add(first), "First path at distance " + distance);
            assertTrue(set.add(last), "Last path at distance " + distance);
            assertTrue(set.contains(first));
            assertTrue(set.contains(last));
            if (last > first + 1) {
                assertFalse(set.contains(first + 1), "Next to the first path at distance " + distance);
                assertFalse(set.contains(last - 1), "Next to the last path at distance " + distance);
            }
            // The neighbors outside the subtree: in other chunks, or at the end of the previous rank, or at the
            // start of the next one
            assertFalse(set.contains(first - 1));
            assertFalse(set.contains(last + 1));
        }
        assertEquals(2L * height, set.size());
    }

    @Test
    @DisplayName("Adding a path twice counts it once")
    void addTwice() {
        final ChunkPathSet set = new ChunkPathSet(FIRST_CHUNK_ROOT, 23);
        final long path = getLeftGrandChildPath(FIRST_CHUNK_ROOT, 21) + 12_345;
        assertTrue(set.add(path));
        assertFalse(set.add(path));
        assertEquals(1, set.size());
        assertFalse(set.isEmpty());
    }

    @Test
    @DisplayName("Paths outside the subtree are never contained, and can't be added")
    void outsideSubtree() {
        final ChunkPathSet set = new ChunkPathSet(700, 23);
        final long otherChunkPath = getLeftGrandChildPath(701, 21);
        final long tooDeep = getLeftGrandChildPath(700, 24);
        for (final long path : new long[] {otherChunkPath, tooDeep, 699, 0, 3, -1}) {
            assertFalse(set.contains(path), "Path " + path);
            assertThrows(IllegalArgumentException.class, () -> set.add(path), "Path " + path);
        }
        assertTrue(set.isEmpty());
    }

    @Test
    @DisplayName("A rank's bitset is allocated on first use, with 2^distance bits")
    void bitsetBytes() {
        final ChunkPathSet set = new ChunkPathSet(FIRST_CHUNK_ROOT, 23);
        assertEquals(0, set.bitsetBytes());
        set.add(getLeftGrandChildPath(FIRST_CHUNK_ROOT, 21));
        assertEquals((1L << 21) / 8, set.bitsetBytes(), "2^21 bits at distance 21");
        set.add(getRightGrandChildPath(FIRST_CHUNK_ROOT, 21));
        assertEquals((1L << 21) / 8, set.bitsetBytes(), "No new bitset for the same rank");
        set.add(getLeftGrandChildPath(FIRST_CHUNK_ROOT, 3));
        assertEquals((1L << 21) / 8 + Long.BYTES, set.bitsetBytes(), "At least one word for a small rank");
        assertFalse(set.contains(getLeftGrandChildPath(FIRST_CHUNK_ROOT, 12)), "No bitset, not contained");
    }

    @Test
    @DisplayName("Invalid arguments are rejected")
    void invalidArguments() {
        assertThrows(IllegalArgumentException.class, () -> new ChunkPathSet(-1, 10));
        assertThrows(IllegalArgumentException.class, () -> new ChunkPathSet(511, -1));
        assertThrows(IllegalArgumentException.class, () -> new ChunkPathSet(511, ChunkPathSet.MAX_HEIGHT + 1));
    }

    @Test
    @DisplayName("Concurrent adds to the same words and ranks are all kept, and counted once")
    void concurrentAdds() throws InterruptedException {
        final ChunkPathSet set = new ChunkPathSet(FIRST_CHUNK_ROOT, 23);
        final long first = getLeftGrandChildPath(FIRST_CHUNK_ROOT, 21);
        final int threads = 8;
        final int pathsPerThread = 100_000;
        final CountDownLatch start = new CountDownLatch(1);
        final List<Thread> workers = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            final int thread = t;
            // Threads add interleaved paths, so they share every word. Each path is added by two threads
            final Thread worker = new Thread(() -> {
                try {
                    start.await();
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                for (int i = 0; i < pathsPerThread; i++) {
                    set.add(first + ((long) i * threads + thread) / 2);
                }
            });
            worker.start();
            workers.add(worker);
        }
        start.countDown();
        for (final Thread worker : workers) {
            worker.join();
        }
        final long distinct = (long) threads * pathsPerThread / 2;
        assertEquals(distinct, set.size());
        for (long i = 0; i < distinct; i++) {
            final long path = first + i;
            assertTrue(set.contains(path), () -> "Path " + path);
        }
        assertFalse(set.contains(first + distinct));
        assertEquals((1L << 21) / 8, set.bitsetBytes(), "One bitset, even if several threads raced to allocate it");
    }
}
