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
    void eachRankWaitsOneStepLongerUpToTheMaximum() {
        final var roster = LongStream.range(0, 5).mapToObj(id -> node(id, 1)).toList();
        final var digest = digestStartingWith(0L);

        assertThat(ClprSubmissionStagger.delay(0, roster, digest, STEP, MAX)).isZero();
        assertThat(ClprSubmissionStagger.delay(1, roster, digest, STEP, MAX)).isEqualTo(Duration.ofSeconds(3));
        assertThat(ClprSubmissionStagger.delay(2, roster, digest, STEP, MAX)).isEqualTo(Duration.ofSeconds(6));
        assertThat(ClprSubmissionStagger.delay(3, roster, digest, STEP, MAX)).isEqualTo(MAX);
        assertThat(ClprSubmissionStagger.delay(4, roster, digest, STEP, MAX)).isEqualTo(MAX);
        assertThat(ClprSubmissionStagger.delay(3, roster, digest, STEP, Duration.ofMillis(9_001)))
                .isEqualTo(MAX);
        assertThat(ClprSubmissionStagger.delay(3, roster, digest, STEP, Duration.ofMillis(8_999)))
                .isEqualTo(Duration.ofMillis(8_999));
        // A maximum the rank does not divide: the step is exactly the truncated quotient, and the wait stays under it
        assertThat(ClprSubmissionStagger.delay(
                        3, roster, digest, Duration.ofNanos(3_333_333_333L), Duration.ofSeconds(10)))
                .isEqualTo(Duration.ofNanos(9_999_999_999L));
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
