// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows.clpr;

import static org.assertj.core.api.Assertions.assertThat;

import com.hedera.hapi.node.base.AccountID;
import com.hedera.node.app.info.NodeInfoImpl;
import com.hedera.node.app.spi.info.NodeInfo;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;

class ClprSubmissionStaggerTest {
    private static final Duration STEP = Duration.ofSeconds(3);
    private static final Duration MAX = Duration.ofSeconds(9);
    private static final List<NodeInfo> SEVEN_NODES =
            LongStream.range(0, 7).mapToObj(id -> node(id, 1)).toList();

    @Test
    void everyNodeDerivesTheSameRankingWhateverTheOrderOfItsRoster() {
        final var random = new Random(28691);
        final var shuffled = new ArrayList<>(SEVEN_NODES);
        for (int i = 0; i < 100; i++) {
            final var digest = randomDigest(random);
            Collections.shuffle(shuffled, random);
            for (final var node : SEVEN_NODES) {
                assertThat(ClprSubmissionStagger.rank(node.nodeId(), shuffled, digest))
                        .isEqualTo(ClprSubmissionStagger.rank(node.nodeId(), SEVEN_NODES, digest));
            }
        }
    }

    @Test
    void theRanksOfTheRosterAreAPermutationWithExactlyOneNodeThatDoesNotWait() {
        final var random = new Random(1);
        for (int i = 0; i < 100; i++) {
            final var digest = randomDigest(random);
            final var ranks = SEVEN_NODES.stream()
                    .map(node -> ClprSubmissionStagger.rank(node.nodeId(), SEVEN_NODES, digest))
                    .toList();
            assertThat(ranks).containsExactlyInAnyOrder(0, 1, 2, 3, 4, 5, 6);
            assertThat(SEVEN_NODES.stream()
                            .filter(node -> ClprSubmissionStagger.delay(node.nodeId(), SEVEN_NODES, digest, STEP, MAX)
                                    .isZero()))
                    .hasSize(1);
        }
    }

    @Test
    void theNodeThatGoesFirstRotatesEvenlyAcrossBundles() {
        final var random = new Random(2);
        final Map<Long, Integer> firsts = new HashMap<>();
        for (int i = 0; i < 1_000; i++) {
            final var digest = randomDigest(random);
            for (final var node : SEVEN_NODES) {
                if (ClprSubmissionStagger.rank(node.nodeId(), SEVEN_NODES, digest) == 0) {
                    firsts.merge(node.nodeId(), 1, Integer::sum);
                }
            }
        }
        // About 143 each; four standard deviations (about 11) either side.
        assertThat(firsts).hasSize(7);
        assertThat(firsts.values()).allSatisfy(count -> assertThat(count).isBetween(100, 186));
    }

    @Test
    void theDigestRotatesTheRosterSortedById() {
        final var roster = List.of(node(30, 1), node(10, 1), node(20, 1));

        // A first long of 1 rotates [10, 20, 30] left by one: 20 goes first, then 30, then 10.
        final var digest = digestStartingWith(1L);
        assertThat(ClprSubmissionStagger.rank(20, roster, digest)).isZero();
        assertThat(ClprSubmissionStagger.rank(30, roster, digest)).isEqualTo(1);
        assertThat(ClprSubmissionStagger.rank(10, roster, digest)).isEqualTo(2);
        // A negative first long still rotates by a valid amount: -1 mod 3 is 2.
        assertThat(ClprSubmissionStagger.rank(30, roster, digestStartingWith(-1L)))
                .isZero();
    }

    @Test
    void eachRankWaitsOneStepLongerWhileTheLastRankStaysWithinTheMaximum() {
        final var roster = LongStream.range(0, 4).mapToObj(id -> node(id, 1)).toList();
        final var digest = digestStartingWith(0L);

        assertThat(delays(roster, digest, STEP, MAX))
                .containsExactly(Duration.ZERO, Duration.ofSeconds(3), Duration.ofSeconds(6), Duration.ofSeconds(9));
        // A maximum the last rank does not divide: the step is exactly the truncated quotient, so nothing spreads.
        assertThat(delays(roster, digest, Duration.ofNanos(3_333_333_333L), Duration.ofSeconds(10)))
                .containsExactly(
                        Duration.ZERO,
                        Duration.ofNanos(3_333_333_333L),
                        Duration.ofNanos(6_666_666_666L),
                        Duration.ofNanos(9_999_999_999L));
    }

    @Test
    void theRanksThatWouldWaitPastTheMaximumShareTheLastStepInsteadOfCollapsingOntoIt() {
        final var five = LongStream.range(0, 5).mapToObj(id -> node(id, 1)).toList();
        final var digest = digestStartingWith(0L);

        // Ranks 3 and 4 would wait 9 s and 12 s; instead they share the last step, from 6 s to 9 s.
        assertThat(delays(five, digest, STEP, MAX))
                .containsExactly(
                        Duration.ZERO,
                        Duration.ofSeconds(3),
                        Duration.ofSeconds(6),
                        Duration.ofMillis(7_500),
                        Duration.ofSeconds(9));
        // A maximum just above 9 s keeps two ranks on whole steps; just below it, one.
        assertThat(delays(five, digest, STEP, Duration.ofMillis(9_001)))
                .containsExactly(
                        Duration.ZERO,
                        Duration.ofSeconds(3),
                        Duration.ofSeconds(6),
                        Duration.ofMillis(7_501),
                        Duration.ofMillis(9_001));
        assertThat(delays(five, digest, STEP, Duration.ofMillis(8_999)))
                .containsExactly(
                        Duration.ZERO,
                        Duration.ofSeconds(3),
                        Duration.ofMillis(6_999),
                        Duration.ofMillis(7_999),
                        Duration.ofMillis(8_999));
    }

    @Test
    void inALargeNetworkNoTwoRanksWaitTheSameTime() {
        final var roster = LongStream.range(0, 31).mapToObj(id -> node(id, 1)).toList();
        final var delays = delays(roster, digestStartingWith(0L), STEP, MAX);

        assertThat(delays.subList(0, 3)).containsExactly(Duration.ZERO, Duration.ofSeconds(3), Duration.ofSeconds(6));
        assertThat(delays).isSorted().doesNotHaveDuplicates();
        assertThat(delays.getLast()).isEqualTo(MAX);
        // The 28 ranks after the third share the 3 s from 6 s to 9 s: about 107 ms apart.
        assertThat(delays.get(3))
                .isEqualTo(Duration.ofSeconds(6).plus(Duration.ofSeconds(3).dividedBy(28)));
    }

    @Test
    void aStepLongerThanTheMaximumSpreadsEveryRankUpToIt() {
        final var five = LongStream.range(0, 5).mapToObj(id -> node(id, 1)).toList();

        assertThat(delays(five, digestStartingWith(0L), Duration.ofSeconds(20), Duration.ofSeconds(8)))
                .containsExactly(
                        Duration.ZERO,
                        Duration.ofSeconds(2),
                        Duration.ofSeconds(4),
                        Duration.ofSeconds(6),
                        Duration.ofSeconds(8));
    }

    @Test
    void twoEncodingsOfTheSameMessageRangeGetTheSameTurns() {
        final var channel = Bytes.fromHex("0a".repeat(32));
        // The turn key depends on the channel and the last message only, never on the bundle's bytes.
        final var key = ClprSubmissionStagger.turnKey(channel, 42L);
        assertThat(ClprSubmissionStagger.turnKey(Bytes.fromHex("0a".repeat(32)), 42L))
                .isEqualTo(key);
        assertThat(key.length()).isEqualTo(32L);
        assertThat(ClprSubmissionStagger.turnKey(channel, 43L)).isNotEqualTo(key);
        assertThat(ClprSubmissionStagger.turnKey(Bytes.fromHex("0b".repeat(32)), 42L))
                .isNotEqualTo(key);
    }

    @Test
    void theNodeThatGoesFirstRotatesEvenlyAcrossMessages() {
        final var channel = Bytes.fromHex("0a".repeat(32));
        final Map<Long, Integer> firsts = new HashMap<>();
        for (long lastMessageId = 1; lastMessageId <= 1_000; lastMessageId++) {
            final var key = ClprSubmissionStagger.turnKey(channel, lastMessageId);
            for (final var node : SEVEN_NODES) {
                if (ClprSubmissionStagger.rank(node.nodeId(), SEVEN_NODES, key) == 0) {
                    firsts.merge(node.nodeId(), 1, Integer::sum);
                }
            }
        }
        assertThat(firsts).hasSize(7);
        assertThat(firsts.values()).allSatisfy(count -> assertThat(count).isBetween(100, 186));
    }

    @Test
    void aStepTooLargeToMultiplyStillWaitsOnlyTheMaximum() {
        final var digest = digestStartingWith(0L);

        assertThat(ClprSubmissionStagger.delay(
                        6, SEVEN_NODES, digest, Duration.ofSeconds(Long.MAX_VALUE / 2), Duration.ofSeconds(9)))
                .isEqualTo(Duration.ofSeconds(9));
    }

    @Test
    void aNodeOutsideTheRosterRanksLast() {
        final var digest = digestStartingWith(0L);

        assertThat(ClprSubmissionStagger.rank(99, SEVEN_NODES, digest)).isEqualTo(7);
        assertThat(ClprSubmissionStagger.delay(99, SEVEN_NODES, digest, STEP, MAX))
                .isEqualTo(MAX);
        assertThat(ClprSubmissionStagger.delay(99, SEVEN_NODES, digest, STEP, Duration.ofMinutes(1)))
                .isEqualTo(Duration.ofSeconds(21));
    }

    @Test
    void zeroWeightNodesRankAfterTheRestAndDoNotShiftThem() {
        final var withZeroWeight = new ArrayList<>(SEVEN_NODES);
        withZeroWeight.add(node(3_000, 0));
        withZeroWeight.add(node(-1, 0));
        final var random = new Random(3);
        for (int i = 0; i < 100; i++) {
            final var digest = randomDigest(random);
            for (final var node : SEVEN_NODES) {
                assertThat(ClprSubmissionStagger.rank(node.nodeId(), withZeroWeight, digest))
                        .isEqualTo(ClprSubmissionStagger.rank(node.nodeId(), SEVEN_NODES, digest));
            }
            assertThat(ClprSubmissionStagger.rank(3_000, withZeroWeight, digest))
                    .isEqualTo(7);
        }
    }

    @Test
    void aSingleNodeRosterNeverWaits() {
        final var random = new Random(4);
        for (int i = 0; i < 100; i++) {
            assertThat(ClprSubmissionStagger.delay(5, List.of(node(5, 1)), randomDigest(random), STEP, MAX))
                    .isZero();
        }
    }

    @Test
    void aZeroStepOrMaximumNeverWaits() {
        final var digest = digestStartingWith(0L);

        assertThat(ClprSubmissionStagger.delay(6, SEVEN_NODES, digest, Duration.ZERO, MAX))
                .isZero();
        assertThat(ClprSubmissionStagger.delay(6, SEVEN_NODES, digest, STEP, Duration.ZERO))
                .isZero();
        assertThat(ClprSubmissionStagger.delay(6, SEVEN_NODES, digest, Duration.ofSeconds(-1), MAX))
                .isZero();
    }

    @Test
    void anEmptyRosterRanksEveryNodeFirst() {
        assertThat(ClprSubmissionStagger.rank(1, List.of(), digestStartingWith(5L)))
                .isZero();
    }

    /** The wait of each node of {@code roster}, ordered by rank. */
    private static List<Duration> delays(
            final List<NodeInfo> roster, final Bytes key, final Duration step, final Duration max) {
        return roster.stream()
                .sorted(Comparator.comparingInt(node -> ClprSubmissionStagger.rank(node.nodeId(), roster, key)))
                .map(node -> ClprSubmissionStagger.delay(node.nodeId(), roster, key, step, max))
                .toList();
    }

    private static NodeInfo node(final long nodeId, final long weight) {
        return new NodeInfoImpl(
                nodeId,
                AccountID.newBuilder().accountNum(3 + nodeId).build(),
                weight,
                List.of(),
                null,
                List.of(),
                false,
                null);
    }

    private static Bytes randomDigest(final Random random) {
        final var bytes = new byte[32];
        random.nextBytes(bytes);
        return Bytes.wrap(bytes);
    }

    private static Bytes digestStartingWith(final long first) {
        return Bytes.wrap(ByteBuffer.allocate(32).putLong(first).array());
    }
}
