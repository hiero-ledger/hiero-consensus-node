// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.internal.reconnect;

import static com.swirlds.logging.legacy.LogMarker.EXCEPTION;
import static com.swirlds.logging.legacy.LogMarker.RECONNECT;
import static org.hiero.base.concurrent.manager.AdHocThreadManager.getStaticThreadManager;

import edu.umd.cs.findbugs.annotations.NonNull;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hiero.base.concurrent.framework.config.CompositeThreadNameProvider;
import org.hiero.base.concurrent.framework.config.ThreadConfiguration;

/**
 * A fixed pool of threads that read the learner's old state ahead of the threads that need it, with a bounded
 * number of tasks queued or running.
 *
 * <p>{@link #close()} doesn't interrupt running tasks. An interrupt during a {@link java.nio.channels.FileChannel}
 * read closes the channel for all threads that read the file, and the learner's old state is still in use. Queued
 * tasks are skipped instead, and running tasks are waited for.
 *
 * <p>The time tasks wait in the queue and run is measured, see {@link #getStatus()}, to tell whether reads ahead
 * are done in time.
 */
final class ReadAheadPool implements AutoCloseable {

    private static final Logger logger = LogManager.getLogger(ReadAheadPool.class);

    /** How long {@link #close()} waits for running tasks, before it interrupts them. */
    private static final Duration CLOSE_TIMEOUT = Duration.ofSeconds(10);

    private final String name;
    private final ExecutorService executor;
    private final Semaphore permits;
    private final int maxTasks;
    private volatile boolean closed = false;

    private final LongAdder tasksRun = new LongAdder();
    private final LongAdder queueWaitNanos = new LongAdder();
    private final LongAdder runNanos = new LongAdder();

    /**
     * Creates a pool and starts its threads.
     *
     * @param name the name of the pool's threads
     * @param threads the number of threads, positive
     * @param maxTasksPerThread the number of tasks per thread that may be queued or running, positive
     */
    ReadAheadPool(@NonNull final String name, final int threads, final int maxTasksPerThread) {
        this.name = Objects.requireNonNull(name, "name must not be null");
        if (threads <= 0) {
            throw new IllegalArgumentException("Wrong number of " + name + " threads: " + threads);
        }
        if (maxTasksPerThread <= 0) {
            throw new IllegalArgumentException("Wrong number of " + name + " tasks per thread: " + maxTasksPerThread);
        }
        this.maxTasks = threads * maxTasksPerThread;
        this.permits = new Semaphore(maxTasks);
        this.executor = Executors.newFixedThreadPool(
                threads,
                new ThreadConfiguration(getStaticThreadManager())
                        .setThreadNameProvider(CompositeThreadNameProvider.createNumbered("virtualmap", name))
                        .setExceptionHandler(
                                (_, e) -> logger.error(EXCEPTION.getMarker(), "Uncaught exception in {}", name, e))
                        .buildFactory());
    }

    /**
     * Queues a task. Waits, while too many tasks are queued or running.
     *
     * @param task the task
     * @return true if the task is queued, false if this pool is closed
     * @throws InterruptedException if the current thread is interrupted while waiting
     */
    boolean submit(@NonNull final Runnable task) throws InterruptedException {
        // Released when the task is complete or skipped
        permits.acquire();
        if (closed) {
            permits.release();
            return false;
        }
        final long submitted = System.nanoTime();
        try {
            executor.execute(() -> run(task, submitted));
            return true;
        } catch (final RejectedExecutionException e) {
            // Closed
            permits.release();
            return false;
        }
    }

    private void run(final Runnable task, final long submitted) {
        try {
            if (closed) {
                return;
            }
            final long started = System.nanoTime();
            queueWaitNanos.add(started - submitted);
            try {
                task.run();
            } finally {
                runNanos.add(System.nanoTime() - started);
                tasksRun.increment();
            }
        } finally {
            permits.release();
        }
    }

    /**
     * Waits till all tasks queued so far are complete. Tasks queued meanwhile are waited for too.
     *
     * @throws InterruptedException if the current thread is interrupted while waiting
     */
    void awaitIdle() throws InterruptedException {
        // Every queued or running task holds a permit
        permits.acquire(maxTasks);
        permits.release(maxTasks);
    }

    /**
     * @return the number of tasks queued or running
     */
    int pending() {
        return maxTasks - permits.availablePermits();
    }

    /**
     * Returns a short summary of the tasks, for reconnect status logs.
     *
     * @return the number of tasks queued or running, and the average time tasks waited in the queue and ran
     */
    @NonNull
    String getStatus() {
        final long tasks = tasksRun.sum();
        return "pending=" + pending()
                + ", avgQueueWaitMicros=" + averageMicros(queueWaitNanos, tasks)
                + ", avgRunMicros=" + averageMicros(runNanos, tasks);
    }

    private static long averageMicros(final LongAdder totalNanos, final long count) {
        return (count == 0) ? 0 : TimeUnit.NANOSECONDS.toMicros(totalNanos.sum() / count);
    }

    /**
     * Stops this pool. Queued tasks are skipped, and running tasks are waited for, without an interrupt, for a
     * short while. Later tasks aren't queued. May be called multiple times.
     */
    @Override
    public void close() {
        closed = true;
        executor.shutdown();
        try {
            if (!executor.awaitTermination(CLOSE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                logger.warn(RECONNECT.getMarker(), "{} tasks didn't complete in {}, interrupting", name, CLOSE_TIMEOUT);
                executor.shutdownNow();
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            executor.shutdownNow();
        }
    }
}
