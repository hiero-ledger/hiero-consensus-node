// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.adapter.transaction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.base.test.fixtures.time.FakeTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.hiero.base.utility.ByteUtils;
import org.hiero.consensus.fakes.noop.NoOpMetrics;
import org.hiero.consensus.main.model.TimestampedTransaction;
import org.hiero.consensus.main.model.TransactionLimits;
import org.hiero.consensus.model.status.PlatformStatus;
import org.hiero.consensus.test.fixtures.Randotron;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class TransactionPoolNexusTest {

    static final int MAX_TX_BYTES_PER_EVENT = 245_760;
    static final int TX_MAX_BYTES = 6_144;
    static final int TX_QUEUE_SIZE = 100_000;

    TransactionPoolNexus nexus;
    FakeTime fakeTime;

    @BeforeEach
    public void beforeEach() {
        fakeTime = new FakeTime();
        final TransactionLimits txConfig = new TransactionLimits(TX_MAX_BYTES, MAX_TX_BYTES_PER_EVENT);
        nexus = new TransactionPoolNexus(
                txConfig,
                TX_QUEUE_SIZE,
                TransactionPoolNexus.DEFAULT_MAXIMUM_PERMISSIBLE_UNHEALTHY_DURATION,
                new NoOpMetrics(),
                fakeTime);
        nexus.updatePlatformStatus(PlatformStatus.ACTIVE);
    }

    @ParameterizedTest
    @MethodSource("testSubmitApplicationTransactionArgs")
    void testSubmitApplicationTransaction(final int txNumBytes, final boolean shouldSucceed) {
        final Randotron rand = Randotron.create();
        final Bytes tx = Bytes.wrap(rand.nextByteArray(txNumBytes));

        assertEquals(shouldSucceed, nexus.submitApplicationTransaction(tx));
    }

    static List<Arguments> testSubmitApplicationTransactionArgs() {
        return List.of(
                Arguments.of(TX_MAX_BYTES - 1, true),
                Arguments.of(TX_MAX_BYTES, true),
                Arguments.of(TX_MAX_BYTES + 1, false));
    }

    @Test
    void testGetTransactionsWithLargeTransactions() {
        final Randotron rand = Randotron.create();

        // create several transactions of varying sizes and submit them, such that there will be multiple events
        int rem = MAX_TX_BYTES_PER_EVENT;
        int numCreated = 0;
        while (rem >= TX_MAX_BYTES) {
            final int txSize = rand.nextPositiveInt(TX_MAX_BYTES);
            rem -= txSize;
            numCreated++;
            final Bytes tx = Bytes.wrap(rand.nextByteArray(txSize));
            assertTrue(nexus.submitApplicationTransaction(tx));
        }

        // create one more transaction that is the max size. this tx will be forced into a new event
        final Bytes tx = Bytes.wrap(rand.nextByteArray(TX_MAX_BYTES));
        assertTrue(nexus.submitApplicationTransaction(tx));

        // get the transactions
        // this should happen in two batches, the first will all of the random size transactions created in the loop
        // above, followed by a second batch that should be just the single large transaction submitted last
        final List<TimestampedTransaction> firstBatch = nexus.getTransactionsForEvent();
        assertNotNull(firstBatch);
        assertEquals(numCreated, firstBatch.size());

        // loop through the transactions and make sure the size does not exceed what we expect
        final long firstBatchBytesLength = firstBatch.stream()
                .map(TimestampedTransaction::transaction)
                .map(Bytes::length)
                .reduce(0L, Long::sum);
        assertTrue(
                firstBatchBytesLength <= MAX_TX_BYTES_PER_EVENT,
                "Total number of bytes in the batch (" + firstBatchBytesLength + ") exceeds max allowed ("
                        + MAX_TX_BYTES_PER_EVENT + ")");

        // get the second batch; it should be just the final transaction
        final List<TimestampedTransaction> secondBatch = nexus.getTransactionsForEvent();
        assertNotNull(secondBatch);
        assertEquals(1, secondBatch.size());
        assertEquals(TX_MAX_BYTES, secondBatch.getFirst().transaction().length());

        // and just for fun, make sure there aren't any more batches
        final List<TimestampedTransaction> thirdBatch = nexus.getTransactionsForEvent();
        assertNotNull(thirdBatch);
        assertTrue(thirdBatch.isEmpty());
    }

    @Test
    void testTransactionTimestamps() {
        nexus.updatePlatformStatus(PlatformStatus.ACTIVE);

        // Record the initial time and advance it slightly to establish baseline
        final Instant initialTime = fakeTime.now();
        fakeTime.tick(Duration.ofMillis(10));

        // Submit first transaction
        final Instant firstTxTime = fakeTime.now();
        final Bytes firstTx = Bytes.wrap(ByteUtils.intToByteArray(1));
        assertTrue(nexus.submitApplicationTransaction(firstTx));

        // Advance time before submitting second transaction
        fakeTime.tick(Duration.ofMillis(100));
        final Instant secondTxTime = fakeTime.now();
        final Bytes secondTx = Bytes.wrap(ByteUtils.intToByteArray(2));
        assertTrue(nexus.submitApplicationTransaction(secondTx));

        // Advance time again before third transaction
        fakeTime.tick(Duration.ofSeconds(1));
        final Instant thirdTxTime = fakeTime.now();
        final Bytes thirdTx = Bytes.wrap(ByteUtils.intToByteArray(3));
        assertTrue(nexus.submitApplicationTransaction(thirdTx));

        // Get transactions for event
        final List<TimestampedTransaction> transactions = nexus.getTransactionsForEvent();

        // Validate we got all three transactions
        assertNotNull(transactions);
        assertEquals(3, transactions.size());

        // Validate timestamps are correct and in order
        final TimestampedTransaction firstTimestamped = transactions.get(0);
        final TimestampedTransaction secondTimestamped = transactions.get(1);
        final TimestampedTransaction thirdTimestamped = transactions.get(2);

        // Verify transaction data matches
        assertEquals(firstTx, firstTimestamped.transaction());
        assertEquals(secondTx, secondTimestamped.transaction());
        assertEquals(thirdTx, thirdTimestamped.transaction());

        // Verify timestamps match when transactions were submitted
        assertEquals(firstTxTime, firstTimestamped.receivedTime());
        assertEquals(secondTxTime, secondTimestamped.receivedTime());
        assertEquals(thirdTxTime, thirdTimestamped.receivedTime());

        // Verify timestamps are in chronological order
        assertTrue(firstTimestamped.receivedTime().isBefore(secondTimestamped.receivedTime()));
        assertTrue(secondTimestamped.receivedTime().isBefore(thirdTimestamped.receivedTime()));

        // Verify all timestamps are after initial time
        assertTrue(firstTimestamped.receivedTime().isAfter(initialTime));
        assertTrue(secondTimestamped.receivedTime().isAfter(initialTime));
        assertTrue(thirdTimestamped.receivedTime().isAfter(initialTime));
    }

    /**
     * Verifies that the default 1-second unhealthy threshold causes transaction rejections
     * when the platform is unhealthy for longer than that duration — reproducing the CI flake
     * where CPU-starved subprocess nodes trip the health check under concurrent load.
     */
    @Test
    void testDefaultThresholdRejectsWhenUnhealthyTooLong() {
        final Bytes tx = Bytes.wrap(new byte[] {1, 2, 3});

        // Healthy platform accepts transactions
        assertTrue(nexus.submitApplicationTransaction(tx));

        // Report unhealthy for exactly 1 second — already unhealthy (isLessThan is strict: 1s < 1s is false)
        nexus.reportUnhealthyDuration(Duration.ofSeconds(1));
        assertFalse(nexus.submitApplicationTransaction(tx));

        // Report unhealthy for longer than 1 second — still rejects
        nexus.reportUnhealthyDuration(Duration.ofMillis(1001));
        assertFalse(nexus.submitApplicationTransaction(tx));

        // Recovery: report healthy again
        nexus.reportUnhealthyDuration(Duration.ZERO);
        assertTrue(nexus.submitApplicationTransaction(tx));
    }

    /**
     * Verifies that increasing the unhealthy threshold allows the platform to tolerate
     * longer periods of unhealthiness without rejecting transactions — the fix for
     * CI flakiness caused by CPU starvation under concurrent subprocess tests.
     */
    @Test
    void testIncreasedThresholdToleratesLongerUnhealthyDuration() {
        final TransactionLimits txConfig = new TransactionLimits(TX_MAX_BYTES, MAX_TX_BYTES_PER_EVENT);
        final var tolerantNexus =
                new TransactionPoolNexus(txConfig, TX_QUEUE_SIZE, Duration.ofSeconds(5), new NoOpMetrics(), fakeTime);
        tolerantNexus.updatePlatformStatus(PlatformStatus.ACTIVE);

        final Bytes tx = Bytes.wrap(new byte[] {1, 2, 3});

        // Unhealthy for 1 second — would fail with default, but accepted with 5s threshold
        tolerantNexus.reportUnhealthyDuration(Duration.ofSeconds(1));
        assertTrue(tolerantNexus.submitApplicationTransaction(tx));

        // Unhealthy for 3 seconds — still within 5s threshold
        tolerantNexus.reportUnhealthyDuration(Duration.ofSeconds(3));
        assertTrue(tolerantNexus.submitApplicationTransaction(tx));

        // Unhealthy for 5 seconds — at threshold, now rejects
        tolerantNexus.reportUnhealthyDuration(Duration.ofSeconds(5));
        assertFalse(tolerantNexus.submitApplicationTransaction(tx));
    }

    @Test
    void submitApplicationTransactionWithTraceIdThreadsItThrough() {
        final Bytes tx = Bytes.wrap(new byte[] {1, 2, 3});
        assertTrue(nexus.submitApplicationTransaction(tx, 42L));

        final var transactions = nexus.getTransactionsForEvent();
        assertEquals(1, transactions.size());
        assertEquals(42L, transactions.get(0).traceId());
    }

    @Test
    void submitApplicationTransactionWithoutTraceIdDefaultsToZero() {
        final Bytes tx = Bytes.wrap(new byte[] {1, 2, 3});
        assertTrue(nexus.submitApplicationTransaction(tx));

        final var transactions = nexus.getTransactionsForEvent();
        assertEquals(1, transactions.size());
        assertEquals(0L, transactions.get(0).traceId());
    }

    @Test
    void submitPriorityTransactionWithTraceIdThreadsItThrough() {
        final Bytes tx = Bytes.wrap(new byte[] {4, 5, 6});
        nexus.submitPriorityTransaction(tx, 99L);

        final var transactions = nexus.getTransactionsForEvent();
        assertEquals(1, transactions.size());
        assertEquals(99L, transactions.get(0).traceId());
    }

    @Test
    void drainReturnsOnlyApplicationTransactionsAndKeepsPriorityOnes() {
        final Bytes app1 = Bytes.wrap(new byte[] {1});
        final Bytes app2 = Bytes.wrap(new byte[] {2});
        final Bytes priority = Bytes.wrap(new byte[] {3});
        assertTrue(nexus.submitApplicationTransaction(app1));
        assertTrue(nexus.submitApplicationTransaction(app2));
        nexus.submitPriorityTransaction(priority);

        assertEquals(List.of(app1, app2), nexus.drainApplicationTransactions());

        final List<TimestampedTransaction> forEvent = nexus.getTransactionsForEvent();
        assertEquals(1, forEvent.size());
        assertEquals(priority, forEvent.getFirst().transaction());
        assertTrue(nexus.getTransactionsForEvent().isEmpty());
    }

    @Test
    void marksPriorityTransactions() {
        final Bytes app = Bytes.wrap(new byte[] {1});
        final Bytes priority = Bytes.wrap(new byte[] {2});
        assertTrue(nexus.submitApplicationTransaction(app));
        nexus.submitPriorityTransaction(priority);

        final List<TimestampedTransaction> forEvent = nexus.getTransactionsForEvent();
        assertEquals(2, forEvent.size());
        assertEquals(priority, forEvent.get(0).transaction());
        assertTrue(forEvent.get(0).priority());
        assertEquals(app, forEvent.get(1).transaction());
        assertFalse(forEvent.get(1).priority());
    }

    @Test
    void rejectsApplicationTransactionsAfterDrainButKeepsAcceptingPriorityOnes() {
        nexus.drainApplicationTransactions();

        assertFalse(nexus.submitApplicationTransaction(Bytes.wrap(new byte[] {1})));
        nexus.submitPriorityTransaction(Bytes.wrap(new byte[] {2}));
        assertTrue(nexus.hasBufferedSignatureTransactions());
    }

    @Test
    void secondDrainReturnsEmpty() {
        assertTrue(nexus.submitApplicationTransaction(Bytes.wrap(new byte[] {1})));

        assertEquals(1, nexus.drainApplicationTransactions().size());
        assertTrue(nexus.drainApplicationTransactions().isEmpty());
    }

    @Test
    void dropsApplicationTransactionsPastTheirDropTime() {
        final List<Integer> drops = new ArrayList<>();
        final var pool = poolRecordingDrops(TX_MAX_BYTES, MAX_TX_BYTES_PER_EVENT, TX_QUEUE_SIZE, drops);
        final Instant dropAfter = fakeTime.now().plusSeconds(10);
        final Bytes stale1 = Bytes.wrap(new byte[] {1});
        final Bytes stale2 = Bytes.wrap(new byte[] {2});
        final Bytes fresh = Bytes.wrap(new byte[] {3});
        assertTrue(pool.submitApplicationTransaction(stale1, dropAfter));
        assertTrue(pool.submitApplicationTransaction(stale2, dropAfter));
        assertTrue(pool.submitApplicationTransaction(fresh, dropAfter.plusSeconds(60)));

        fakeTime.tick(Duration.ofSeconds(11));
        final List<TimestampedTransaction> forEvent = pool.getTransactionsForEvent();

        assertEquals(
                List.of(fresh),
                forEvent.stream().map(TimestampedTransaction::transaction).toList());
        assertEquals(List.of(2), drops);
        assertTrue(pool.getTransactionsForEvent().isEmpty());
        assertEquals(List.of(2), drops);
    }

    @Test
    void dropsStaleTransactionQueuedBehindFreshOne() {
        final List<Integer> drops = new ArrayList<>();
        final var pool = poolRecordingDrops(TX_MAX_BYTES, MAX_TX_BYTES_PER_EVENT, TX_QUEUE_SIZE, drops);
        final Instant dropAfter = fakeTime.now().plusSeconds(10);
        final Bytes fresh1 = Bytes.wrap(new byte[] {1});
        final Bytes stale = Bytes.wrap(new byte[] {2});
        final Bytes fresh2 = Bytes.wrap(new byte[] {3});
        assertTrue(pool.submitApplicationTransaction(fresh1, dropAfter.plusSeconds(60)));
        assertTrue(pool.submitApplicationTransaction(stale, dropAfter));
        assertTrue(pool.submitApplicationTransaction(fresh2, dropAfter.plusSeconds(60)));

        fakeTime.tick(Duration.ofSeconds(11));

        assertEquals(
                List.of(fresh1, fresh2),
                pool.getTransactionsForEvent().stream()
                        .map(TimestampedTransaction::transaction)
                        .toList());
        assertEquals(List.of(1), drops);
    }

    @Test
    void keepsApplicationTransactionAtExactlyItsDropTime() {
        final List<Integer> drops = new ArrayList<>();
        final var pool = poolRecordingDrops(TX_MAX_BYTES, MAX_TX_BYTES_PER_EVENT, TX_QUEUE_SIZE, drops);
        final Bytes tx = Bytes.wrap(new byte[] {1});
        assertTrue(pool.submitApplicationTransaction(tx, fakeTime.now().plusSeconds(10)));

        fakeTime.tick(Duration.ofSeconds(10));

        assertEquals(
                List.of(tx),
                pool.getTransactionsForEvent().stream()
                        .map(TimestampedTransaction::transaction)
                        .toList());
        assertTrue(drops.isEmpty());
    }

    @Test
    void neverDropsTransactionsWithoutDropTime() {
        final List<Integer> drops = new ArrayList<>();
        final var pool = poolRecordingDrops(TX_MAX_BYTES, MAX_TX_BYTES_PER_EVENT, TX_QUEUE_SIZE, drops);
        final Bytes app = Bytes.wrap(new byte[] {1});
        final Bytes priority = Bytes.wrap(new byte[] {2});
        assertTrue(pool.submitApplicationTransaction(app));
        pool.submitPriorityTransaction(priority);

        fakeTime.tick(Duration.ofDays(1));

        assertEquals(
                List.of(priority, app),
                pool.getTransactionsForEvent().stream()
                        .map(TimestampedTransaction::transaction)
                        .toList());
        assertTrue(drops.isEmpty());
    }

    @Test
    void staleTransactionNeitherTakesRoomInTheEventNorBlocksIt() {
        final List<Integer> drops = new ArrayList<>();
        // Events hold 150 bytes
        final var pool = poolRecordingDrops(100, 150, TX_QUEUE_SIZE, drops);
        final Instant dropAfter = fakeTime.now().plusSeconds(10);
        final Bytes priority = Bytes.wrap(new byte[100]);
        final Bytes stale = Bytes.wrap(new byte[100]);
        final Bytes fresh = Bytes.wrap(new byte[50]);
        pool.submitPriorityTransaction(priority);
        assertTrue(pool.submitApplicationTransaction(stale, dropAfter));
        assertTrue(pool.submitApplicationTransaction(fresh, dropAfter.plusSeconds(60)));

        fakeTime.tick(Duration.ofSeconds(11));
        final List<TimestampedTransaction> forEvent = pool.getTransactionsForEvent();

        // The stale transaction does not fit in the 50 bytes left after the priority one, yet the fresh one still goes
        assertEquals(
                List.of(priority, fresh),
                forEvent.stream().map(TimestampedTransaction::transaction).toList());
        assertEquals(List.of(1), drops);
    }

    @Test
    void droppedTransactionsFreeQueueCapacity() {
        final List<Integer> drops = new ArrayList<>();
        // A queue size of 1 accepts two transactions
        final var pool = poolRecordingDrops(TX_MAX_BYTES, MAX_TX_BYTES_PER_EVENT, 1, drops);
        final Instant dropAfter = fakeTime.now().plusSeconds(10);
        assertTrue(pool.submitApplicationTransaction(Bytes.wrap(new byte[] {1}), dropAfter));
        assertTrue(pool.submitApplicationTransaction(Bytes.wrap(new byte[] {2}), dropAfter));
        assertFalse(pool.submitApplicationTransaction(Bytes.wrap(new byte[] {3}), dropAfter));

        fakeTime.tick(Duration.ofSeconds(11));
        assertTrue(pool.getTransactionsForEvent().isEmpty());

        assertEquals(List.of(2), drops);
        assertTrue(pool.submitApplicationTransaction(
                Bytes.wrap(new byte[] {3}), fakeTime.now().plusSeconds(10)));
    }

    @Test
    void drainReturnsApplicationTransactionsEvenPastTheirDropTime() {
        final List<Integer> drops = new ArrayList<>();
        final var pool = poolRecordingDrops(TX_MAX_BYTES, MAX_TX_BYTES_PER_EVENT, TX_QUEUE_SIZE, drops);
        final Bytes stale = Bytes.wrap(new byte[] {1});
        final Bytes noDropTime = Bytes.wrap(new byte[] {2});
        assertTrue(pool.submitApplicationTransaction(stale, fakeTime.now().plusSeconds(10)));
        assertTrue(pool.submitApplicationTransaction(noDropTime));

        fakeTime.tick(Duration.ofSeconds(11));

        assertEquals(List.of(stale, noDropTime), pool.drainApplicationTransactions());
        assertTrue(drops.isEmpty());
    }

    private TransactionPoolNexus poolRecordingDrops(
            final int maxTransactionBytes,
            final int maxTransactionBytesPerEvent,
            final int queueSize,
            final List<Integer> drops) {
        final var pool = new TransactionPoolNexus(
                new TransactionLimits(maxTransactionBytes, maxTransactionBytesPerEvent),
                queueSize,
                TransactionPoolNexus.DEFAULT_MAXIMUM_PERMISSIBLE_UNHEALTHY_DURATION,
                new NoOpMetrics(),
                fakeTime,
                dropped -> drops.add(dropped));
        pool.updatePlatformStatus(PlatformStatus.ACTIVE);
        return pool;
    }
}
