// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.hints.impl;

import static com.hedera.node.app.hints.impl.HintsContext.INVALID_AGGREGATE_SIGNATURE_MESSAGE;
import static com.hedera.node.app.hints.impl.HintsContext.MAX_HELD_ATTEMPTS;
import static com.hedera.node.app.hints.impl.HintsContext.PRESSURE_RECOVERY_BLOCKS;
import static com.hedera.node.app.hints.impl.PreferredSignerSets.Availability.AT_THRESHOLD;
import static com.hedera.node.app.hints.impl.PreferredSignerSets.Availability.MISSED;
import static com.hedera.node.app.hints.impl.PreferredSignerSets.Availability.WITHIN_GRACE;
import static com.hedera.node.app.hints.impl.PreferredSignerSets.MAX_PROVISIONAL_ATTEMPTS;
import static com.hedera.node.config.types.PreferredSignerSetMode.DISABLED;
import static com.hedera.node.config.types.PreferredSignerSetMode.ENABLED;
import static com.hedera.node.config.types.PreferredSignerSetMode.SHADOW;
import static java.util.Objects.requireNonNull;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.hedera.hapi.node.state.hints.CRSStage;
import com.hedera.hapi.node.state.hints.CRSState;
import com.hedera.hapi.node.state.hints.HintsConstruction;
import com.hedera.hapi.node.state.hints.HintsScheme;
import com.hedera.hapi.node.state.hints.NodePartyId;
import com.hedera.hapi.node.state.hints.PreprocessedKeys;
import com.hedera.node.app.blocks.BlockHashSigner;
import com.hedera.node.app.hints.HintsLibrary;
import com.hedera.node.app.spi.info.NodeInfo;
import com.hedera.node.config.testfixtures.HederaTestConfigBuilder;
import com.hedera.node.config.types.PreferredSignerSetMode;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.config.api.Configuration;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Tests preferred signer sets in {@link HintsContext} with a controlled clock, scheduler, and aggregation executor.
 * Five nodes of equal weight sign, so any three of them have sufficient weight.
 */
@ExtendWith(MockitoExtension.class)
class HintsContextPreferredSignerSetTest {
    private static final Duration GRACE = Duration.ofMillis(200);
    private static final long GRACE_NANOS = GRACE.toNanos();
    private static final long MAX_GRACE_NANOS = Duration.ofSeconds(5).toNanos();
    private static final long ONE_DAY_NANOS = Duration.ofDays(1).toNanos();
    private static final Bytes CRS = Bytes.wrap("CRS");
    private static final CRSState CRS_STATE = CRSState.newBuilder()
            .ceremonyId(1L)
            .numParties(32)
            .crs(CRS)
            .stage(CRSStage.COMPLETED)
            .build();
    private static final List<Long> NODE_IDS = List.of(1L, 2L, 3L, 4L, 5L);
    private static final HintsConstruction CONSTRUCTION = constructionWith(1L, Bytes.wrap("VK"));
    private static final HintsConstruction NEXT_CONSTRUCTION = constructionWith(2L, Bytes.wrap("VK2"));

    @Mock
    private HintsLibrary library;

    @Mock
    private HintsSigningMetrics signingMetrics;

    @Mock
    private NodeInfo selfNodeInfo;

    private final AtomicLong nanos = new AtomicLong(1_000_000_000L);
    private final AtomicReference<Configuration> config = new AtomicReference<>(configWith(ENABLED, GRACE));
    // Time that passes while the next configuration read runs, as if its thread were delayed there
    private final AtomicLong delayOfNextConfigRead = new AtomicLong();
    private final ManualScheduler scheduler = new ManualScheduler(nanos::get);
    private final ManualExecutor executor = new ManualExecutor();
    private final Set<Set<Integer>> failingAggregations = ConcurrentHashMap.newKeySet();
    private volatile Function<Set<Integer>, Bytes> aggregation =
            parties -> failingAggregations.contains(parties) ? null : aggregateOf(parties);
    private long blockNumber;
    private int nextBlockHash;
    private PreferredSignerSets learner;
    private HintsContext subject;

    @BeforeEach
    void setUp() {
        lenient().when(selfNodeInfo.nodeId()).thenReturn(1L);
        lenient().when(library.aggregateSignatures(any(), any(), any(), any())).thenAnswer(invocation -> {
            final Map<Integer, Bytes> partials = invocation.getArgument(3);
            return aggregation.apply(Set.copyOf(partials.keySet()));
        });
        learner = spy(new PreferredSignerSets(HintsContext.metricsListener(signingMetrics)));
        subject = new HintsContext(
                library,
                this::readConfig,
                signingMetrics,
                () -> selfNodeInfo,
                nanos::get,
                scheduler,
                executor,
                learner);
        subject.setConstruction(CONSTRUCTION, CRS_STATE, HintsGenerationTestUtils.weightsFor(CONSTRUCTION));
        startBlock();
    }

    @Test
    void disabledModeNeitherLearnsNorHolds() {
        config.set(configWith(DISABLED, GRACE));
        final var local = open();
        local.markLocalBlock();
        sign(local, 1, 2, 3);
        assertEquals(aggregateOf(parties(1, 2, 3)), publishedBy(local));
        advance(MAX_GRACE_NANOS);
        startBlock();

        assertNull(subject.preferredNodeIds());
        verify(signingMetrics, never()).recordPreferenceChange();
        verify(signingMetrics, never()).recordPreferredSetAvailability(any());
    }

    @Test
    void learnsOnlyFromThisNodesOwnBlocks() {
        final var peerBlock = open();
        sign(peerBlock, 1, 2, 3);
        advance(MAX_GRACE_NANOS);
        startBlock();

        assertNull(subject.preferredNodeIds());
    }

    @Test
    void shadowModeLearnsAndReportsAvailabilityWithoutChangingWhatIsPublished() {
        config.set(configWith(SHADOW, GRACE));
        learnPreference(1, 2, 3);

        final var local = open();
        local.markLocalBlock();
        sign(local, 1, 2, 4);
        assertEquals(aggregateOf(parties(1, 2, 4)), publishedBy(local));
        advance(GRACE_NANOS / 2);
        sign(local, 3);
        assertEquals(0, executor.queued());
        advance(GRACE_NANOS);
        startBlock();

        verify(signingMetrics).recordPreferredSetAvailability(PreferredSignerSets.Availability.WITHIN_GRACE);
        verify(signingMetrics, never()).recordPreferredSetPublication(anyBoolean(), anyLong());
        verify(signingMetrics, never()).recordHoldBypass();
        verify(library, times(2)).aggregateSignatures(any(), any(), any(), any());
        assertEquals(Set.of(1L, 2L, 3L), subject.preferredNodeIds());
    }

    @Test
    void aggregatesOnlyThePreferredSetWhenItIsCompleteAtThreshold() {
        learnPreference(1, 2, 3);

        final var signing = open();
        sign(signing, 3, 1, 2);

        assertEquals(aggregateOf(parties(1, 2, 3)), publishedBy(signing));
        assertEquals(0, executor.queued());
        assertEquals(0, scheduler.liveHoldDeadlines());
        verify(signingMetrics).recordPreferredSetPublication(true, 0);
        verify(signingMetrics, never()).recordHoldBypass();
        verify(signingMetrics, never()).recordPreferredAggregation();
    }

    @Test
    void publishesThePreferredSetAggregateOnceItsLastMemberSignsWithinGrace() {
        learnPreference(1, 2, 3);

        final var signing = open();
        sign(signing, 1, 2, 4);
        assertFalse(signing.future().isDone());
        assertEquals(1, scheduler.liveHoldDeadlines());
        advance(GRACE_NANOS / 2);
        sign(signing, 3);
        assertFalse(signing.future().isDone());
        assertEquals(1, executor.queued());
        executor.runAll();

        assertEquals(aggregateOf(parties(1, 2, 3)), publishedBy(signing));
        assertEquals(0, scheduler.liveHoldDeadlines());
        verify(signingMetrics).recordPreferredAggregation();
        verify(signingMetrics).recordPreferredSetPublication(true, GRACE_NANOS / 2);
        verify(signingMetrics).recordDiscardedAggregation();
    }

    @Test
    void publishesTheHeldSignatureAtItsFixedDeadlineWithoutAnyFurtherEvent() {
        learnPreference(1, 2, 3);

        final var signing = open();
        sign(signing, 1, 2, 4);
        advance(GRACE_NANOS - 1);
        scheduler.runDue();
        assertFalse(signing.future().isDone());
        advance(1);
        scheduler.runDue();

        assertEquals(aggregateOf(parties(1, 2, 4)), publishedBy(signing));
        verify(signingMetrics).recordPreferredSetPublication(false, GRACE_NANOS);
        // A late signature from the silent member changes nothing
        assertFalse(signing.needsSignatureFrom(3));
        sign(signing, 3);
        assertEquals(0, executor.queued());
        verify(library, times(2)).aggregateSignatures(any(), any(), any(), any());
    }

    @Test
    void needsSignaturesOnlyFromMissingPreferredMembersWhileHolding() {
        learnPreference(1, 2, 3);

        final var signing = open();
        assertTrue(signing.needsSignatureFrom(5));
        assertFalse(signing.needsSignatureFrom(99));
        sign(signing, 1, 2, 4);
        assertTrue(signing.needsSignatureFrom(3));
        assertFalse(signing.needsSignatureFrom(1));
        assertFalse(signing.needsSignatureFrom(5));
        advance(GRACE_NANOS);
        scheduler.runDue();

        assertTrue(signing.future().isDone());
        assertFalse(signing.needsSignatureFrom(3));
    }

    @Test
    void duplicateSignaturesNeverAddWeight() {
        final var signing = open();
        sign(signing, 1, 1, 2, 2);
        assertFalse(signing.future().isDone());
        sign(signing, 3);

        assertEquals(aggregateOf(parties(1, 2, 3)), publishedBy(signing));
    }

    @Test
    void publishesTheHeldSignatureAtOnceWhenThePreferredAggregationFails() {
        learnPreference(1, 2, 3);
        failingAggregations.add(parties(1, 2, 3));

        final var signing = open();
        sign(signing, 1, 2, 4, 3);
        assertFalse(signing.future().isDone());
        executor.runAll();

        assertEquals(aggregateOf(parties(1, 2, 4)), publishedBy(signing));
        assertEquals(0, scheduler.liveHoldDeadlines());
        verify(signingMetrics).recordPreferredSetPublication(false, 0);
        verify(signingMetrics, never()).recordDiscardedAggregation();
    }

    @Test
    void failsAtOnceWhenTheOrdinaryAggregationFailsWhileNoPreferredAggregationRuns() {
        learnPreference(1, 2, 3);
        failingAggregations.add(parties(1, 2, 4));

        final var signing = open();
        sign(signing, 1, 2, 4);

        assertFailed(signing);
        assertEquals(0, scheduler.liveHoldDeadlines());
        sign(signing, 3);
        assertEquals(0, executor.queued());
        failingAggregations.clear();
        assertHoldsUpToTheCap();
    }

    @Test
    void failedOrdinaryAggregationWaitsForARunningPreferredAggregationOnlyUntilTheDeadline() throws Exception {
        learnPreference(1, 2, 3);
        final var signing = holdWithFailedOrdinaryAndQueuedPreferredAggregation();

        advance(GRACE_NANOS);
        scheduler.runDue();
        assertFailed(signing);
        executor.runAll();

        // The attempt had already failed, so its queued preferred aggregation never ran
        verify(signingMetrics, never()).recordPreferredAggregation();
        verify(signingMetrics, never()).recordDiscardedAggregation();
    }

    @Test
    void preferredAggregationStillPublishesAfterTheOrdinaryAggregationFails() throws Exception {
        learnPreference(1, 2, 3);
        final var signing = holdWithFailedOrdinaryAndQueuedPreferredAggregation();

        executor.runAll();

        assertEquals(aggregateOf(parties(1, 2, 3)), publishedBy(signing));
        assertEquals(0, scheduler.liveHoldDeadlines());
    }

    @Test
    void rejectedPreferredAggregationPublishesAtOnceAndSuspendsHoldsUntilSustainedRecovery() {
        learnPreference(1, 2, 3);
        executor.reject = true;

        final var signing = open();
        sign(signing, 1, 2, 4);
        assertFalse(signing.future().isDone());
        sign(signing, 3);

        assertEquals(aggregateOf(parties(1, 2, 4)), publishedBy(signing));
        verify(signingMetrics, never()).recordPreferredAggregation();
        executor.reject = false;
        assertHoldsOnlyAfterRecovery();
    }

    @Test
    void rejectedHoldDeadlinePublishesAtOnceAndSuspendsHolds() {
        learnPreference(1, 2, 3);
        scheduler.rejectHoldDeadlines = true;

        final var signing = open();
        sign(signing, 1, 2, 4);

        assertEquals(aggregateOf(parties(1, 2, 4)), publishedBy(signing));
        verify(signingMetrics).recordHoldBypass();
        scheduler.rejectHoldDeadlines = false;
        assertHoldsOnlyAfterRecovery();
    }

    @Test
    void boundsHeldSignaturesAndReleasesThemAllWhenTheBoundIsReached() {
        learnPreference(1, 2, 3);
        final List<HintsContext.Signing> held = new ArrayList<>();
        for (int i = 0; i < MAX_HELD_ATTEMPTS; i++) {
            final var signing = open();
            sign(signing, 1, 2, 4);
            assertFalse(signing.future().isDone());
            held.add(signing);
        }

        final var overflow = open();
        sign(overflow, 1, 2, 4);

        assertEquals(aggregateOf(parties(1, 2, 4)), publishedBy(overflow));
        held.forEach(signing -> assertEquals(aggregateOf(parties(1, 2, 4)), publishedBy(signing)));
        assertEquals(0, scheduler.liveHoldDeadlines());
        verify(signingMetrics).recordHoldBypass();
        assertHoldsOnlyAfterRecovery();
    }

    @ParameterizedTest
    @EnumSource(BlockHashSigner.HoldRelease.class)
    void lifecycleReleasesPublishHeldSignaturesAtOnce(final BlockHashSigner.HoldRelease reason) {
        learnPreference(1, 2, 3);
        final var signing = open();
        sign(signing, 1, 2, 4);
        assertFalse(signing.future().isDone());

        subject.releaseHeldSignatures(reason);

        assertEquals(aggregateOf(parties(1, 2, 4)), publishedBy(signing));
        assertEquals(0, scheduler.liveHoldDeadlines());
        assertPublishesWithoutHolding();
        switch (reason) {
            case QUIESCENCE -> {
                startBlock();
                assertHolds();
            }
            case PROOF_BACKLOG -> assertHoldsOnlyAfterRecovery();
            case FREEZE -> {
                for (int i = 0; i < 2 * PRESSURE_RECOVERY_BLOCKS; i++) {
                    startBlock();
                }
                assertPublishesWithoutHolding();
            }
        }
    }

    @Test
    void releaseDoesNotLetAnAlreadyOpenAttemptStartHolding() {
        learnPreference(1, 2, 3);
        final var opened = open();
        subject.release(HintsContext.Release.HANDOFF);

        sign(opened, 1, 2, 4);

        assertEquals(aggregateOf(parties(1, 2, 4)), publishedBy(opened));
        verify(signingMetrics).recordHoldBypass();
        assertHolds();
    }

    @Test
    void handoffPublishesHeldSignaturesAndForgetsThePreference() {
        learnPreference(1, 2, 3);
        final var signing = open();
        sign(signing, 1, 2, 4);
        assertFalse(signing.future().isDone());

        subject.setConstruction(NEXT_CONSTRUCTION, CRS_STATE, HintsGenerationTestUtils.weightsFor(NEXT_CONSTRUCTION));

        assertEquals(aggregateOf(parties(1, 2, 4)), publishedBy(signing));
        assertNull(subject.preferredNodeIds());
        // Attempts under the retiring construction never prefer a signer set
        final var retiring = requireNonNull(
                subject.newSigningForConstruction(Bytes.wrap("retiring"), CONSTRUCTION.constructionId(), ignore -> {}));
        sign(retiring, 1, 2, 4);
        assertTrue(retiring.future().isDone());
        // Nor do attempts under the new construction until they teach it a preference of its own
        assertPublishesWithoutHolding();
    }

    @Test
    void runtimeDisablementStopsNewHoldsAndReleasesHeldSignaturesAtTheNextBlock() {
        learnPreference(1, 2, 3);
        final var held = open();
        sign(held, 1, 2, 4);
        final var opened = open();

        config.set(configWith(SHADOW, GRACE));
        sign(opened, 1, 2, 4);

        assertTrue(opened.future().isDone());
        verify(signingMetrics).recordHoldBypass();
        assertFalse(held.future().isDone());
        startBlock();
        assertEquals(aggregateOf(parties(1, 2, 4)), publishedBy(held));
    }

    @Test
    void deterministicSignaturesNeitherLearnNorHold() {
        config.set(HederaTestConfigBuilder.create()
                .withValue("tss.preferredSignerSetMode", ENABLED.name())
                .withValue("tss.useDeterministicHintsSignatures", true)
                .getOrCreateConfig());
        final var local = open();
        local.markLocalBlock();
        sign(local, 1, 2, 3);
        advance(MAX_GRACE_NANOS);
        startBlock();

        assertNull(subject.preferredNodeIds());
        verify(signingMetrics, never()).recordPreferenceChange();
    }

    @Test
    void zeroGraceNeverHoldsButStillPublishesACompletePreferredSet() {
        config.set(configWith(ENABLED, Duration.ZERO));
        learnPreference(1, 2, 3);

        final var other = open();
        sign(other, 1, 2, 4);
        final var preferred = open();
        sign(preferred, 2, 3, 1);

        assertEquals(aggregateOf(parties(1, 2, 4)), publishedBy(other));
        assertEquals(aggregateOf(parties(1, 2, 3)), publishedBy(preferred));
        verify(signingMetrics).recordPreferredSetPublication(false, 0);
        verify(signingMetrics).recordPreferredSetPublication(true, 0);
        verify(signingMetrics, never()).recordHoldBypass();
    }

    @Test
    void capsTheGracePeriod() {
        config.set(configWith(ENABLED, Duration.ofSeconds(60)));
        learnPreference(1, 2, 3);

        final var signing = open();
        sign(signing, 1, 2, 4);
        advance(MAX_GRACE_NANOS - 1);
        scheduler.runDue();
        assertFalse(signing.future().isDone());
        advance(1);
        scheduler.runDue();

        assertTrue(signing.future().isDone());
    }

    @Test
    void cancellingAHeldAttemptFreesItsSlotAndDiscardsItsResults() {
        learnPreference(1, 2, 3);
        final var signing = open();
        sign(signing, 1, 2, 4, 3);
        assertEquals(1, executor.queued());

        signing.cancel();

        assertTrue(signing.future().isCancelled());
        assertEquals(0, scheduler.liveHoldDeadlines());
        executor.runAll();
        assertTrue(signing.future().isCancelled());
        // Only the held ordinary signature was discarded; the queued preferred aggregation never ran
        verify(signingMetrics).recordDiscardedAggregation();
        verify(signingMetrics, never()).recordPreferredAggregation();
        assertHoldsUpToTheCap();
    }

    @Test
    void expiryCancelsTheFutureAndPassesExactlyTheExpiredAttempt() {
        final List<HintsContext.Signing> expired = new ArrayList<>();
        final var signing = subject.newSigningForActiveConstruction(Bytes.wrap("block"), expired::add);
        sign(signing, 1);

        advance(ONE_DAY_NANOS);
        scheduler.runDue();

        assertTrue(signing.future().isCancelled());
        assertEquals(List.of(signing), expired);
        verify(signingMetrics).recordAttemptCompletedWithoutSignature();
    }

    @Test
    void expiryAfterPublicationOnlyPassesTheAttempt() {
        final List<HintsContext.Signing> expired = new ArrayList<>();
        final var signing = subject.newSigningForActiveConstruction(Bytes.wrap("block"), expired::add);
        sign(signing, 1, 2, 3);

        advance(ONE_DAY_NANOS);
        scheduler.runDue();

        assertEquals(aggregateOf(parties(1, 2, 3)), publishedBy(signing));
        assertEquals(List.of(signing), expired);
        verify(signingMetrics, never()).recordAttemptCompletedWithoutSignature();
    }

    @Test
    void expiryOfAHeldAttemptFreesItsSlot() {
        learnPreference(1, 2, 3);
        final List<HintsContext.Signing> held = new ArrayList<>();
        for (int i = 0; i < MAX_HELD_ATTEMPTS; i++) {
            final var signing = open();
            sign(signing, 1, 2, 4);
            held.add(signing);
        }
        // Expire every held attempt without letting its hold deadline run first
        scheduler.runExpiries();

        held.forEach(signing -> assertTrue(signing.future().isCancelled()));
        assertHoldsUpToTheCap();
    }

    @Test
    void preferredAggregationNeverDelaysTheNextBlockStart() throws Exception {
        learnPreference(1, 2, 3);
        final var preferredStarted = new CountDownLatch(1);
        final var preferredMayFinish = new CountDownLatch(1);
        final var preferredParties = parties(1, 2, 3);
        aggregation = parties -> {
            if (parties.equals(preferredParties)) {
                preferredStarted.countDown();
                awaitOrFail(preferredMayFinish, "The test never let the preferred aggregation finish");
            }
            return aggregateOf(parties);
        };
        final var signing = open();
        sign(signing, 1, 2, 4, 3);
        final var preferredRun = CompletableFuture.runAsync(executor::runAll);
        try {
            assertTrue(preferredStarted.await(10, SECONDS));
            // The deadline publishes the ordinary signature while the preferred aggregation is still running
            advance(GRACE_NANOS);
            scheduler.runDue();
            assertEquals(aggregateOf(parties(1, 2, 4)), publishedBy(signing));
            // And the next block starts before that aggregation returns
            CompletableFuture.runAsync(this::startBlock).get(10, SECONDS);
            assertFalse(preferredRun.isDone());
        } finally {
            preferredMayFinish.countDown();
        }
        preferredRun.get(10, SECONDS);

        assertEquals(aggregateOf(parties(1, 2, 4)), publishedBy(signing));
        verify(signingMetrics).recordDiscardedAggregation();
    }

    @Test
    void neverPublishesAPreferredAggregateWhoseConstructionWasRetiredWhileItRan() throws Exception {
        learnPreference(1, 2, 3);
        config.set(configWith(ENABLED, GRACE, true));
        final var ordinaryVerifying = new CountDownLatch(1);
        final var ordinaryMayFinish = verificationWaitsFor(aggregateOf(parties(1, 2, 4)), ordinaryVerifying);
        final var preferredStarted = new CountDownLatch(1);
        final var preferredMayFinish = new CountDownLatch(1);
        final var preferredParties = parties(1, 2, 3);
        aggregation = parties -> {
            if (parties.equals(preferredParties)) {
                preferredStarted.countDown();
                awaitOrFail(preferredMayFinish, "The test never let the preferred aggregation finish");
            }
            return aggregateOf(parties);
        };
        final var signing = open();
        // Sufficient weight arrives, but the ordinary aggregate is not ready until it has been verified
        final var ordinaryRun = CompletableFuture.runAsync(() -> sign(signing, 1, 2, 4));
        try {
            assertTrue(ordinaryVerifying.await(10, SECONDS));
            sign(signing, 3);
            final var preferredRun = CompletableFuture.runAsync(executor::runAll);
            try {
                assertTrue(preferredStarted.await(10, SECONDS));
                // A reconnect retires the construction while the preferred aggregation runs
                subject.clear();
            } finally {
                preferredMayFinish.countDown();
            }
            preferredRun.get(10, SECONDS);
            assertFalse(signing.future().isDone());
        } finally {
            ordinaryMayFinish.countDown();
        }
        ordinaryRun.get(10, SECONDS);

        // Only the ordinary aggregate, whose construction was still accepted when it was aggregated, is published
        assertEquals(aggregateOf(parties(1, 2, 4)), publishedBy(signing));
    }

    @Test
    void neverStartsAQueuedPreferredAggregationOnceItsConstructionIsRetired() throws Exception {
        learnPreference(1, 2, 3);
        config.set(configWith(ENABLED, GRACE, true));
        final var ordinaryVerifying = new CountDownLatch(1);
        final var ordinaryMayFinish = verificationWaitsFor(aggregateOf(parties(1, 2, 4)), ordinaryVerifying);
        final var preferredAggregated = new AtomicBoolean();
        final var preferredParties = parties(1, 2, 3);
        aggregation = parties -> {
            if (parties.equals(preferredParties)) {
                preferredAggregated.set(true);
            }
            return aggregateOf(parties);
        };
        final var signing = open();
        final var ordinaryRun = CompletableFuture.runAsync(() -> sign(signing, 1, 2, 4));
        try {
            assertTrue(ordinaryVerifying.await(10, SECONDS));
            sign(signing, 3);
            assertEquals(1, executor.queued());
            // A reconnect retires the construction while the preferred aggregation is still queued
            subject.clear();
            executor.runAll();
            assertFalse(signing.future().isDone());
        } finally {
            ordinaryMayFinish.countDown();
        }
        ordinaryRun.get(10, SECONDS);

        assertEquals(aggregateOf(parties(1, 2, 4)), publishedBy(signing));
        assertFalse(preferredAggregated.get());
        verify(signingMetrics, never()).recordPreferredAggregation();
    }

    @Test
    void skipsAQueuedPreferredAggregationOnceTheAttemptHasEnded() {
        learnPreference(1, 2, 3);
        final var signing = open();
        sign(signing, 1, 2, 4, 3);
        assertEquals(1, executor.queued());

        subject.releaseHeldSignatures(BlockHashSigner.HoldRelease.QUIESCENCE);
        assertEquals(aggregateOf(parties(1, 2, 4)), publishedBy(signing));
        executor.runAll();

        // Only the block that taught the preference and this attempt's ordinary signature were aggregated
        verify(library, times(2)).aggregateSignatures(any(), any(), any(), any());
        verify(signingMetrics, never()).recordPreferredAggregation();
        verify(signingMetrics, never()).recordDiscardedAggregation();
    }

    @Test
    void aQueuedPreferredAggregationYieldsToAReadyOrdinarySignatureOnceTheDeadlinePasses() {
        learnPreference(1, 2, 3);
        final var signing = open();
        sign(signing, 1, 2, 4);
        advance(GRACE_NANOS / 2);
        sign(signing, 3);
        assertEquals(1, executor.queued());
        // The deadline passes before the queued aggregation starts, and before the hold's timer runs
        advance(GRACE_NANOS - GRACE_NANOS / 2);

        executor.runAll();

        assertEquals(aggregateOf(parties(1, 2, 4)), publishedBy(signing));
        verify(library, times(2)).aggregateSignatures(any(), any(), any(), any());
        verify(signingMetrics).recordPreferredSetPublication(false, GRACE_NANOS);
    }

    @Test
    void aPreferredAggregationStillPublishesAfterTheDeadlineIfTheOrdinaryIsNotReady() throws Exception {
        learnPreference(1, 2, 3);
        final var ordinaryStarted = new CountDownLatch(1);
        final var ordinaryMayFinish = new CountDownLatch(1);
        final var ordinaryParties = parties(1, 2, 4);
        aggregation = parties -> {
            if (parties.equals(ordinaryParties)) {
                ordinaryStarted.countDown();
                awaitOrFail(ordinaryMayFinish, "The test never let the ordinary aggregation finish");
            }
            return aggregateOf(parties);
        };
        final var signing = open();
        sign(signing, 1, 2);
        final var crossing = CompletableFuture.runAsync(() -> sign(signing, 4));
        try {
            assertTrue(ordinaryStarted.await(10, SECONDS));
            sign(signing, 3);
            assertEquals(1, executor.queued());
            advance(GRACE_NANOS);
            executor.runAll();
            assertEquals(aggregateOf(parties(1, 2, 3)), publishedBy(signing));
        } finally {
            ordinaryMayFinish.countDown();
        }
        crossing.get(10, SECONDS);

        assertEquals(aggregateOf(parties(1, 2, 3)), publishedBy(signing));
        verify(signingMetrics).recordDiscardedAggregation();
    }

    @Test
    void measuresTheHoldFromSufficientWeightNotFromArmingItsTimer() {
        learnPreference(1, 2, 3);
        final var signing = open();
        final long admissionDelay = Duration.ofMillis(50).toNanos();
        delayOfNextConfigRead.set(admissionDelay);

        sign(signing, 1, 2, 4);
        assertFalse(signing.future().isDone());
        advance(GRACE_NANOS - admissionDelay - 1);
        scheduler.runDue();
        assertFalse(signing.future().isDone());
        advance(1);
        scheduler.runDue();

        assertEquals(aggregateOf(parties(1, 2, 4)), publishedBy(signing));
        verify(signingMetrics).recordPreferredSetPublication(false, GRACE_NANOS);
    }

    @Test
    void neverStartsAHoldWhoseDeadlinePassedBeforeItsTimerCouldBeArmed() {
        learnPreference(1, 2, 3);
        final var signing = open();
        delayOfNextConfigRead.set(GRACE_NANOS);

        sign(signing, 1, 2, 4);

        assertEquals(aggregateOf(parties(1, 2, 4)), publishedBy(signing));
        assertEquals(0, scheduler.liveHoldDeadlines());
        verify(signingMetrics).recordHoldBypass();
        // Nothing was under pressure, so the next attempt holds
        assertHolds();
    }

    @Test
    void publishesAReadyOrdinarySignatureOnceItsDeadlinePassesEvenIfItsTimerIsLate() {
        learnPreference(1, 2, 3);
        final var signing = open();
        sign(signing, 1, 2, 4);
        advance(GRACE_NANOS);
        // The timer has not run, but the deadline has passed, so the last preferred member's signature is too late
        assertFalse(signing.needsSignatureFrom(3));

        sign(signing, 3);

        assertEquals(aggregateOf(parties(1, 2, 4)), publishedBy(signing));
        assertEquals(0, executor.queued());
        assertEquals(0, scheduler.liveHoldDeadlines());
        verify(signingMetrics).recordPreferredSetPublication(false, GRACE_NANOS);
    }

    @Test
    void anAttemptOpeningAcrossAHandoffNeverHoldsForTheRetiringConstruction() {
        learnPreference(1, 2, 3);
        // The handoff completes right after the opening attempt reads the retiring construction's preference
        doAnswer(invocation -> {
                    final var preference = invocation.callRealMethod();
                    subject.setConstruction(
                            NEXT_CONSTRUCTION, CRS_STATE, HintsGenerationTestUtils.weightsFor(NEXT_CONSTRUCTION));
                    return preference;
                })
                .doCallRealMethod()
                .when(learner)
                .preferenceFor(anyLong(), any(), anyLong());
        final var signing = open();
        assertEquals(CONSTRUCTION.constructionId(), signing.constructionId());
        assertTrue(subject.acceptsConstruction(CONSTRUCTION.constructionId()));

        sign(signing, 1, 2, 4);

        assertEquals(aggregateOf(parties(1, 2, 4)), publishedBy(signing));
        assertEquals(0, scheduler.liveHoldDeadlines());
    }

    @Test
    void aSignatureIsTimelyThroughItsDeadlineAndAMissRightAfterEvenBeforeItsBlockSettles() {
        config.set(configWith(SHADOW, GRACE));
        learnPreference(1, 2, 3);

        final var onTime = open();
        onTime.markLocalBlock();
        sign(onTime, 1, 2, 4);
        advance(GRACE_NANOS);
        sign(onTime, 3);
        final var late = open();
        late.markLocalBlock();
        sign(late, 1, 2, 4);
        advance(GRACE_NANOS + 1);
        sign(late, 3);
        startBlock();

        verify(signingMetrics).recordPreferredSetAvailability(WITHIN_GRACE);
        verify(signingMetrics).recordPreferredSetAvailability(MISSED);
    }

    @Test
    void forgetsObservationsOnceSettled() {
        config.set(configWith(SHADOW, GRACE));
        final var local = open();
        local.markLocalBlock();
        sign(local, 1, 2, 3, 4);
        assertTrue(local.isObserving());
        advance(GRACE_NANOS);
        startBlock();

        assertFalse(local.isObserving());
        assertEquals(Set.of(1L, 2L, 3L), subject.preferredNodeIds());
        // A late signature neither records anything nor teaches anything
        sign(local, 5);
        assertFalse(local.isObserving());
    }

    @Test
    void boundsObservationsOfAttemptsNotYetKnownToSignThisNodesBlocks() {
        final List<HintsContext.Signing> peerFirst = new ArrayList<>();
        for (int i = 0; i <= MAX_PROVISIONAL_ATTEMPTS; i++) {
            final var signing = open();
            sign(signing, 2);
            peerFirst.add(signing);
        }
        assertFalse(peerFirst.getFirst().isObserving());
        peerFirst.subList(1, peerFirst.size()).forEach(signing -> assertTrue(signing.isObserving()));

        // The oldest turns out to sign this node's block, but forgot what it saw, so it teaches nothing
        final var oldest = peerFirst.getFirst();
        oldest.markLocalBlock();
        sign(oldest, 1, 3, 4);
        advance(MAX_GRACE_NANOS);
        startBlock();
        assertNull(subject.preferredNodeIds());

        final var next = peerFirst.get(1);
        next.markLocalBlock();
        sign(next, 1, 3, 4);
        advance(MAX_GRACE_NANOS);
        startBlock();
        assertEquals(Set.of(1L, 2L, 3L), subject.preferredNodeIds());
    }

    @Test
    void neverObservesAttemptsUnderAConstructionThatIsNotActive() {
        subject.setConstruction(NEXT_CONSTRUCTION, CRS_STATE, HintsGenerationTestUtils.weightsFor(NEXT_CONSTRUCTION));
        final var retiring = requireNonNull(
                subject.newSigningForConstruction(Bytes.wrap("retiring"), CONSTRUCTION.constructionId(), ignore -> {}));

        sign(retiring, 1);

        assertFalse(retiring.isObserving());
    }

    @Test
    void atThresholdAvailabilityCountsOnlySignersAdmittedWhenSufficientWeightArrived() {
        config.set(configWith(SHADOW, GRACE));
        learnPreference(1, 2, 3);
        final var local = open();
        local.markLocalBlock();
        sign(local, 1, 2, 4);
        // Node 3 signs at the same instant, but only after sufficient weight was claimed without it
        sign(local, 3);
        advance(GRACE_NANOS);
        startBlock();

        verify(signingMetrics).recordPreferredSetAvailability(WITHIN_GRACE);
        verify(signingMetrics, never()).recordPreferredSetAvailability(AT_THRESHOLD);
    }

    /**
     * Opens an attempt that holds its ordinary signature, has the ordinary aggregation fail only after the last
     * preferred member's signature queued the preferred aggregation, and returns the attempt still pending.
     */
    private HintsContext.Signing holdWithFailedOrdinaryAndQueuedPreferredAggregation() throws Exception {
        final var ordinaryStarted = new CountDownLatch(1);
        final var ordinaryMayFinish = new CountDownLatch(1);
        final var ordinaryParties = parties(1, 2, 4);
        aggregation = parties -> {
            if (parties.equals(ordinaryParties)) {
                ordinaryStarted.countDown();
                awaitOrFail(ordinaryMayFinish, "The test never let the ordinary aggregation finish");
                return null;
            }
            return aggregateOf(parties);
        };
        final var signing = open();
        sign(signing, 1, 2);
        final var crossing = CompletableFuture.runAsync(() -> sign(signing, 4));
        assertTrue(ordinaryStarted.await(10, SECONDS));
        sign(signing, 3);
        assertEquals(1, executor.queued());
        ordinaryMayFinish.countDown();
        crossing.get(10, SECONDS);
        assertFalse(signing.future().isDone());
        return signing;
    }

    private void learnPreference(final long... nodeIds) {
        final var local = open();
        local.markLocalBlock();
        sign(local, nodeIds);
        assertTrue(local.future().isDone());
        advance(MAX_GRACE_NANOS);
        startBlock();
        assertEquals(Arrays.stream(nodeIds).boxed().collect(Collectors.toSet()), subject.preferredNodeIds());
    }

    private void assertHoldsOnlyAfterRecovery() {
        for (int i = 0; i < PRESSURE_RECOVERY_BLOCKS; i++) {
            assertPublishesWithoutHolding();
            startBlock();
        }
        assertHolds();
    }

    private void assertPublishesWithoutHolding() {
        final var signing = open();
        sign(signing, 1, 2, 4);
        assertEquals(aggregateOf(parties(1, 2, 4)), publishedBy(signing));
    }

    private void assertHolds() {
        final var signing = open();
        sign(signing, 1, 2, 4);
        assertFalse(signing.future().isDone());
        advance(MAX_GRACE_NANOS);
        scheduler.runDue();
        assertEquals(aggregateOf(parties(1, 2, 4)), publishedBy(signing));
    }

    private void assertHoldsUpToTheCap() {
        final List<HintsContext.Signing> held = new ArrayList<>();
        for (int i = 0; i < MAX_HELD_ATTEMPTS; i++) {
            final var signing = open();
            sign(signing, 1, 2, 4);
            assertFalse(signing.future().isDone());
            held.add(signing);
        }
        verify(signingMetrics, never()).recordHoldBypass();
        held.forEach(HintsContext.Signing::cancel);
    }

    /**
     * Returns what the attempt published. These tests run every scheduled and queued callback themselves, so an
     * attempt that should have finished already has; this fails instead of blocking when it has not.
     */
    private static Bytes publishedBy(final HintsContext.Signing signing) {
        assertTrue(signing.future().isDone(), "The attempt has not finished");
        return signing.future().join();
    }

    private static void assertFailed(final HintsContext.Signing signing) {
        final var e = assertThrows(CompletionException.class, () -> publishedBy(signing));
        final var cause = assertInstanceOf(IllegalStateException.class, e.getCause());
        assertEquals(INVALID_AGGREGATE_SIGNATURE_MESSAGE, cause.getMessage());
    }

    private HintsContext.Signing open() {
        return subject.newSigningForActiveConstruction(Bytes.wrap("block" + nextBlockHash++), ignore -> {});
    }

    private static void sign(final HintsContext.Signing signing, final long... nodeIds) {
        for (final long nodeId : nodeIds) {
            signing.incorporateValid(CRS, nodeId, Bytes.wrap("partial" + nodeId));
        }
    }

    private void startBlock() {
        subject.onBlockStarted(++blockNumber);
    }

    private Configuration readConfig() {
        advance(delayOfNextConfigRead.getAndSet(0));
        return config.get();
    }

    /**
     * Lets every aggregate pass verification, but has the verification of the given aggregate count down the given
     * latch and then wait until the returned latch is released.
     */
    private CountDownLatch verificationWaitsFor(final Bytes aggregate, final CountDownLatch verifying) {
        final var mayFinish = new CountDownLatch(1);
        when(library.verifyAggregate(any(), any(), any(), anyLong(), anyLong())).thenAnswer(invocation -> {
            if (aggregate.equals(invocation.getArgument(0))) {
                verifying.countDown();
                awaitOrFail(mayFinish, "The test never let the verification finish");
            }
            return true;
        });
        return mayFinish;
    }

    private static void awaitOrFail(final CountDownLatch latch, final String failure) {
        try {
            if (!latch.await(10, SECONDS)) {
                throw new IllegalStateException(failure);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private void advance(final long delta) {
        nanos.addAndGet(delta);
    }

    private static Set<Integer> parties(final long... nodeIds) {
        return Arrays.stream(nodeIds)
                .mapToObj(HintsContextPreferredSignerSetTest::partyOf)
                .collect(Collectors.toUnmodifiableSet());
    }

    private static int partyOf(final long nodeId) {
        return (int) nodeId * 2;
    }

    private static Bytes aggregateOf(final Set<Integer> parties) {
        return Bytes.wrap("aggregate" + new TreeSet<>(parties));
    }

    private static Configuration configWith(final PreferredSignerSetMode mode, final Duration grace) {
        return configWith(mode, grace, false);
    }

    private static Configuration configWith(
            final PreferredSignerSetMode mode, final Duration grace, final boolean validateBlockSignatures) {
        return HederaTestConfigBuilder.create()
                .withValue("tss.preferredSignerSetMode", mode.name())
                .withValue("tss.preferredSignerSetGracePeriod", grace.toMillis() + "ms")
                .withValue("tss.validateBlockSignatures", validateBlockSignatures)
                .getOrCreateConfig();
    }

    private static HintsConstruction constructionWith(final long constructionId, final Bytes verificationKey) {
        return HintsConstruction.newBuilder()
                .targetRosterHash(Bytes.wrap("generation target"))
                .constructionId(constructionId)
                .crsId(1L)
                .numParties(32)
                .hintsScheme(new HintsScheme(
                        new PreprocessedKeys(Bytes.wrap(new byte[49]), verificationKey),
                        NODE_IDS.stream()
                                .map(nodeId -> new NodePartyId(nodeId, partyOf(nodeId), 1L))
                                .toList()))
                .build();
    }

    /**
     * Runs scheduled callbacks only when told to, at the times of a controlled clock.
     */
    private static final class ManualScheduler implements HintsContext.Scheduler {
        private record Task(long dueNanos, boolean expiry, FutureTask<Void> task) {}

        private final LongSupplier clock;
        private final List<Task> tasks = new ArrayList<>();
        private volatile boolean rejectHoldDeadlines;

        private ManualScheduler(final LongSupplier clock) {
            this.clock = clock;
        }

        @Override
        public Future<?> schedule(final Runnable callback, final long delayNanos) {
            final boolean expiry = delayNanos >= ONE_DAY_NANOS;
            if (!expiry && rejectHoldDeadlines) {
                throw new RejectedExecutionException("No capacity for hold deadlines");
            }
            final var task = new FutureTask<Void>(callback, null);
            synchronized (tasks) {
                tasks.add(new Task(clock.getAsLong() + delayNanos, expiry, task));
            }
            return task;
        }

        void runDue() {
            final long now = clock.getAsLong();
            run(task -> task.dueNanos() - now <= 0);
        }

        void runExpiries() {
            run(Task::expiry);
        }

        int liveHoldDeadlines() {
            synchronized (tasks) {
                return (int) tasks.stream()
                        .filter(task -> !task.expiry() && !task.task().isDone())
                        .count();
            }
        }

        private void run(final Predicate<Task> filter) {
            final List<Task> due;
            synchronized (tasks) {
                due = tasks.stream()
                        .filter(filter)
                        .sorted(Comparator.comparingLong(Task::dueNanos))
                        .toList();
                tasks.removeAll(due);
            }
            for (final var task : due) {
                if (!task.task().isCancelled()) {
                    task.task().run();
                    try {
                        task.task().get();
                    } catch (CancellationException e) {
                        // The callback may cancel its own future, like a real scheduled task
                    } catch (InterruptedException | ExecutionException e) {
                        throw new AssertionError("Scheduled callback failed", e);
                    }
                }
            }
        }
    }

    /**
     * Queues aggregation work until told to run it, or rejects it like a saturated executor.
     */
    private static final class ManualExecutor implements Executor {
        private final Deque<Runnable> queue = new ArrayDeque<>();
        private volatile boolean reject;

        @Override
        public void execute(final Runnable command) {
            if (reject) {
                throw new RejectedExecutionException("No capacity for preferred aggregations");
            }
            synchronized (queue) {
                queue.add(command);
            }
        }

        int queued() {
            synchronized (queue) {
                return queue.size();
            }
        }

        void runAll() {
            while (true) {
                final Runnable next;
                synchronized (queue) {
                    next = queue.poll();
                }
                if (next == null) {
                    return;
                }
                next.run();
            }
        }
    }
}
