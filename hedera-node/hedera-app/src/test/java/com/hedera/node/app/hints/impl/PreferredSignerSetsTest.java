// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.hints.impl;

import static com.hedera.node.app.hints.impl.PreferredSignerSets.Availability.AT_THRESHOLD;
import static com.hedera.node.app.hints.impl.PreferredSignerSets.Availability.MISSED;
import static com.hedera.node.app.hints.impl.PreferredSignerSets.Availability.WITHIN_GRACE;
import static com.hedera.node.app.hints.impl.PreferredSignerSets.HISTORY_LENGTH;
import static com.hedera.node.app.hints.impl.PreferredSignerSets.MAX_PENDING_ATTEMPTS;
import static com.hedera.node.app.hints.impl.PreferredSignerSets.MAX_PROVISIONAL_ATTEMPTS;
import static com.hedera.node.app.hints.impl.PreferredSignerSets.MAX_RECOVERY_THRESHOLD;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.hedera.node.app.hints.impl.PreferredSignerSets.Availability;
import com.hedera.node.app.hints.impl.PreferredSignerSets.LocalAttempt;
import com.hedera.node.app.hints.impl.PreferredSignerSets.Preference;
import com.hedera.node.app.hints.impl.PreferredSignerSets.Settlement;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PreferredSignerSetsTest {
    private static final long CONSTRUCTION_ID = 7L;
    private static final int MISS_THRESHOLD = 3;
    private static final int RECOVERY_THRESHOLD = 8;
    // Five nodes of equal weight, so any three of them have sufficient weight
    private static final Map<Long, Long> EQUAL_WEIGHTS = Map.of(1L, 1L, 2L, 1L, 3L, 1L, 4L, 1L, 5L, 1L);
    private static final long EQUAL_THRESHOLD = 2L;
    private static final Set<Long> EVERYONE = EQUAL_WEIGHTS.keySet();

    private final List<Availability> availabilities = new ArrayList<>();
    private final AtomicInteger changes = new AtomicInteger();
    private final PreferredSignerSets subject = new PreferredSignerSets(new PreferredSignerSets.Listener() {
        @Override
        public void onSettled(@NonNull final Availability availability) {
            availabilities.add(availability);
        }

        @Override
        public void onPreferenceChanged() {
            changes.incrementAndGet();
        }
    });
    private long now;
    private int missThreshold = MISS_THRESHOLD;
    private int recoveryThreshold = RECOVERY_THRESHOLD;

    @BeforeEach
    void setUp() {
        subject.retainOnly(CONSTRUCTION_ID);
    }

    @Test
    void bootstrapsWithTheMinimalPublishedSignerSet() {
        observe(EVERYONE, Set.of(2L, 3L, 4L));

        assertEquals(Set.of(2L, 3L, 4L), preferred());
        assertEquals(
                new Preference(CONSTRUCTION_ID, 1, Set.of(2L, 3L, 4L)),
                subject.preferenceFor(CONSTRUCTION_ID, EQUAL_WEIGHTS, EQUAL_THRESHOLD));
        assertEquals(1, changes.get());
        // No attempt captured a preference yet, so there was nothing to classify
        assertTrue(availabilities.isEmpty());
    }

    @Test
    void bootstrapsGreedilyByWeightWhenThePublishedSetIsNotMinimal() {
        final var weights = Map.of(1L, 1L, 2L, 1L, 3L, 1L, 4L, 3L);
        observe(weights, 3L, weights.keySet(), weights.keySet(), Set.of(1L, 2L, 4L));

        assertEquals(Set.of(1L, 4L), preferred());
    }

    @Test
    void waitsForSufficientTimelyWeightBeforePreferringAnything() {
        observe(Set.of(1L, 2L), null);

        assertNull(preferred());
        assertNull(subject.preferenceFor(CONSTRUCTION_ID, EQUAL_WEIGHTS, EQUAL_THRESHOLD));
        assertEquals(0, changes.get());
    }

    @Test
    void keepsThePreferenceThroughIsolatedMisses() {
        observe(EVERYONE, Set.of(1L, 2L, 3L));
        for (int i = 1; i < MISS_THRESHOLD; i++) {
            observe(Set.of(1L, 2L, 4L, 5L), Set.of(1L, 2L, 4L));
        }
        for (int i = 1; i <= 3 * HISTORY_LENGTH; i++) {
            // Once those misses age out, node 3 misses every eighth block, so never more than twice per window
            if (i > HISTORY_LENGTH && i % 8 == 0) {
                observe(Set.of(1L, 2L, 4L, 5L), Set.of(1L, 2L, 4L));
            } else {
                observe(EVERYONE, Set.of(1L, 2L, 3L));
            }
        }

        assertEquals(Set.of(1L, 2L, 3L), preferred());
        assertEquals(1, changes.get());
    }

    @Test
    void replacesAMemberThatMissesTooOftenWithTheLatestMinimalFallback() {
        observe(EVERYONE, Set.of(1L, 2L, 3L));
        for (int i = 0; i < MISS_THRESHOLD; i++) {
            // As if node 5's signature usually arrives before node 4's
            observe(Set.of(1L, 2L, 4L, 5L), Set.of(1L, 2L, 5L));
        }

        assertEquals(Set.of(1L, 2L, 5L), preferred());
        assertEquals(2, changes.get());
        assertEquals(
                2,
                subject.preferenceFor(CONSTRUCTION_ID, EQUAL_WEIGHTS, EQUAL_THRESHOLD)
                        .generation());
    }

    @Test
    void replacementKeepsSurvivorsAndAddsTheMostConsistentlyTimelyNodes() {
        observe(Set.of(1L, 2L, 3L, 5L), Set.of(1L, 2L, 3L));
        for (int i = 0; i < MISS_THRESHOLD; i++) {
            // No signature is published by settlement, so the latest fallback is still the set with node 3
            observe(Set.of(1L, 2L, 4L, 5L), null);
        }

        // Node 5 has been timely for every block, but node 4 missed the first
        assertEquals(Set.of(1L, 2L, 5L), preferred());
    }

    @Test
    void replacementKeepsASurvivorThatMissedOnlyTheLatestBlock() {
        observe(EVERYONE, Set.of(1L, 2L, 3L));
        for (int i = 1; i < MISS_THRESHOLD; i++) {
            observe(Set.of(1L, 2L, 4L, 5L), Set.of(1L, 2L, 4L));
        }
        // Node 3 misses once too often in the same block that node 1 misses for the first time
        observe(Set.of(2L, 4L, 5L), Set.of(2L, 4L, 5L));

        // Node 1 is still under the miss threshold, so it survives; the latest fallback would drop it, so it is not
        // adopted
        assertEquals(Set.of(1L, 2L, 4L), preferred());
        assertEquals(2, changes.get());
    }

    @Test
    void treatsAMissThresholdAboveTheWindowAsTheWholeWindow() {
        missThreshold = Integer.MAX_VALUE;
        observe(EVERYONE, Set.of(1L, 2L, 3L));
        for (int i = 1; i < HISTORY_LENGTH; i++) {
            observe(Set.of(1L, 2L, 4L, 5L), Set.of(1L, 2L, 4L));
        }
        assertEquals(Set.of(1L, 2L, 3L), preferred());

        observe(Set.of(1L, 2L, 4L, 5L), Set.of(1L, 2L, 4L));

        // Node 3 has now missed every block in the window, which is the most it can miss
        assertEquals(Set.of(1L, 2L, 4L), preferred());
    }

    @Test
    void treatsARecoveryThresholdAboveTheCountableRunAsTheLongestRun() {
        recoveryThreshold = Integer.MAX_VALUE;
        observe(EVERYONE, Set.of(1L, 2L, 3L));
        for (int i = 0; i < MISS_THRESHOLD; i++) {
            observe(Set.of(1L, 2L, 4L, 5L), Set.of(1L, 2L, 4L));
        }
        assertEquals(Set.of(1L, 2L, 4L), preferred());
        for (int i = 0; i < MAX_RECOVERY_THRESHOLD; i++) {
            observe(EVERYONE, Set.of(1L, 2L, 4L));
        }
        for (int i = 0; i < MISS_THRESHOLD; i++) {
            observe(Set.of(1L, 2L, 3L, 5L), Set.of(1L, 2L, 3L));
        }

        // Node 3 was timely for the longest run a record counts, so it recovered and can be preferred again
        assertEquals(Set.of(1L, 2L, 3L), preferred());
    }

    @Test
    void replacedMemberIsNotPreferredAgainBeforeItRecovers() {
        observe(EVERYONE, Set.of(1L, 2L, 3L));
        for (int i = 0; i < MISS_THRESHOLD; i++) {
            observe(Set.of(1L, 2L, 4L, 5L), Set.of(1L, 2L, 4L));
        }
        assertEquals(Set.of(1L, 2L, 4L), preferred());
        for (int i = 0; i < RECOVERY_THRESHOLD - MISS_THRESHOLD - 1; i++) {
            observe(EVERYONE, Set.of(1L, 2L, 4L));
        }
        for (int i = 0; i < MISS_THRESHOLD; i++) {
            observe(Set.of(1L, 2L, 3L, 5L), Set.of(1L, 2L, 3L));
        }

        // Though node 3 was the latest fallback, it is still excluded
        assertEquals(Set.of(1L, 2L, 5L), preferred());
    }

    @Test
    void recoveredMemberIsPreferredAgainDespiteOlderMisses() {
        observe(EVERYONE, Set.of(1L, 2L, 3L));
        for (int i = 0; i < MISS_THRESHOLD; i++) {
            observe(Set.of(1L, 2L, 4L, 5L), Set.of(1L, 2L, 4L));
        }
        for (int i = 0; i < RECOVERY_THRESHOLD; i++) {
            observe(EVERYONE, Set.of(1L, 2L, 4L));
        }
        for (int i = 0; i < MISS_THRESHOLD; i++) {
            observe(Set.of(1L, 2L, 3L, 5L), Set.of(1L, 2L, 3L));
        }

        // Node 3's misses are still among the last 16 blocks, but it recovered, so they no longer count
        assertEquals(Set.of(1L, 2L, 3L), preferred());
        assertEquals(3, changes.get());
    }

    @Test
    void unsetsThePreferenceWhenTooLittleWeightIsTimely() {
        observe(EVERYONE, Set.of(1L, 2L, 3L));
        for (int i = 0; i < MISS_THRESHOLD; i++) {
            observe(Set.of(1L, 2L), null);
        }

        assertNull(preferred());
        assertNull(subject.preferenceFor(CONSTRUCTION_ID, EQUAL_WEIGHTS, EQUAL_THRESHOLD));
        assertEquals(2, changes.get());
    }

    @Test
    void classifiesHowEachCapturedPreferenceFared() {
        observe(EVERYONE, Set.of(1L, 2L, 3L));
        observe(EQUAL_WEIGHTS, EQUAL_THRESHOLD, Set.of(1L, 2L, 3L), EVERYONE, Set.of(1L, 2L, 3L));
        observe(EQUAL_WEIGHTS, EQUAL_THRESHOLD, Set.of(1L, 2L, 4L), EVERYONE, Set.of(1L, 2L, 3L));
        observe(EQUAL_WEIGHTS, EQUAL_THRESHOLD, Set.of(1L, 2L, 4L), Set.of(1L, 2L, 4L), Set.of(1L, 2L, 4L));

        assertEquals(List.of(AT_THRESHOLD, WITHIN_GRACE, MISSED), availabilities);
    }

    @Test
    void preferenceRequiresPositiveMemberWeightsAndSufficientWeight() {
        observe(EVERYONE, Set.of(1L, 2L, 3L));
        final var withoutNodeThree = new HashMap<>(EQUAL_WEIGHTS);
        withoutNodeThree.put(3L, 0L);

        assertNull(subject.preferenceFor(CONSTRUCTION_ID, withoutNodeThree, EQUAL_THRESHOLD));
        assertNull(subject.preferenceFor(CONSTRUCTION_ID, EQUAL_WEIGHTS, 3L));
        assertNull(subject.preferenceFor(CONSTRUCTION_ID + 1, EQUAL_WEIGHTS, EQUAL_THRESHOLD));
    }

    @Test
    void learnsOnlyAboutTheRetainedConstruction() {
        observe(EVERYONE, Set.of(1L, 2L, 3L));
        final var preference = subject.preferenceFor(CONSTRUCTION_ID, EQUAL_WEIGHTS, EQUAL_THRESHOLD);

        subject.retainOnly(CONSTRUCTION_ID + 1);
        registerLocal(settledAs(new Settlement(
                CONSTRUCTION_ID,
                EQUAL_WEIGHTS,
                EQUAL_THRESHOLD,
                preference,
                Set.of(1L, 2L, 3L),
                Set.of(1L, 2L, 3L),
                Set.of(1L, 2L, 3L))));
        subject.onBlockStarted(++now, MISS_THRESHOLD, RECOVERY_THRESHOLD);

        assertNull(subject.preferredNodeIds(CONSTRUCTION_ID));
        assertNull(subject.preferredNodeIds(CONSTRUCTION_ID + 1));
        // The settled block is still classified, though it teaches nothing
        assertEquals(List.of(AT_THRESHOLD), availabilities);
    }

    @Test
    void clearForgetsEverything() {
        observe(EVERYONE, Set.of(1L, 2L, 3L));
        final var pending = new CountingAttempt(null);
        registerLocal(pending);
        final var provisional = new CountingAttempt(null);
        subject.registerProvisional(provisional);

        subject.clear();
        subject.retainOnly(CONSTRUCTION_ID);
        subject.onBlockStarted(++now, MISS_THRESHOLD, RECOVERY_THRESHOLD);

        assertNull(preferred());
        assertEquals(0, pending.settleCalls);
        assertEquals(1, pending.forgetCalls);
        assertEquals(1, provisional.forgetCalls);
        // Neither is registered anymore
        subject.registerLocal(provisional);
        subject.onBlockStarted(++now, MISS_THRESHOLD, RECOVERY_THRESHOLD);
        assertEquals(0, provisional.settleCalls);
    }

    @Test
    void settlesAttemptsOnlyOnceDueAndDropsAbandonedOnes() {
        final var abandoned = new CountingAttempt(null);
        abandoned.abandoned = true;
        final var notYetDue = new CountingAttempt(settlement(EVERYONE, Set.of(1L, 2L, 3L)));
        notYetDue.dueAt = now + 2;
        registerLocal(abandoned);
        registerLocal(notYetDue);

        subject.onBlockStarted(++now, MISS_THRESHOLD, RECOVERY_THRESHOLD);
        assertNull(preferred());
        subject.onBlockStarted(++now, MISS_THRESHOLD, RECOVERY_THRESHOLD);
        assertEquals(Set.of(1L, 2L, 3L), preferred());
        subject.onBlockStarted(++now, MISS_THRESHOLD, RECOVERY_THRESHOLD);

        assertEquals(0, abandoned.settleCalls);
        assertEquals(1, abandoned.forgetCalls);
        assertEquals(2, notYetDue.settleCalls);
    }

    @Test
    void forgetsTheOldestPendingAttemptBeyondTheBound() {
        final List<CountingAttempt> attempts = new ArrayList<>();
        for (int i = 0; i <= MAX_PENDING_ATTEMPTS; i++) {
            final var attempt = new CountingAttempt(settlement(EVERYONE, Set.of(1L, 2L, 3L)));
            attempts.add(attempt);
            registerLocal(attempt);
        }

        subject.onBlockStarted(++now, MISS_THRESHOLD, RECOVERY_THRESHOLD);

        assertEquals(0, attempts.getFirst().settleCalls);
        assertEquals(1, attempts.getFirst().forgetCalls);
        attempts.subList(1, attempts.size()).forEach(attempt -> assertEquals(1, attempt.settleCalls));
    }

    @Test
    void forgetsTheOldestProvisionalAttemptBeyondTheBoundAndNeverLearnsFromIt() {
        final List<CountingAttempt> attempts = new ArrayList<>();
        for (int i = 0; i <= MAX_PROVISIONAL_ATTEMPTS; i++) {
            final var attempt = new CountingAttempt(settlement(EVERYONE, Set.of(1L, 2L, 3L)));
            attempts.add(attempt);
            subject.registerProvisional(attempt);
        }
        assertEquals(1, attempts.getFirst().forgetCalls);
        attempts.subList(1, attempts.size()).forEach(attempt -> assertEquals(0, attempt.forgetCalls));

        // The forgotten attempt turns out to sign one of this node's blocks, but has nothing left to teach
        subject.registerLocal(attempts.getFirst());
        subject.onBlockStarted(++now, MISS_THRESHOLD, RECOVERY_THRESHOLD);
        assertEquals(0, attempts.getFirst().settleCalls);
        assertNull(preferred());

        subject.registerLocal(attempts.get(1));
        subject.onBlockStarted(++now, MISS_THRESHOLD, RECOVERY_THRESHOLD);
        assertEquals(1, attempts.get(1).settleCalls);
        assertEquals(Set.of(1L, 2L, 3L), preferred());
    }

    @Test
    void abandonedProvisionalAttemptsForgetTheirObservationsAtTheNextBlock() {
        final var abandoned = new CountingAttempt(null);
        final var open = new CountingAttempt(null);
        subject.registerProvisional(abandoned);
        subject.registerProvisional(open);
        abandoned.abandoned = true;

        subject.onBlockStarted(++now, MISS_THRESHOLD, RECOVERY_THRESHOLD);

        assertEquals(1, abandoned.forgetCalls);
        assertEquals(0, open.forgetCalls);
        assertEquals(0, open.settleCalls);
    }

    @Test
    void lateSettlementsOfOlderBlocksCountInBlockOrder() {
        observe(EVERYONE, Set.of(1L, 2L, 3L));
        final List<CountingAttempt> late = new ArrayList<>();
        for (int i = 0; i < MISS_THRESHOLD; i++) {
            final var attempt = new CountingAttempt(settlement(Set.of(1L, 2L, 4L, 5L), Set.of(1L, 2L, 4L)));
            attempt.dueAt = Long.MAX_VALUE;
            late.add(attempt);
            registerLocal(attempt);
        }
        for (int i = 0; i < HISTORY_LENGTH; i++) {
            observe(EVERYONE, Set.of(1L, 2L, 3L));
        }

        late.forEach(attempt -> attempt.dueAt = Long.MIN_VALUE);
        subject.onBlockStarted(++now, MISS_THRESHOLD, RECOVERY_THRESHOLD);

        // Node 3 only missed blocks older than the last 16, so it stays preferred
        late.forEach(attempt -> assertEquals(1, attempt.settled));
        assertEquals(Set.of(1L, 2L, 3L), preferred());
        assertEquals(1, changes.get());
    }

    @Test
    void aMissThatSettlesLateStillCountsWhileItIsRecent() {
        observe(EVERYONE, Set.of(1L, 2L, 3L));
        final var late = new CountingAttempt(settlement(Set.of(1L, 2L, 4L, 5L), Set.of(1L, 2L, 4L)));
        late.dueAt = Long.MAX_VALUE;
        registerLocal(late);
        for (int i = 1; i < MISS_THRESHOLD; i++) {
            observe(Set.of(1L, 2L, 4L, 5L), Set.of(1L, 2L, 5L));
        }
        assertEquals(Set.of(1L, 2L, 3L), preferred());

        late.dueAt = Long.MIN_VALUE;
        subject.onBlockStarted(++now, MISS_THRESHOLD, RECOVERY_THRESHOLD);

        // Node 3 has now missed three of the last 16 blocks; the latest fallback is the latest block's, not the late
        // block's
        assertEquals(Set.of(1L, 2L, 5L), preferred());
    }

    @Test
    void aRunOfTimelyBlocksCannotSpanABlockStillSettling() {
        observe(EVERYONE, Set.of(1L, 2L, 3L));
        for (int i = 0; i < MISS_THRESHOLD; i++) {
            observe(Set.of(1L, 2L, 4L, 5L), Set.of(1L, 2L, 4L));
        }
        assertEquals(Set.of(1L, 2L, 4L), preferred());
        final int beforeSettling = RECOVERY_THRESHOLD / 2;
        for (int i = 0; i < beforeSettling; i++) {
            observe(EVERYONE, Set.of(1L, 2L, 4L));
        }
        final var settling = new CountingAttempt(settlement(Set.of(1L, 2L, 4L, 5L), Set.of(1L, 2L, 4L)));
        settling.dueAt = Long.MAX_VALUE;
        registerLocal(settling);
        for (int i = beforeSettling; i < RECOVERY_THRESHOLD - MISS_THRESHOLD; i++) {
            observe(EVERYONE, Set.of(1L, 2L, 4L));
        }
        for (int i = 0; i < MISS_THRESHOLD; i++) {
            observe(Set.of(1L, 2L, 3L, 5L), Set.of(1L, 2L, 3L));
        }

        // Node 3 was timely for the recovery threshold of settled blocks, but not since the block still settling
        assertEquals(Set.of(1L, 2L, 5L), preferred());
    }

    @Test
    void aBlockThatSettlesAfterEveryRememberedBlockTeachesNothing() {
        observe(EVERYONE, Set.of(1L, 2L, 3L));
        // Node 3 missed this block, which published a fallback, but it settles only once every remembered block is
        // newer
        final var late = new CountingAttempt(settlement(Set.of(1L, 2L, 4L, 5L), Set.of(1L, 2L, 5L)));
        late.dueAt = Long.MAX_VALUE;
        registerLocal(late);
        for (int i = 0; i < MAX_RECOVERY_THRESHOLD; i++) {
            observe(EVERYONE, Set.of(1L, 2L, 3L));
        }
        late.dueAt = Long.MIN_VALUE;
        subject.onBlockStarted(++now, MISS_THRESHOLD, RECOVERY_THRESHOLD);
        assertEquals(1, late.settled);

        for (int i = 0; i < MISS_THRESHOLD; i++) {
            observe(Set.of(1L, 2L, 4L, 5L), null);
        }

        // So its fallback is not the most recent one, and the replacement falls back to the most timely nodes
        assertEquals(Set.of(1L, 2L, 4L), preferred());
    }

    @Test
    void ignoresNodesWithoutWeight() {
        final var weights = Map.of(1L, 1L, 2L, 1L, 3L, 1L, 4L, 0L);
        observe(weights, 1L, weights.keySet(), weights.keySet(), Set.of(1L, 4L, 2L));

        assertEquals(Set.of(1L, 2L), preferred());
    }

    private @Nullable Set<Long> preferred() {
        return subject.preferredNodeIds(CONSTRUCTION_ID);
    }

    private void observe(@NonNull final Set<Long> timely, @Nullable final Set<Long> published) {
        observe(EQUAL_WEIGHTS, EQUAL_THRESHOLD, published == null ? timely : published, timely, published);
    }

    private void observe(
            @NonNull final Map<Long, Long> weights,
            final long threshold,
            @NonNull final Set<Long> atThreshold,
            @NonNull final Set<Long> timely,
            @Nullable final Set<Long> published) {
        final var preference = subject.preferenceFor(CONSTRUCTION_ID, weights, threshold);
        registerLocal(settledAs(
                new Settlement(CONSTRUCTION_ID, weights, threshold, preference, timely, atThreshold, published)));
        subject.onBlockStarted(++now, missThreshold, recoveryThreshold);
    }

    private Settlement settlement(@NonNull final Set<Long> timely, @NonNull final Set<Long> published) {
        return new Settlement(
                CONSTRUCTION_ID,
                EQUAL_WEIGHTS,
                EQUAL_THRESHOLD,
                subject.preferenceFor(CONSTRUCTION_ID, EQUAL_WEIGHTS, EQUAL_THRESHOLD),
                timely,
                published,
                published);
    }

    private static LocalAttempt settledAs(@NonNull final Settlement settlement) {
        return new CountingAttempt(settlement);
    }

    /**
     * Registers the attempt the way signing does: provisionally when it opens, then as one of this node's blocks.
     */
    private void registerLocal(@NonNull final LocalAttempt attempt) {
        subject.registerProvisional(attempt);
        subject.registerLocal(attempt);
    }

    /**
     * A local attempt that settles as given once due, counting how often it was asked.
     */
    private static final class CountingAttempt implements LocalAttempt {
        @Nullable
        private final Settlement settlement;

        private long dueAt = Long.MIN_VALUE;
        private boolean abandoned;
        private int settleCalls;
        private int settled;
        private int forgetCalls;

        private CountingAttempt(@Nullable final Settlement settlement) {
            this.settlement = settlement;
        }

        @Override
        public @Nullable Settlement settle(final long nowNanos) {
            settleCalls++;
            if (nowNanos < dueAt || settlement == null) {
                return null;
            }
            settled++;
            return settlement;
        }

        @Override
        public boolean isAbandoned() {
            return abandoned;
        }

        @Override
        public void forgetObservations() {
            forgetCalls++;
        }
    }
}
