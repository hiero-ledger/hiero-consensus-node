// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.gossip.impl.network;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.swirlds.base.state.LifecyclePhase;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadFactory;
import java.util.stream.Collectors;
import org.hiero.base.concurrent.framework.config.CompositeThreadNameProvider;
import org.hiero.base.concurrent.framework.config.ThreadConfiguration;
import org.hiero.base.concurrent.manager.ThreadManager;

/**
 * A {@link ThreadManager} which remembers every thread it creates, so tests can check that all of them have terminated.
 */
public class RecordingThreadManager implements ThreadManager {

    private final List<Thread> threads = new CopyOnWriteArrayList<>();

    /**
     * {@inheritDoc}
     */
    @Override
    public Thread createThread(final ThreadGroup threadGroup, final Runnable runnable) {
        final Thread thread = new Thread(threadGroup, runnable);
        threads.add(thread);
        return thread;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public ThreadFactory createThreadFactory(final String component, final String threadName) {
        return new ThreadConfiguration(this)
                .setThreadNameProvider(CompositeThreadNameProvider.createNumbered(component, threadName))
                .buildFactory();
    }

    /**
     * @return all threads created so far
     */
    @NonNull
    public List<Thread> getThreads() {
        return List.copyOf(threads);
    }

    /**
     * Asserts that every thread created so far has terminated. A thread which finished its work may need a moment to
     * actually exit, so each thread is given up to {@code timeout} to do so.
     *
     * @param timeout how long to wait for each thread to exit
     */
    public void assertAllThreadsTerminated(@NonNull final Duration timeout) throws InterruptedException {
        for (final Thread thread : threads) {
            thread.join(timeout);
        }
        final List<Thread> alive = threads.stream().filter(Thread::isAlive).toList();
        assertTrue(
                alive.isEmpty(),
                () -> "Threads still alive: "
                        + alive.stream().map(Thread::getName).collect(Collectors.joining(", ")));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void start() {
        // intentional no-op
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void stop() {
        // intentional no-op
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public LifecyclePhase getLifecyclePhase() {
        return LifecyclePhase.STARTED;
    }
}
