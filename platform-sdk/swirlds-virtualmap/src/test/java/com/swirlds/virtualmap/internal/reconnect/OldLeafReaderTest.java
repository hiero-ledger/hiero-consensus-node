// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.internal.reconnect;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.virtualmap.datasource.VirtualLeafBytes;
import com.swirlds.virtualmap.sync.MerkleSynchronizationException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("OldLeafReader")
class OldLeafReaderTest {

    private static final long WAIT_MS = 10_000;

    private static VirtualLeafBytes<?> leaf(final long path) {
        return new VirtualLeafBytes<>(path, Bytes.wrap(new byte[] {(byte) path}), Bytes.EMPTY);
    }

    @Test
    @DisplayName("A positive number of threads is required")
    void nonPositiveThreadsRejected() {
        assertThrows(IllegalArgumentException.class, () -> new OldLeafReader(0, _ -> {}));
    }

    @Test
    @DisplayName("awaitAll() returns after all checks are complete")
    void awaitAllWaitsForAllChecks() {
        final Set<Long> checked = ConcurrentHashMap.newKeySet();
        final OldLeafReader reader = new OldLeafReader(4, newLeaf -> {
            try {
                Thread.sleep(1);
            } catch (final InterruptedException e) {
                throw new IllegalStateException(e);
            }
            checked.add(newLeaf.path());
        });
        // More than the reader may have queued, so some calls wait
        final int leaves = 1000;
        for (int i = 0; i < leaves; i++) {
            reader.submit(leaf(i));
        }
        reader.awaitAll();
        assertEquals(leaves, checked.size());
        assertTrue(reader.getStatus().startsWith("pending=0, "), reader.getStatus());
        assertThrows(MerkleSynchronizationException.class, () -> reader.submit(leaf(0)), "Closed by awaitAll()");
    }

    @Test
    @DisplayName("A failed check fails the next submit() and awaitAll()")
    void failedCheckReported() throws InterruptedException {
        final IllegalStateException failure = new IllegalStateException("Test");
        final CountDownLatch failed = new CountDownLatch(1);
        final OldLeafReader reader = new OldLeafReader(1, newLeaf -> {
            if (newLeaf.path() == 1) {
                failed.countDown();
                throw failure;
            }
        });
        reader.submit(leaf(1));
        assertTrue(failed.await(WAIT_MS, TimeUnit.MILLISECONDS), "The check should run");
        // The pending permit is released right after the check
        reader.close();

        final MerkleSynchronizationException onSubmit =
                assertThrows(MerkleSynchronizationException.class, () -> reader.submit(leaf(2)));
        assertSame(failure, onSubmit.getCause());
        final MerkleSynchronizationException onAwait =
                assertThrows(MerkleSynchronizationException.class, reader::awaitAll);
        assertSame(failure, onAwait.getCause());
    }

    @Test
    @DisplayName("close() skips queued checks, and waits for a running check without an interrupt")
    void closeSkipsQueuedChecksWithoutInterrupt() throws InterruptedException {
        final CountDownLatch blocked = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicBoolean interrupted = new AtomicBoolean();
        final AtomicInteger checks = new AtomicInteger();
        final OldLeafReader reader = new OldLeafReader(1, _ -> {
            checks.incrementAndGet();
            blocked.countDown();
            try {
                release.await();
            } catch (final InterruptedException e) {
                interrupted.set(true);
            }
        });
        reader.submit(leaf(1));
        reader.submit(leaf(2));
        reader.submit(leaf(3));
        assertTrue(blocked.await(WAIT_MS, TimeUnit.MILLISECONDS), "A check should start");

        final Thread closer = new Thread(reader::close);
        closer.start();
        closer.join(200);
        assertTrue(closer.isAlive(), "close() should wait for the running check");
        release.countDown();
        closer.join(WAIT_MS);
        assertFalse(closer.isAlive(), "close() should complete after the running check");

        assertFalse(interrupted.get(), "The running check must not be interrupted");
        assertEquals(1, checks.get(), "Queued checks should be skipped");
        assertTrue(reader.getStatus().startsWith("pending=0, "), reader.getStatus());
        assertThrows(MerkleSynchronizationException.class, () -> reader.submit(leaf(4)));
    }
}
