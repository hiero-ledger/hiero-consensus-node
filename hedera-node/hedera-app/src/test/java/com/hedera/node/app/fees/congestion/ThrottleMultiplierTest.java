// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.fees.congestion;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.hedera.node.app.hapi.utils.throttles.CongestibleThrottle;
import com.hedera.node.config.types.CongestionMultipliers;
import java.time.Instant;
import java.util.List;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith({MockitoExtension.class})
class ThrottleMultiplierTest {
    private static final long DEFAULT_MULTIPLIER = 1L;
    private static final long THROTTLE_CAPACITY = 100_000L;

    @Mock
    private CongestionMultipliers congestionMultipliers;

    @Mock
    private CongestibleThrottle throttle;

    private ThrottleMultiplier subject;

    @BeforeEach
    void setUp() {
        congestionMultipliers = mock(CongestionMultipliers.class);
        throttle = mock(CongestibleThrottle.class);

        Supplier<CongestionMultipliers> multiplierSupplier = () -> congestionMultipliers;
        Supplier<List<? extends CongestibleThrottle>> throttleSource = () -> List.of(throttle);

        subject = new ThrottleMultiplier(
                "UsageType",
                "AbbrevUsageType",
                "CongestionType",
                mock(LongSupplier.class),
                multiplierSupplier,
                throttleSource);

        assertEquals(DEFAULT_MULTIPLIER, subject.currentMultiplier());
    }

    @Test
    void testUpdateMultiplier() {
        final var firstMultiplier = 2L;
        final var secondMultiplier = 3L;
        final var thirdMultiplier = 4L;
        when(congestionMultipliers.multipliers())
                .thenReturn(new long[] {firstMultiplier, secondMultiplier, thirdMultiplier});

        final var firstUsagePercentTrigger = 5;
        final var secondUsagePercentTrigger = 10;
        final var thirdUsagePercentTrigger = 90;
        when(congestionMultipliers.usagePercentTriggers())
                .thenReturn(new int[] {firstUsagePercentTrigger, secondUsagePercentTrigger, thirdUsagePercentTrigger});
        when(throttle.capacity()).thenReturn(THROTTLE_CAPACITY);
        subject.resetExpectations();

        var usagePercentage = 7;
        when(throttle.used()).thenReturn(usagePercentage * (THROTTLE_CAPACITY / 100));
        subject.updateMultiplier(Instant.now());
        assertEquals(firstMultiplier, subject.currentMultiplier());

        usagePercentage = 50;
        when(throttle.used()).thenReturn(usagePercentage * (THROTTLE_CAPACITY / 100));
        subject.updateMultiplier(Instant.now());
        assertEquals(secondMultiplier, subject.currentMultiplier());

        usagePercentage = 95;
        when(throttle.used()).thenReturn(usagePercentage * (THROTTLE_CAPACITY / 100));
        subject.updateMultiplier(Instant.now());
        assertEquals(thirdMultiplier, subject.currentMultiplier());
    }

    @Test
    void testResetCongestionLevelStarts() {
        Instant[] startTimes = {Instant.now(), Instant.now().plusSeconds(10)};

        subject.resetCongestionLevelStarts(startTimes);

        assertEquals(startTimes[0], subject.congestionLevelStarts()[0]);
        assertEquals(startTimes[1], subject.congestionLevelStarts()[1]);
    }

    @Test
    void testResetCongestionLevelStartsIgnoresTierCountMismatch() {
        when(congestionMultipliers.multipliers()).thenReturn(new long[] {2L, 3L, 4L});
        when(congestionMultipliers.usagePercentTriggers()).thenReturn(new int[] {5, 10, 90});
        when(throttle.capacity()).thenReturn(THROTTLE_CAPACITY);
        subject.resetExpectations();

        // A restored array whose length no longer matches the active tier count (the number of
        // congestion multiplier tiers changed since it was saved) must be ignored, not adopted,
        // so the handle path does not index out of bounds on the next update.
        final Instant[] staleStarts = {Instant.now(), Instant.now()};
        subject.resetCongestionLevelStarts(staleStarts);

        assertEquals(3, subject.congestionLevelStarts().length);
        assertDoesNotThrow(() -> subject.updateMultiplier(Instant.now()));
    }

    @Test
    void testResetCongestionLevelStartsAdoptsMatchingTierCount() {
        when(congestionMultipliers.multipliers()).thenReturn(new long[] {2L, 3L, 4L});
        when(congestionMultipliers.usagePercentTriggers()).thenReturn(new int[] {5, 10, 90});
        when(throttle.capacity()).thenReturn(THROTTLE_CAPACITY);
        subject.resetExpectations();

        // A restored array whose length matches the active tier count is adopted as-is.
        final Instant[] startTimes = {
            Instant.now(), Instant.now().plusSeconds(10), Instant.now().plusSeconds(20)
        };
        subject.resetCongestionLevelStarts(startTimes);

        assertEquals(startTimes.length, subject.congestionLevelStarts().length);
        assertEquals(startTimes[0], subject.congestionLevelStarts()[0]);
        assertEquals(startTimes[1], subject.congestionLevelStarts()[1]);
        assertEquals(startTimes[2], subject.congestionLevelStarts()[2]);
    }

    @Test
    void stateGenerationChangesExactlyWhenTheCongestionLevelStartsAreDiscarded() {
        when(congestionMultipliers.multipliers()).thenReturn(new long[] {2L, 3L});
        when(congestionMultipliers.usagePercentTriggers()).thenReturn(new int[] {50, 90});
        subject.resetExpectations();
        final var afterReset = subject.stateGeneration();

        // An update under the same configuration keeps the starts
        subject.updateMultiplier(Instant.ofEpochSecond(1L));
        assertEquals(afterReset, subject.stateGeneration());

        // A changed configuration makes the next update discard them
        congestionMultipliers = mock(CongestionMultipliers.class);
        when(congestionMultipliers.multipliers()).thenReturn(new long[] {2L, 4L});
        when(congestionMultipliers.usagePercentTriggers()).thenReturn(new int[] {50, 90});
        subject.updateMultiplier(Instant.ofEpochSecond(2L));
        final var afterConfigChange = subject.stateGeneration();
        assertNotEquals(afterReset, afterConfigChange);

        // And so does an explicit reset
        subject.resetExpectations();
        assertNotEquals(afterConfigChange, subject.stateGeneration());
    }

    @Test
    void refreshedMultiplierAfterRestoringStartsMatchesRunningInstance() {
        givenThreeTiersAtNinetyFivePercentUsage();
        final var running = subjectWithMinCongestionPeriod(60L);
        running.resetExpectations();
        final var congestionStart = Instant.ofEpochSecond(1_000_000L);
        running.updateMultiplier(congestionStart);
        assertEquals(DEFAULT_MULTIPLIER, running.currentMultiplier());
        final var lastTracked = congestionStart.plusSeconds(61);
        running.updateMultiplier(lastTracked);
        assertEquals(4L, running.currentMultiplier());

        // A node that restarts or reconnects restores only the congestion level starts from state
        final var restored = subjectWithMinCongestionPeriod(60L);
        restored.resetExpectations();
        restored.resetCongestionLevelStarts(running.congestionLevelStarts());
        assertEquals(DEFAULT_MULTIPLIER, restored.currentMultiplier());

        final var nextTxnTime = lastTracked.plusSeconds(1);
        running.refreshMultiplier(nextTxnTime);
        restored.refreshMultiplier(nextTxnTime);
        assertEquals(4L, restored.currentMultiplier());
        assertEquals(running.currentMultiplier(), restored.currentMultiplier());
    }

    @Test
    void refreshMultiplierEvaluatesStartsAtGivenTimeWithoutChangingThem() {
        givenThreeTiersAtNinetyFivePercentUsage();
        final var running = subjectWithMinCongestionPeriod(60L);
        running.resetExpectations();
        final var congestionStart = Instant.ofEpochSecond(1_000_000L);
        running.updateMultiplier(congestionStart);
        final var startsBefore = running.congestionLevelStarts();

        running.refreshMultiplier(congestionStart.plusSeconds(59));
        assertEquals(DEFAULT_MULTIPLIER, running.currentMultiplier());
        running.refreshMultiplier(congestionStart.plusSeconds(60));
        assertEquals(4L, running.currentMultiplier());
        assertArrayEquals(startsBefore, running.congestionLevelStarts());
    }

    @Test
    void refreshMultiplierIsNoopWithoutActiveConfig() {
        subject.refreshMultiplier(Instant.now());

        assertEquals(DEFAULT_MULTIPLIER, subject.currentMultiplier());
    }

    @Test
    void multiplierChangeDuringCongestionPricesTheSameOnRunningAndRestartedNodesOnlyAfterAReset() {
        givenThreeTiersAtNinetyFivePercentUsage();
        final var running = subjectWithMinCongestionPeriod(60L);
        running.resetExpectations();
        final var congestionStart = Instant.ofEpochSecond(1_000_000L);
        running.updateMultiplier(congestionStart);
        final var lastTracked = congestionStart.plusSeconds(61);
        running.updateMultiplier(lastTracked);
        assertEquals(4L, running.currentMultiplier());

        // A network-properties update changes only the top multiplier, keeping the tier count
        congestionMultipliers = mock(CongestionMultipliers.class);
        when(congestionMultipliers.multipliers()).thenReturn(new long[] {2L, 3L, 8L});
        when(congestionMultipliers.usagePercentTriggers()).thenReturn(new int[] {5, 10, 90});
        final var nextTxnTime = lastTracked.plusSeconds(1);

        // Without a reset, the running node still prices from the previous tiers, while a node restarted from the
        // same saved starts prices from the new ones
        final var savedStarts = running.congestionLevelStarts();
        final var restartedWithoutReset = subjectWithMinCongestionPeriod(60L);
        restartedWithoutReset.resetExpectations();
        restartedWithoutReset.resetCongestionLevelStarts(savedStarts);
        running.refreshMultiplier(nextTxnTime);
        restartedWithoutReset.refreshMultiplier(nextTxnTime);
        assertEquals(4L, running.currentMultiplier());
        assertEquals(8L, restartedWithoutReset.currentMultiplier());

        // With the reset the update now triggers, the running node discards its starts, and a node restarted from
        // the state saved after the update restores those discarded starts, so both price the same
        running.resetExpectations();
        final var restarted = subjectWithMinCongestionPeriod(60L);
        restarted.resetExpectations();
        restarted.resetCongestionLevelStarts(running.congestionLevelStarts());
        running.refreshMultiplier(nextTxnTime);
        restarted.refreshMultiplier(nextTxnTime);
        assertEquals(running.currentMultiplier(), restarted.currentMultiplier());
    }

    private void givenThreeTiersAtNinetyFivePercentUsage() {
        when(congestionMultipliers.multipliers()).thenReturn(new long[] {2L, 3L, 4L});
        when(congestionMultipliers.usagePercentTriggers()).thenReturn(new int[] {5, 10, 90});
        when(throttle.capacity()).thenReturn(THROTTLE_CAPACITY);
        when(throttle.used()).thenReturn(95 * (THROTTLE_CAPACITY / 100));
    }

    private ThrottleMultiplier subjectWithMinCongestionPeriod(final long minPeriodSecs) {
        return new ThrottleMultiplier(
                "UsageType",
                "AbbrevUsageType",
                "CongestionType",
                () -> minPeriodSecs,
                () -> congestionMultipliers,
                () -> List.of(throttle));
    }
}
