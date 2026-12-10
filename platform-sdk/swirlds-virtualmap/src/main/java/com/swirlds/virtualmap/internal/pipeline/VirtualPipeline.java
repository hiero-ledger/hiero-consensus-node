// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.internal.pipeline;

import static com.swirlds.logging.legacy.LogMarker.EXCEPTION;
import static com.swirlds.logging.legacy.LogMarker.VIRTUAL_MERKLE_STATS;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.hiero.base.concurrent.manager.AdHocThreadManager.getStaticThreadManager;

import com.swirlds.base.function.CheckedSupplier;
import com.swirlds.metrics.api.Metrics;
import com.swirlds.virtualmap.config.VirtualMapConfig;
import com.swirlds.virtualmap.internal.VirtualMapStatistics;
import com.swirlds.virtualmap.internal.VirtualRoot;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hiero.base.concurrent.framework.config.CompositeThreadNameProvider;
import org.hiero.base.concurrent.framework.config.ThreadConfiguration;

/**
 * <p>
 * Manages the lifecycle of {@link VirtualRoot} family objects created via {@link VirtualRoot#copy()}.
 * </p>
 *
 * <p>
 * This pipeline is responsible for enforcing the following invariants and constraints:
 * </p>
 *
 * <hr>
 * <p><strong>General</strong></p>
 *
 * <ul>
 * 	<li>all copies must be <strong>flushed</strong> or <strong>merged</strong> prior to eviction from memory</li>
 * 	<li>a copy can only be <strong>flushed</strong> or <strong>merged</strong>, not both</li>
 * 	<li>no <strong>flushes</strong> or <strong>merges</strong> are processed during copy detachment</li>
 * 	<li>pipelines can be terminated {@link #shutdown(boolean)} when all copies are destroyed or destroy of any copy throws an exception.
 * 	    A terminated pipeline is not required to <strong>flush</strong> or <strong>merge</strong>
 * 		copies before those copies are collected by the java garbage collector.</li>
 * </ul>
 *
 * <hr>
 * <p><strong>Flushing</strong></p>
 * <ul>
 *  <li>only immutable copies can be <strong>flushed</strong></li>
 *  <li>only the oldest released copy can be <strong>flushed</strong></li>
 *  <li>copies with {@link VirtualRoot#shouldBeFlushed()} returning true are guaranteed to be flushed;
 * other copies may be flushed, too</li>
 * 	<li>a copy can be either flushed or merged, but not both</li>
 * </ul>
 *
 * <hr>
 * <p><strong>Merging</strong></p>
 * <ul>
 * 	<li>only destroyed or detached copies can be <strong>merged</strong>
 * 	<li>copies can ony be <strong>merged</strong> into immutable copies</li>
 * 	<li>a copy can be either merged or flushed, but not both</li>
 * </ul>
 *
 * <hr>
 * <p><strong>Hashing</strong></p>
 * <ul>
 * <li>
 * hashes must happen in order, that is the copy from round N must be hashed before the copy from round N+1 is hashed
 * </li>
 * <li>
 * copies must be hashed before they are <strong>flushed</strong>
 * </li>
 * <li>
 * copies must be hashed before they are <strong>merged</strong>
 * </li>
 * <li>
 * the copy that is being <strong>merged</strong> into must be hashed before the merge
 * </li>
 * </ul>
 *
 * <hr>
 * <p><strong>Thread Safety</strong></p>
 * <ul>
 * 	<li><strong>merging</strong> and <strong>flushing</strong> are not thread safe with respect to other
 * 		<strong>merge</strong>/<strong>flush</strong> operations in the general case.</li>
 * 	<li><strong>merged</strong> and <strong>flushing</strong> are not thread safe with respect to hashing on the copies
 * 		being <strong>merged</strong> or <strong>flushed</strong></li>
 * 	<li>terminated pipelines will wait for any <strong>merges</strong> or <strong>flushes</strong> to complete
 * 		before shutting down the pipeline. This method can be called concurrently to all other methods. Any concurrent
 * 		calls that race with this one and come after will not execute.</li>
 * </ul>
 */
public class VirtualPipeline {

    private static final String PIPELINE_COMPONENT = "virtual-pipeline";
    private static final String PIPELINE_THREAD_NAME = "lifecycle";

    private static final Logger logger = LogManager.getLogger(VirtualPipeline.class);

    /**
     * Keeps copies of all {@link VirtualRoot}s that are still part of this pipeline.
     *
     * <p>Copies are removed from this list when destroyed and (flushed or merged).
     */
    private final PipelineList<VirtualRoot> copies;

    private final AtomicInteger undestroyedCopies = new AtomicInteger();

    /**
     * A list of copies that have not yet been hashed. We guarantee that each copy
     * is hashed in order from oldest to newest (relying on the order of
     * {@link #registerCopy(VirtualRoot)} to establish that order). Once hashed, the
     * copy is removed from this deque.
     */
    private final ConcurrentLinkedDeque<VirtualRoot> unhashedCopies;

    /**
     * A reference to the most recent copy. This is the copy that {@link VirtualRoot#onShutdown(boolean)}
     * will be called on.
     */
    private final AtomicReference<VirtualRoot> mostRecentCopy = new AtomicReference<>();

    /**
     * A single-threaded executor on which we perform all flush and merge tasks.
     */
    private final ExecutorService executorService;

    /**
     * A flag that indicates whether hash/flush/merge work is scheduled. It's set to true when
     * a new copy is added to the pipeline, and reset to false right before the work is started.
     */
    private final AtomicBoolean workScheduled = new AtomicBoolean(false);

    /**
     * The configuration for this pipeline. To prevent using static configuration calls, we pass it with the constructor.
     */
    private final VirtualMapConfig config;

    private final VirtualMapStatistics statistics;

    /**
     * Guards {@link #openSnapshotCopies} and {@link #snapshotCopiesOpenSinceNanos}.
     */
    private final Object snapshotCopiesLock = new Object();

    /**
     * The number of data source copies, made to write snapshots of copies in this pipeline, that aren't
     * closed yet. Each of them holds a full copy of the data source's in-memory indexes.
     */
    private int openSnapshotCopies;

    /**
     * The time, as returned by {@link System#nanoTime()}, since some snapshot data source copy has been open
     * without a break. Only valid while {@link #openSnapshotCopies} is positive.
     */
    private long snapshotCopiesOpenSinceNanos;

    /**
     * Create a new pipeline for a family of fast copies on a virtual root.
     */
    public VirtualPipeline(@NonNull final VirtualMapConfig config, @NonNull final String label) {
        this.config = Objects.requireNonNull(config);
        copies = new PipelineList<>();
        unhashedCopies = new ConcurrentLinkedDeque<>();

        executorService = Executors.newSingleThreadExecutor(new ThreadConfiguration(getStaticThreadManager())
                .setThreadNameProvider(
                        CompositeThreadNameProvider.createNumbered(PIPELINE_COMPONENT, PIPELINE_THREAD_NAME))
                .setExceptionHandler((_, ex) -> logger.error(EXCEPTION.getMarker(), "Uncaught exception ", ex))
                .buildFactory());

        statistics = new VirtualMapStatistics(label);
    }

    /**
     * Register all statistics with an object that manages statistics.
     *
     * @param metrics
     * 		reference to the metrics system
     */
    public void registerMetrics(final Metrics metrics) {
        statistics.registerMetrics(metrics);
    }

    /**
     * Registers a data source copy made to write a snapshot of a copy in this pipeline. It must be called
     * before the copy is made, and each call must be followed by {@link #snapshotCopyClosed()} once the copy
     * is closed, also if making the copy fails.
     */
    public void snapshotCopyOpened() {
        synchronized (snapshotCopiesLock) {
            if (openSnapshotCopies == 0) {
                snapshotCopiesOpenSinceNanos = System.nanoTime();
            }
            openSnapshotCopies++;
        }
    }

    /**
     * Unregisters a data source copy registered with {@link #snapshotCopyOpened()}, after it's closed.
     */
    public void snapshotCopyClosed() {
        synchronized (snapshotCopiesLock) {
            if (openSnapshotCopies == 0) {
                throw new IllegalStateException("No snapshot data source copy is open");
            }
            openSnapshotCopies--;
        }
    }

    /**
     * Returns how long data source copies made to write snapshots of copies in this pipeline have been open
     * without a break. Such a copy holds a full copy of the data source's in-memory indexes until the snapshot
     * is written.
     *
     * @return the time since some snapshot data source copy has been open, or null if none is open
     */
    @Nullable
    public Duration snapshotCopiesOpenDuration() {
        synchronized (snapshotCopiesLock) {
            if (openSnapshotCopies == 0) {
                return null;
            }
            return Duration.ofNanos(System.nanoTime() - snapshotCopiesOpenSinceNanos);
        }
    }

    /**
     * Slow down the fast copy operation if total size of all (unreleased) virtual root copies
     * in this pipeline exceeds {@link VirtualMapConfig#getFamilyThrottleThreshold()}.
     */
    private void applyFamilySizeBackpressure() {
        final long sleepTimeMillis = calculateFamilySizeBackpressurePause();
        if (sleepTimeMillis <= 0) {
            return;
        }

        try {
            final long sleepStartTime = System.currentTimeMillis();
            long timeSleptSoFar;
            do {
                MILLISECONDS.sleep(1);
                timeSleptSoFar = System.currentTimeMillis() - sleepStartTime;
                // Virtual map copy may be flushing on the lifecycle thread, while this thread is
                // sleeping. After any flush, total family size is reduced, and the current thread
                // may not sleep any longer. Re-calculate backpressure duration as of now and
                // check it against the time this thread has slept so far
                final long currentSleepTimeMillis = calculateFamilySizeBackpressurePause();
                if ((currentSleepTimeMillis <= 0) || (timeSleptSoFar >= currentSleepTimeMillis)) {
                    break;
                }
            } while (timeSleptSoFar < sleepTimeMillis);

            // Record actual sleep time
            logger.warn(VIRTUAL_MERKLE_STATS.getMarker(), "Total size backpressure: {} ms", timeSleptSoFar);
            statistics.recordFamilySizeBackpressureMs((int) timeSleptSoFar);
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    long calculateFamilySizeBackpressurePause() {
        final long sizeThreshold = config.getFamilyThrottleThreshold();
        if (sizeThreshold <= 0) {
            return 0;
        }
        final long totalSize = currentTotalSize();
        final double ratio = (double) totalSize / sizeThreshold;
        final int over100percentExcess = (int) Math.round((ratio - 1.0) * 100);
        if (over100percentExcess <= 0) {
            return 0;
        }
        return (long) over100percentExcess * over100percentExcess;
    }

    /**
     * Register a fast copy of the map.
     *
     * @param copy
     * 		a mutable copy of the map
     * @throws NullPointerException
     * 		if the copy is null
     */
    public void registerCopy(final VirtualRoot copy) {
        Objects.requireNonNull(copy);

        if (isShutdown()) {
            throw new IllegalStateException(
                    "Registering a copy while pipeline is shutdown: " + copy.getFastCopyVersion());
        }

        if (copy.isImmutable()) {
            throw new IllegalStateException("Only mutable copies may be registered");
        }

        logger.debug(VIRTUAL_MERKLE_STATS.getMarker(), "Register copy {}", copy.getFastCopyVersion());

        undestroyedCopies.getAndIncrement();
        copies.add(copy);
        if (!copy.isHashed()) {
            assert !unhashedCopies.contains(copy);
            unhashedCopies.add(copy);
        }
        mostRecentCopy.set(copy);

        statistics.setPipelineSize(copies.getSize());

        applyFamilySizeBackpressure();
    }

    /**
     * Destroy a copy of the map. The pipeline may still perform operations on the copy
     * at a later time (i.e. merge and flush), and so this method only gives the guarantee
     * that the resources held by the copy will be eventually destroyed.
     */
    public synchronized void destroyCopy(final VirtualRoot copy) {
        if (isShutdown()) {
            logger.warn(
                    VIRTUAL_MERKLE_STATS.getMarker(),
                    "Ignore destroy copy {} after pipeline shutdown",
                    copy.getFastCopyVersion());
            return;
        }

        logger.debug(VIRTUAL_MERKLE_STATS.getMarker(), "Destroy copy {}", copy.getFastCopyVersion());

        final int remainingCopies = undestroyedCopies.decrementAndGet();
        if (remainingCopies < 0) {
            throw new IllegalStateException("copies destroyed too many times");
        }

        scheduleWork();

        if (remainingCopies == 0) {
            // Let pipeline shutdown gracefully, e.g. complete any flushes in progress
            shutdown(false);
        }
    }

    /**
     * Ensure that a given copy is hashed. Will not re-hash if map is already hashed.
     * Will cause older copies of the map to be hashed if they have not yet been hashed.
     *
     * @param copy
     * 		a copy of the map that needs to be hashed
     */
    public void hashCopy(final VirtualRoot copy) {
        for (; ; ) {
            final VirtualRoot unhashedCopy = unhashedCopies.peekFirst();
            if (unhashedCopy == null) {
                break;
            }
            synchronized (unhashedCopy) {
                if (copy.isHashed()) {
                    return;
                }
                // If two threads are in hashCopy() in parallel, for the same copy or different ones,
                // the chances are they can peek the same unhashedCopy from unhashedCopies. When it
                // happens, one thread will wait until the other thread is hashing. The copy is
                // removed from unhashedCopies, but the first thread has already grabbed the reference
                // outside of the synchronized block. When it finally enters the block, unhashedCopy
                // is already hashed by the other thread
                if (!unhashedCopy.isHashed()) {
                    unhashedCopy.computeHash();
                }
                assert unhashedCopy.isHashed();
                unhashedCopies.remove(unhashedCopy);
            }
        }
        if (!copy.isHashed()) {
            throw new IllegalStateException("Failed to hash copy. Most likely copy is not registered to the pipeline");
        }
    }

    /**
     * Waits for any pending flushes or merges to complete and then pauses the pipeline while the
     * given supplier provides a value, and then resumes pipeline operation. Fatal errors happen
     * if the background thread is interrupted.
     *
     * @param label a log/error friendly label to describe the runnable
     * @param supplier the supplier. Cannot be null.
     * @param <V> the type of the value supplied
     * @param <E> the type of exception that may be thrown
     * @return the value supplied by the supplier
     * @throws E if the supplier throws an exception
     */
    public <V, E extends Exception> V pausePipelineAndExecute(final String label, final CheckedSupplier<V, E> supplier)
            throws E {
        Objects.requireNonNull(supplier);
        final CountDownLatch waitForBackgroundThreadToStart = new CountDownLatch(1);
        final CountDownLatch waitForRunnableToFinish = new CountDownLatch(1);
        executorService.execute(() -> {
            waitForBackgroundThreadToStart.countDown();

            try {
                waitForRunnableToFinish.await();
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new RuntimeException(
                        "Fatal error: interrupted while waiting for runnable " + label + " to finish");
            }
        });

        try {
            waitForBackgroundThreadToStart.await();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Fatal error: failed to start " + label);
        }

        try {
            return supplier.get();
        } finally {
            waitForRunnableToFinish.countDown();
        }
    }

    /**
     * Posts a new hash/flush/merge job to the lifecycle thread executor, if no job has been
     * scheduled yet.
     */
    private void scheduleWork() {
        if (workScheduled.compareAndSet(false, true)) {
            executorService.submit(this::doWork);
        }
    }

    /**
     * Wait until the pipeline thread has finished and then return.
     *
     * @param timeout
     * 		the magnitude of the timeout
     * @param unit
     * 		the unit for timeout
     * @return true if the executor service terminated, false if it has not yet terminated when the timeout expired
     * @throws InterruptedException
     * 		if calling thread is interrupted
     */
    public boolean awaitTermination(final long timeout, final TimeUnit unit) throws InterruptedException {
        return executorService.awaitTermination(timeout, unit);
    }

    /**
     * Check if this copy should be flushed.
     */
    private boolean shouldBeFlushed(final VirtualRoot copy) {
        return copy.shouldBeFlushed() // either explicitly marked to flush or based on its size
                && copy.isDestroyed();
    }

    /**
     * Total estimated size of all copies currently registered in this pipeline.
     *
     * @return Total estimated size
     */
    private long currentTotalSize() {
        long totalEstimatedSize = 0;
        for (PipelineListNode<VirtualRoot> node = copies.getFirst(); node != null; node = node.getNext()) {
            final VirtualRoot copy = node.getValue();
            if (!copy.isImmutable()) {
                break;
            }
            final long estimatedSize = copy.estimatedSize();
            totalEstimatedSize += estimatedSize;
        }
        return totalEstimatedSize;
    }

    /**
     * Try to flush a copy. Hash it if necessary.
     *
     * @param copy the copy to flush
     */
    private void flush(final VirtualRoot copy) {
        if (copy.isFlushed()) {
            throw new IllegalStateException("copy is already flushed");
        }
        if (!copy.isHashed()) {
            hashCopy(copy);
        }
        copy.flush();
    }

    /**
     * Copies can only be merged into younger copies that are themselves immutable. Check if that is the case.
     */
    private boolean canBeMerged(final PipelineListNode<VirtualRoot> mergeCandidate) {
        final VirtualRoot copy = mergeCandidate.getValue();
        final PipelineListNode<VirtualRoot> mergeTarget = mergeCandidate.getNext();

        return !copy.shouldBeFlushed() // shouldn't be flushed
                && copy.isDestroyed() // copy must be destroyed
                && mergeTarget != null // target must exist
                && mergeTarget.getValue().isImmutable(); // target must be immutable
    }

    /**
     * Merge a copy. Hash it if necessary. This method will not be called for any copy
     * that does not have a valid merge target (i.e. an immutable one).
     *
     * @param node
     * 		the node containing the copy to merge
     */
    private void merge(final PipelineListNode<VirtualRoot> node) {
        final VirtualRoot copy = node.getValue();

        if (copy.isMerged()) {
            throw new IllegalStateException("copy is already merged");
        }

        if (!copy.isHashed()) {
            hashCopy(copy);
        }

        final VirtualRoot next = node.getNext().getValue();
        if (!next.isHashed()) {
            hashCopy(next);
        }

        copy.merge();
    }

    /**
     * Hash, flush, and merge all copies currently capable of these operations.
     */
    private void hashFlushMerge() {
        PipelineListNode<VirtualRoot> next = copies.getFirst();
        // Iterate from the oldest copy to the newest
        while ((next != null) && !Thread.currentThread().isInterrupted()) {
            final VirtualRoot copy = next.getValue();
            // The newest copy. Nothing can be done to it
            if (!copy.isImmutable()) {
                break;
            }
            if ((next == copies.getFirst()) && shouldBeFlushed(copy)) {
                logger.debug(VIRTUAL_MERKLE_STATS.getMarker(), "Flush {}", copy.getFastCopyVersion());
                flush(copy);
                copies.remove(next);
            } else if (canBeMerged(next)) {
                assert !copy.isMerged();
                logger.debug(VIRTUAL_MERKLE_STATS.getMarker(), "Merge {}", copy.getFastCopyVersion());
                merge(next);
                copies.remove(next);
            }

            next = next.getNext();
        }

        final int pipelineSize = copies.getSize();
        final long totalSize = currentTotalSize();
        statistics.setPipelineSize(pipelineSize);
        statistics.setNodeCacheSize(totalSize);
        logger.debug(
                VIRTUAL_MERKLE_STATS.getMarker(),
                "Pipeline copies size {}, total cache size {}",
                pipelineSize,
                totalSize);
    }

    private void doWork() {
        workScheduled.set(false);
        try {
            hashFlushMerge();
        } catch (final Throwable e) { // NOSONAR: Must cleanup and log if an error occurred since this is on a thread.
            logger.error(EXCEPTION.getMarker(), "exception on virtual pipeline thread", e);
            shutdown(true);
        }
    }

    /**
     * Shutdown the executor service.
     *
     * @param immediately
     * 		If {@code true}, shuts down the service immediately. This will interrupt any threads currently
     * 		running. Useful for when there is an error, or for when the virtual map is no longer in use
     * 		(and therefore any/all pending work will never be used).
     */
    synchronized void shutdown(final boolean immediately) {
        if (!isShutdown()) {
            if (immediately) {
                executorService.shutdownNow();
                fireOnShutdown(true);
            } else {
                executorService.submit(() -> fireOnShutdown(false));
                executorService.shutdown();
            }
        }
    }

    /**
     * Checks whether this pipeline has been shutdown.
     *
     * @return {@code true} if this pipeline has been shutdown and doesn't accept more {@link VirtualRoot} copies,
     * but still may process remaining copies. Use {@link #awaitTermination(long, TimeUnit)} to wait for all copies to be processed.
     */
    private boolean isShutdown() {
        return executorService.isShutdown();
    }

    /**
     * If there is a most-recent copy, calls shutdown on it.
     *
     * @param immediately
     * 		if true then the shutdown is immediate
     */
    private void fireOnShutdown(final boolean immediately) {
        final var copy = mostRecentCopy.get();
        if (copy != null) {
            copy.onShutdown(immediately);
        }
    }

    private static String uppercaseBoolean(final boolean value) {
        return value ? "TRUE" : "FALSE";
    }

    /**
     * This method dumps data about the current state of the pipeline to the log. Useful in emergencies
     * when debugging pipeline failures.
     */
    public void logDebugInfo() {

        final StringBuilder sb = new StringBuilder();

        sb.append("Virtual pipeline dump, ");

        sb.append("  size = ").append(copies.getSize()).append("\n");
        sb.append("Copies listed oldest to newest:\n");

        PipelineListNode<VirtualRoot> next = copies.getFirst();
        int index = 0;
        while (next != null) {
            final VirtualRoot copy = next.getValue();

            sb.append(index);
            sb.append(", flushed = ").append(uppercaseBoolean(copy.isFlushed()));
            sb.append(", merged = ").append(uppercaseBoolean(copy.isMerged()));
            sb.append(", destroyed = ").append(uppercaseBoolean(copy.isDestroyed()));
            sb.append(", hashed = ").append(uppercaseBoolean(copy.isHashed()));
            sb.append("\n");

            index++;
            next = next.getNext();
        }

        sb.append("There is no problem if this has happened during a freeze.\n");
        logger.info(VIRTUAL_MERKLE_STATS.getMarker(), "{}", sb);
    }
}
