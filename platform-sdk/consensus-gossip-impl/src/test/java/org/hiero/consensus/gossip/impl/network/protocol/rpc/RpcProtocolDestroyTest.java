// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.gossip.impl.network.protocol.rpc;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import com.swirlds.base.time.Time;
import com.swirlds.config.api.Configuration;
import com.swirlds.config.extensions.test.fixtures.TestConfigBuilder;
import com.swirlds.metrics.api.Metrics;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import org.hiero.base.concurrent.pool.CachedPoolParallelExecutor;
import org.hiero.base.concurrent.throttle.StackTraceDeduplicator;
import org.hiero.consensus.event.IntakeEventCounter;
import org.hiero.consensus.fakes.noop.NoOpMetrics;
import org.hiero.consensus.gossip.impl.gossip.shadowgraph.ShadowgraphSynchronizer;
import org.hiero.consensus.gossip.impl.gossip.sync.SyncMetrics;
import org.hiero.consensus.gossip.impl.network.NetworkMetrics;
import org.hiero.consensus.gossip.impl.network.PeerInfo;
import org.hiero.consensus.gossip.impl.network.RecordingThreadManager;
import org.hiero.consensus.main.model.NodeId;
import org.hiero.consensus.monitoring.FallenBehindMonitor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(60)
class RpcProtocolDestroyTest {

    private static final Duration WAIT = Duration.ofSeconds(10);

    private RecordingThreadManager threadManager;
    private CachedPoolParallelExecutor executor;
    private RpcProtocol protocol;

    @BeforeEach
    void setUp() {
        final Configuration configuration = new TestConfigBuilder().getOrCreateConfig();
        final Metrics metrics = new NoOpMetrics();
        final Time time = Time.getCurrent();
        final NodeId selfId = NodeId.of(0);
        final List<PeerInfo> peers = List.of();
        threadManager = new RecordingThreadManager();
        executor = new CachedPoolParallelExecutor(threadManager, "test-sync");
        protocol = new RpcProtocol(
                configuration,
                metrics,
                time,
                mock(ShadowgraphSynchronizer.class),
                executor,
                mock(IntakeEventCounter.class),
                4,
                new NetworkMetrics(metrics, selfId, peers),
                new SyncMetrics(metrics, time, peers),
                selfId,
                mock(FallenBehindMonitor.class),
                event -> {},
                new StackTraceDeduplicator());
    }

    @Test
    void destroyBeforeStart() throws Exception {
        assertDoesNotThrow(protocol::destroy, "destroying a protocol that was never started should work");
        assertTrue(threadManager.getThreads().isEmpty(), "no threads should have been created");
    }

    @Test
    void destroyInterruptsRunningSyncTasks() throws Exception {
        protocol.start();

        // a sync whose background task (e.g. reading from a peer) never finishes on its own
        final CountDownLatch taskStarted = new CountDownLatch(1);
        final CountDownLatch taskInterrupted = new CountDownLatch(1);
        final Thread peerThread = new Thread(
                () -> {
                    try {
                        executor.doParallelWithHandler(() -> {}, () -> null, () -> {
                            taskStarted.countDown();
                            try {
                                new CountDownLatch(1).await();
                            } catch (final InterruptedException e) {
                                taskInterrupted.countDown();
                                throw e;
                            }
                        });
                    } catch (final Exception e) {
                        // expected, the background task fails when interrupted
                    }
                },
                "test-peer-thread");
        peerThread.start();
        assertTrue(
                taskStarted.await(WAIT.toMillis(), TimeUnit.MILLISECONDS), "the background task should have started");

        protocol.destroy();

        assertEquals(0, taskInterrupted.getCount(), "the background task should have been interrupted");
        peerThread.join(WAIT);
        assertFalse(peerThread.isAlive(), "the thread waiting for the sync should be released");
        threadManager.assertAllThreadsTerminated(WAIT);
    }

    @Test
    void destroyedProtocolRejectsNewSyncTasks() {
        protocol.start();

        protocol.destroy();

        assertThrows(
                RejectedExecutionException.class,
                () -> executor.doParallelWithHandler(() -> {}, () -> null, () -> {}),
                "no sync work should be accepted after destroy");
    }

    @Test
    void destroyIsIdempotent() throws Exception {
        protocol.start();

        protocol.destroy();
        assertDoesNotThrow(protocol::destroy, "destroying twice should work");
        threadManager.assertAllThreadsTerminated(WAIT);
    }

    @Test
    void destroyAfterStop() throws Exception {
        protocol.start();
        protocol.stop();

        assertDoesNotThrow(protocol::destroy, "destroying a stopped protocol should work");
        threadManager.assertAllThreadsTerminated(WAIT);
    }
}
