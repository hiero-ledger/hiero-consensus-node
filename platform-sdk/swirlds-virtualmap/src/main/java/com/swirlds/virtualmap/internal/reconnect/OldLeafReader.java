// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.internal.reconnect;

import com.swirlds.virtualmap.datasource.VirtualLeafBytes;
import com.swirlds.virtualmap.sync.MerkleSynchronizationException;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Checks the learner's old leaves, which are replaced by dirty leaves received from the teacher, on a pool of
 * threads rather than on the threads that receive the leaves.
 *
 * <p>The check reads the old leaf at the same path, which is usually a disk read, and deletes the old key, if it
 * differs. A receiving thread only waits, if too many checks are queued or running. The first failed check fails
 * the next {@link #submit(VirtualLeafBytes)} call, and {@link #awaitAll()}.
 */
public final class OldLeafReader implements AutoCloseable {

    /** The number of checks per thread that may be queued or running. A receiving thread waits when there are more. */
    private static final int MAX_CHECKS_PER_THREAD = 64;

    private final Consumer<VirtualLeafBytes<?>> check;
    private final ReadAheadPool pool;

    /** The first failure of a check. */
    private final AtomicReference<Throwable> error = new AtomicReference<>();

    /**
     * Creates a reader and starts its threads.
     *
     * @param threads the number of threads, positive
     * @param check reads the old leaf at the path of the given new leaf, and deletes it, if needed. Called on the
     *     reader's threads, in any order
     */
    public OldLeafReader(final int threads, @NonNull final Consumer<VirtualLeafBytes<?>> check) {
        this.check = Objects.requireNonNull(check, "check must not be null");
        this.pool = new ReadAheadPool("old-leaf-reader", threads, MAX_CHECKS_PER_THREAD);
    }

    /**
     * Queues a check of the old leaf at the path of the given new leaf. Waits, while too many checks are queued
     * or running.
     *
     * @param newLeaf the new leaf
     * @throws MerkleSynchronizationException if an earlier check failed, if this reader is closed, or if the
     *     current thread is interrupted while waiting
     */
    public void submit(@NonNull final VirtualLeafBytes<?> newLeaf) {
        throwIfFailed();
        final boolean queued;
        try {
            queued = pool.submit(() -> {
                try {
                    check.accept(newLeaf);
                } catch (final Throwable t) {
                    error.compareAndSet(null, t);
                }
            });
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new MerkleSynchronizationException("Interrupted while waiting to read an old leaf", e);
        }
        if (!queued) {
            throw new MerkleSynchronizationException("Old leaf reader is closed");
        }
    }

    /**
     * Waits till all queued checks are complete, and closes this reader. Must be called after all
     * {@link #submit(VirtualLeafBytes)} calls have returned.
     *
     * @throws MerkleSynchronizationException if a check failed, or if the current thread is interrupted while
     *     waiting
     */
    public void awaitAll() {
        try {
            pool.awaitIdle();
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new MerkleSynchronizationException("Interrupted while waiting for old leaf reads", e);
        } finally {
            pool.close();
        }
        throwIfFailed();
    }

    private void throwIfFailed() {
        final Throwable t = error.get();
        if (t != null) {
            throw new MerkleSynchronizationException("Failed to read an old leaf", t);
        }
    }

    /**
     * Returns a short summary of the checks, for reconnect status logs.
     *
     * @return the number of checks queued or running, and the check timings
     */
    @NonNull
    public String getStatus() {
        return pool.getStatus();
    }

    /**
     * Stops this reader, when the reconnect is aborted. Queued checks are skipped, and running checks are waited
     * for, without an interrupt, see {@link ReadAheadPool#close()}. May be called multiple times.
     */
    @Override
    public void close() {
        pool.close();
    }
}
