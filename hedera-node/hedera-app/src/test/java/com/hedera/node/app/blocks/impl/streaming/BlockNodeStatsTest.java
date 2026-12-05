// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.blocks.impl.streaming;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodHandles.Lookup;
import java.lang.invoke.VarHandle;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ConcurrentMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class BlockNodeStatsTest {

    private static final VarHandle blockProofSendTimestampsHandle;

    static {
        try {
            final Class<BlockNodeStats> cls = BlockNodeStats.class;
            final Lookup lookup = MethodHandles.privateLookupIn(cls, MethodHandles.lookup());

            blockProofSendTimestampsHandle = lookup.findVarHandle(cls, "blockProofSendTimestamps", ConcurrentMap.class);
        } catch (final Exception e) {
            throw new RuntimeException(e);
        }
    }

    private BlockNodeStats blockNodeStats;

    @BeforeEach
    void beforeEach() {
        blockNodeStats = new BlockNodeStats();
    }

    @Test
    void test_endOfStream_exceededMaxPermitted() {
        final Instant now = Instant.now();
        assertThat(blockNodeStats.addEndOfStreamAndCheckLimit(now.minusSeconds(3), 2, Duration.ofSeconds(10L)))
                .isFalse();
        assertThat(blockNodeStats.addEndOfStreamAndCheckLimit(now.minusSeconds(2), 2, Duration.ofSeconds(10L)))
                .isFalse();
        assertThat(blockNodeStats.addEndOfStreamAndCheckLimit(now.minusSeconds(1), 2, Duration.ofSeconds(10L)))
                .isTrue();
        assertThat(blockNodeStats.getEndOfStreamCount()).isEqualTo(3);
    }

    @Test
    void test_behindPublisher_exceededMaxPermitted() {
        final Instant now = Instant.now();
        assertThat(blockNodeStats.addBehindPublisherAndCheckLimit(now.minusSeconds(3), 2, Duration.ofSeconds(10L)))
                .isFalse();
        assertThat(blockNodeStats.addBehindPublisherAndCheckLimit(now.minusSeconds(2), 2, Duration.ofSeconds(10L)))
                .isFalse();
        assertThat(blockNodeStats.addBehindPublisherAndCheckLimit(now.minusSeconds(1), 2, Duration.ofSeconds(10L)))
                .isTrue();
        assertThat(blockNodeStats.getBehindPublisherCount()).isEqualTo(3);
    }

    @Test
    void test_behindPublisher_expiredTimestampsPruned() {
        final Instant now = Instant.now();
        // Add timestamps that will be outside the time window
        assertThat(blockNodeStats.addBehindPublisherAndCheckLimit(now.minusSeconds(15), 2, Duration.ofSeconds(10L)))
                .isFalse();
        assertThat(blockNodeStats.addBehindPublisherAndCheckLimit(now.minusSeconds(12), 2, Duration.ofSeconds(10L)))
                .isFalse();
        // Add a recent timestamp - the old ones should be pruned
        assertThat(blockNodeStats.addBehindPublisherAndCheckLimit(now.minusSeconds(1), 2, Duration.ofSeconds(10L)))
                .isFalse();
        // Only the recent timestamp should remain
        assertThat(blockNodeStats.getBehindPublisherCount()).isEqualTo(1);
    }

    @Test
    void test_observerEndOfStream_independentOfEndOfStream() {
        final Instant now = Instant.now();
        assertThat(blockNodeStats.addObserverEndOfStreamAndCheckLimit(now.minusSeconds(3), 2, Duration.ofSeconds(10L)))
                .isFalse();
        assertThat(blockNodeStats.addObserverEndOfStreamAndCheckLimit(now.minusSeconds(2), 2, Duration.ofSeconds(10L)))
                .isFalse();
        assertThat(blockNodeStats.addObserverEndOfStreamAndCheckLimit(now.minusSeconds(1), 2, Duration.ofSeconds(10L)))
                .isTrue();

        // the streaming connection's limit is not affected by the observing connections
        assertThat(blockNodeStats.addEndOfStreamAndCheckLimit(now, 2, Duration.ofSeconds(10L)))
                .isFalse();
        assertThat(blockNodeStats.getObserverEndOfStreamCount()).isEqualTo(3);
        assertThat(blockNodeStats.getEndOfStreamCount()).isEqualTo(1);
    }

    @Test
    void test_observerEndOfStream_prunesExpiredEvents() {
        final Instant now = Instant.now();
        assertThat(blockNodeStats.addObserverEndOfStreamAndCheckLimit(now.minusSeconds(15), 1, Duration.ofSeconds(10L)))
                .isFalse();
        assertThat(blockNodeStats.addObserverEndOfStreamAndCheckLimit(now.minusSeconds(1), 1, Duration.ofSeconds(10L)))
                .isFalse();

        assertThat(blockNodeStats.getObserverEndOfStreamCount()).isEqualTo(1);
    }

    @Test
    void test_behindPublisher_independentOfEndOfStream() {
        final Instant now = Instant.now();
        // Add EndOfStream events
        assertThat(blockNodeStats.addEndOfStreamAndCheckLimit(now.minusSeconds(3), 2, Duration.ofSeconds(10L)))
                .isFalse();
        assertThat(blockNodeStats.addEndOfStreamAndCheckLimit(now.minusSeconds(2), 2, Duration.ofSeconds(10L)))
                .isFalse();
        // EndOfStream count should be 2
        assertThat(blockNodeStats.getEndOfStreamCount()).isEqualTo(2);

        // Add BehindPublisher events
        assertThat(blockNodeStats.addBehindPublisherAndCheckLimit(now.minusSeconds(3), 2, Duration.ofSeconds(10L)))
                .isFalse();
        assertThat(blockNodeStats.addBehindPublisherAndCheckLimit(now.minusSeconds(2), 2, Duration.ofSeconds(10L)))
                .isFalse();
        // BehindPublisher count should be 2 (independent of EndOfStream)
        assertThat(blockNodeStats.getBehindPublisherCount()).isEqualTo(2);
        // EndOfStream count should still be 2
        assertThat(blockNodeStats.getEndOfStreamCount()).isEqualTo(2);
    }

    @Test
    void test_ackLatency_consecutiveHighLatencyAndSwitching() {
        final Duration threshold = Duration.ofMillis(50);
        final int eventsBeforeSwitching = 2;

        // Send and ack with high latency (1)
        blockNodeStats.recordBlockProofSent(1L, Instant.now().minusMillis(100));
        final var res1 =
                blockNodeStats.recordAcknowledgementAndEvaluate(1L, Instant.now(), threshold, eventsBeforeSwitching);
        assertThat(res1.isHighLatency()).isTrue();
        assertThat(res1.consecutiveHighLatencyEvents()).isEqualTo(1);
        assertThat(res1.shouldSwitch()).isFalse();

        // Send and ack with high latency (2) -> should trigger switch and reset counter
        blockNodeStats.recordBlockProofSent(2L, Instant.now().minusMillis(200));
        final var res2 =
                blockNodeStats.recordAcknowledgementAndEvaluate(2L, Instant.now(), threshold, eventsBeforeSwitching);
        assertThat(res2.isHighLatency()).isTrue();
        assertThat(res2.consecutiveHighLatencyEvents()).isEqualTo(2);
        assertThat(res2.shouldSwitch()).isTrue();

        // After switch, counter should be reset; next low latency should keep it at 0
        blockNodeStats.recordBlockProofSent(3L, Instant.now().minusMillis(10));
        final var res3 =
                blockNodeStats.recordAcknowledgementAndEvaluate(3L, Instant.now(), threshold, eventsBeforeSwitching);
        assertThat(res3.isHighLatency()).isFalse();
        assertThat(res3.consecutiveHighLatencyEvents()).isZero();
        assertThat(res3.shouldSwitch()).isFalse();
    }

    @Test
    void test_ackLatency_missingSendTimestampIsNoOp() {
        // No recordBlockSent for block 42; ack should be no-op and not trigger switch
        final var res = blockNodeStats.recordAcknowledgementAndEvaluate(42L, Instant.now(), Duration.ofSeconds(5), 1);
        assertThat(res.isHighLatency()).isFalse();
        assertThat(res.consecutiveHighLatencyEvents()).isGreaterThanOrEqualTo(0);
        assertThat(res.shouldSwitch()).isFalse();
    }

    @Test
    void test_shouldIgnoreBehindPublisher_firstMessageInNewWindow() {
        final Instant now = Instant.now();
        final Duration ignorePeriod = Duration.ofSeconds(5);
        final Duration timeFrame = Duration.ofSeconds(30);

        // First message in new window (queue is empty) should NOT be ignored
        assertThat(blockNodeStats.shouldIgnoreBehindPublisher(now, ignorePeriod, timeFrame))
                .isFalse();

        // Add the timestamp to the queue (simulating what happens after ignore check in real code)
        blockNodeStats.addBehindPublisherAndCheckLimit(now, 1, timeFrame);

        // Second message within ignore period should be ignored
        assertThat(blockNodeStats.shouldIgnoreBehindPublisher(now.plusSeconds(2), ignorePeriod, timeFrame))
                .isTrue();
    }

    @Test
    void test_shouldIgnoreBehindPublisher_afterIgnorePeriodExpires() {
        final Instant now = Instant.now();
        final Duration ignorePeriod = Duration.ofSeconds(5);
        final Duration timeFrame = Duration.ofSeconds(30);

        // First message - should not be ignored
        assertThat(blockNodeStats.shouldIgnoreBehindPublisher(now, ignorePeriod, timeFrame))
                .isFalse();

        // Add the timestamp to the queue
        blockNodeStats.addBehindPublisherAndCheckLimit(now, 1, timeFrame);

        // Message after 5 seconds (ignore period expired) - should NOT be ignored, starts new period
        // Note: The queue still has the first timestamp so it's not a new window
        assertThat(blockNodeStats.shouldIgnoreBehindPublisher(now.plusSeconds(6), ignorePeriod, timeFrame))
                .isFalse();
    }

    @Test
    void test_shouldIgnoreBehindPublisher_newWindowResetsIgnorePeriod() {
        final Instant now = Instant.now();
        final Duration ignorePeriod = Duration.ofSeconds(5);
        final Duration timeFrame = Duration.ofSeconds(30);

        // First message - should not be ignored
        assertThat(blockNodeStats.shouldIgnoreBehindPublisher(now, ignorePeriod, timeFrame))
                .isFalse();

        // Add the timestamp to the queue
        blockNodeStats.addBehindPublisherAndCheckLimit(now, 1, timeFrame);

        // Second message within ignore period - should be ignored
        assertThat(blockNodeStats.shouldIgnoreBehindPublisher(now.plusSeconds(2), ignorePeriod, timeFrame))
                .isTrue();

        // Third message in new window (after timeframe expires, queue empty due to pruning) - should NOT be ignored
        assertThat(blockNodeStats.shouldIgnoreBehindPublisher(now.plusSeconds(35), ignorePeriod, timeFrame))
                .isFalse();
    }

    @Test
    void testRecordBlockProofSent_pruneOldEntries() {
        final int numBlocksToPrime = BlockNodeStats.MAX_BLOCK_PROOF_TRACKING_ENTRIES - 1;
        final ConcurrentMap<Long, Instant> blockProofSendTimestamps = blockProofSendTimestamps();
        long blockNumber = 0;

        for (; blockNumber < numBlocksToPrime; ++blockNumber) {
            blockProofSendTimestamps.put(blockNumber, Instant.now());
        }

        assertThat(blockProofSendTimestamps).hasSize(numBlocksToPrime);

        // we should now be at MAX_SIZE - 1, so adding another entry should prune anything
        blockNodeStats.recordBlockProofSent(++blockNumber, Instant.now());
        assertThat(blockProofSendTimestamps)
                .hasSize(BlockNodeStats.MAX_BLOCK_PROOF_TRACKING_ENTRIES)
                .containsKey(0L); // make sure the oldest key exists

        // now if we add another entry, the oldest should be removed and the new one should exist
        blockNodeStats.recordBlockProofSent(++blockNumber, Instant.now());
        assertThat(blockProofSendTimestamps)
                .hasSize(BlockNodeStats.MAX_BLOCK_PROOF_TRACKING_ENTRIES)
                .containsKey(blockNumber) // make sure the new entry exists
                .doesNotContainKey(0L); // make sure the oldest entry is now removed
    }

    @SuppressWarnings("unchecked")
    private ConcurrentMap<Long, Instant> blockProofSendTimestamps() {
        return (ConcurrentMap<Long, Instant>) blockProofSendTimestampsHandle.get(blockNodeStats);
    }
}
