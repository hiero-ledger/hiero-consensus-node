// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows.clpr;

import static java.util.Objects.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.data.Offset.offset;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

import com.hedera.hapi.node.base.ServiceEndpoint;
import com.hedera.hapi.node.state.clpr.ClprChannel;
import com.hedera.hapi.node.state.clpr.ClprChannelStatus;
import com.hedera.hapi.node.state.clpr.ClprEndpoint;
import com.hedera.hapi.node.state.clpr.ClprServiceEndpoint;
import com.hedera.node.app.spi.info.NetworkInfo;
import com.hedera.node.app.spi.info.NodeInfo;
import com.hedera.node.config.ConfigProvider;
import com.hedera.node.config.VersionedConfiguration;
import com.hedera.node.config.data.ClprConfig;
import com.hedera.node.config.data.GrpcConfig;
import com.hedera.node.config.testfixtures.ClprConfigBuilder;
import com.hedera.node.config.testfixtures.HederaTestConfigBuilder;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class ClprPeerSelectorTest {

    private static final Bytes CHANNEL_ID =
            Bytes.fromHex("01000000000000000000000000000000000000000000000000000000000000ab");
    private static final int GRPC_PORT = 50211;
    private static final int PEER_PORT = 50211;
    /**
     * Failures that open a breaker under the default {@code clpr.retryMaxAttempts}.
     */
    private static final int FAILURES_TO_OPEN = 5;

    private static final Bytes OTHER_CHANNEL_ID =
            Bytes.fromHex("02000000000000000000000000000000000000000000000000000000000000cd");

    private static final ClprEndpoint PEER_1 = endpoint("10.0.0.1");
    private static final ClprEndpoint PEER_2 = endpoint("10.0.0.2");
    private static final ClprEndpoint PEER_3 = endpoint("10.0.0.3");
    private static final String PEER_1_ID = "10.0.0.1:" + PEER_PORT;
    private static final String PEER_2_ID = "10.0.0.2:" + PEER_PORT;
    private static final String PEER_3_ID = "10.0.0.3:" + PEER_PORT;

    @Mock
    private ConfigProvider configProvider;

    @Mock
    private VersionedConfiguration versionedConfig;

    @Mock
    private NetworkInfo networkInfo;

    private ClprPeerSelector subject;
    private final AtomicLong nanoTime = new AtomicLong();

    @BeforeEach
    void setUp() {
        lenient().when(configProvider.getConfiguration()).thenReturn(versionedConfig);
        lenient()
                .when(versionedConfig.getConfigData(ClprConfig.class))
                .thenReturn(ClprConfigBuilder.newBuilder()
                        .enabled(true)
                        .syncPeerExclusionEnabled(true)
                        .build());
        // Self-detection treats a loopback host on the configured gRPC port as this node.
        lenient()
                .when(versionedConfig.getConfigData(GrpcConfig.class))
                .thenReturn(
                        new GrpcConfig(GRPC_PORT, 50212, true, 50213, 60211, 60212, 4_194_304, 4_194_304, 4_194_304));
        subject = new ClprPeerSelector(configProvider, networkInfo, nanoTime::get);
    }

    @Nested
    @DisplayName("internal getter caching")
    class GetterCachingTests {

        @Test
        @DisplayName("given the same peer twice, then getCircuitBreaker() returns the cached instance")
        void givenSamePeer_thenGetCircuitBreakerReturnsCachedInstance() {
            final var cb1 = subject.getCircuitBreaker(CHANNEL_ID, PEER_1_ID);
            final var cb2 = subject.getCircuitBreaker(CHANNEL_ID, PEER_1_ID);
            assertThat(cb1).isSameAs(cb2);
        }

        @Test
        @DisplayName("given two different peers, then getCircuitBreaker() returns distinct instances")
        void givenDifferentPeers_thenGetCircuitBreakerReturnsDistinctInstances() {
            final var cb1 = subject.getCircuitBreaker(CHANNEL_ID, PEER_1_ID);
            final var cb2 = subject.getCircuitBreaker(CHANNEL_ID, PEER_2_ID);
            assertThat(cb1).isNotSameAs(cb2);
        }

        @Test
        @DisplayName("given the same peer twice, then getReputation() returns the cached instance")
        void givenSamePeer_thenGetReputationReturnsCachedInstance() {
            final var rep1 = subject.getReputation(CHANNEL_ID, PEER_1_ID);
            final var rep2 = subject.getReputation(CHANNEL_ID, PEER_1_ID);
            assertThat(rep1).isSameAs(rep2);
        }

        @Test
        @DisplayName("given two different peers, then getReputation() returns distinct instances")
        void givenDifferentPeers_thenGetReputationReturnsDistinctInstances() {
            final var rep1 = subject.getReputation(CHANNEL_ID, PEER_1_ID);
            final var rep2 = subject.getReputation(CHANNEL_ID, PEER_2_ID);
            assertThat(rep1).isNotSameAs(rep2);
        }
    }

    @Nested
    @DisplayName("selectEndpoint()")
    class SelectEndpoint {

        @Test
        @DisplayName("given no endpoints, then no peer is selected")
        void givenNoEndpoints_thenNoPeerIsSelected() {
            assertThat(subject.selectEndpoint(channel(), List.of())).isNull();
        }

        @Test
        @DisplayName("given a single endpoint, then it is selected under its host:port id")
        void givenSingleEndpoint_thenItIsSelected() {
            final var selected = subject.selectEndpoint(channel(), List.of(PEER_1));

            assertThat(selected).isNotNull();
            assertThat(selected.peerId()).isEqualTo(PEER_1_ID);
            assertThat(selected.endpoint()).isEqualTo(PEER_1);
        }

        @Test
        void dnsRetryStateIgnoresCaseAndPreservesTheTrailingDot() {
            final var absolute = endpoint("Peer.svc.cluster.local.");
            final var relative = endpoint("Peer.svc.cluster.local");
            final var selected = requireNonNull(subject.selectEndpoint(channel(), List.of(absolute)));
            subject.recordFailure(CHANNEL_ID, selected.peerId());
            assertThat(subject.selectEndpoint(channel(), List.of(endpoint("PEER.svc.cluster.local."))))
                    .isNull();
            assertThat(requireNonNull(subject.selectEndpoint(channel(), List.of(relative, absolute)))
                            .endpoint())
                    .isEqualTo(relative);
        }

        @Test
        @DisplayName("given an endpoint without a service endpoint, then it is skipped")
        void givenEndpointWithoutServiceEndpoint_thenItIsSkipped() {
            final var malformed = PEER_1.copyBuilder()
                    .serviceEndpoint((ClprServiceEndpoint) null)
                    .build();

            assertThat(requireNonNull(subject.selectEndpoint(channel(), List.of(malformed, PEER_2)))
                            .peerId())
                    .isEqualTo(PEER_2_ID);
            assertThat(subject.selectEndpoint(channel(), List.of(malformed))).isNull();
        }

        @Test
        @DisplayName("given an endpoint with an empty address, then it is skipped")
        void givenEndpointWithEmptyAddress_thenItIsSkipped() {
            final var outboundOnly = endpoint("");

            assertThat(requireNonNull(subject.selectEndpoint(channel(), List.of(outboundOnly, PEER_2)))
                            .peerId())
                    .isEqualTo(PEER_2_ID);
            assertThat(subject.selectEndpoint(channel(), List.of(outboundOnly))).isNull();
        }

        @Test
        @DisplayName("given this node's own endpoint, then it is skipped")
        void givenSelfEndpoint_thenItIsSkipped() {
            final var self = endpoint("127.0.0.1")
                    .copyBuilder()
                    .serviceEndpoint(ClprServiceEndpoint.newBuilder()
                            .ipAddress("127.0.0.1")
                            .port(GRPC_PORT)
                            .build())
                    .build();

            assertThat(subject.selectEndpoint(channel(), List.of(self, PEER_2)).peerId())
                    .isEqualTo(PEER_2_ID);
            assertThat(subject.selectEndpoint(channel(), List.of(self))).isNull();
        }

        @Test
        void absoluteSelfHostnameLeavesSearchRelativePeerEligible() {
            final var self = mock(NodeInfo.class);
            given(networkInfo.selfNodeInfo()).willReturn(self);
            given(self.hapiEndpoints())
                    .willReturn(List.of(ServiceEndpoint.newBuilder()
                            .domainName("Api.Example.")
                            .port(PEER_PORT)
                            .build()));
            final var relative = endpoint("api.example");

            assertThat(subject.selectEndpoint(channel(), List.of(endpoint("API.EXAMPLE."))))
                    .isNull();
            assertThat(requireNonNull(subject.selectEndpoint(channel(), List.of(relative)))
                            .endpoint())
                    .isEqualTo(relative);
        }

        @Test
        void mappedIpv4SelfEndpointIsSkipped() {
            assertThat(subject.selectEndpoint(channel(), List.of(endpoint("::ffff:127.0.0.1"))))
                    .isNull();
        }

        @Test
        void malformedDestinationRetainsItsRetryKey() {
            final var selected = subject.selectEndpoint(channel(), List.of(endpoint("not-an-address")));

            assertThat(selected).isNotNull();
            assertThat(selected.peerId()).isEqualTo("not-an-address:" + PEER_PORT);
        }

        @Test
        @DisplayName("given a peer with an open circuit breaker, then it is skipped")
        void givenOpenCircuitBreaker_thenPeerIsSkipped() {
            openBreaker(PEER_1_ID);

            assertThat(subject.getCircuitBreaker(CHANNEL_ID, PEER_1_ID).state()).isEqualTo(CircuitBreaker.State.OPEN);
            assertThat(subject.selectEndpoint(channel(), List.of(PEER_1, PEER_2))
                            .peerId())
                    .isEqualTo(PEER_2_ID);
        }

        @Test
        @DisplayName("given every peer's circuit breaker is open, then no peer is selected")
        void givenAllCircuitBreakersOpen_thenNoPeerIsSelected() {
            openBreaker(PEER_1_ID);
            openBreaker(PEER_2_ID);

            assertThat(subject.selectEndpoint(channel(), List.of(PEER_1, PEER_2)))
                    .isNull();
        }

        @Test
        @DisplayName("given peer exclusion is disabled, then a peer with an open breaker is still selected")
        void givenPeerExclusionDisabled_thenOpenBreakerPeerIsSelected() {
            given(versionedConfig.getConfigData(ClprConfig.class))
                    .willReturn(ClprConfigBuilder.newBuilder()
                            .enabled(true)
                            .syncPeerExclusionEnabled(false)
                            .build());
            openBreaker(PEER_1_ID);

            assertThat(subject.selectEndpoint(channel(), List.of(PEER_1)).peerId())
                    .isEqualTo(PEER_1_ID);
        }

        @Test
        @DisplayName("given several healthy peers, then one of them is always selected")
        void givenSeveralHealthyPeers_thenOneOfThemIsSelected() {
            final var endpoints = List.of(PEER_1, PEER_2, PEER_3);
            for (int i = 0; i < 20; i++) {
                assertThat(subject.selectEndpoint(channel(), endpoints).peerId())
                        .isIn(PEER_1_ID, PEER_2_ID, PEER_3_ID);
            }
        }

        @Test
        @DisplayName("given peers of different reputations, then higher-reputation peers are selected more often")
        void givenDifferentReputations_thenHigherReputationIsSelectedMoreOften() {
            // Reputation weights — kept below retryMaxAttempts (5) so no circuit breaker opens:
            //   PEER_1: 0 failures → raw score 1.0
            //   PEER_2: 1 failure  → raw score 0.7
            //   PEER_3: 3 failures → raw score 0.1 (clamped at MIN_SCORE)
            // Expected proportions over the totalWeight of 1.8: ≈55.6%, ≈38.9%, ≈5.6%.
            // Default reputationDecaySeconds=300, so decay during the test is negligible.
            subject.getReputation(CHANNEL_ID, PEER_2_ID).recordFailure();
            final var lowRep = subject.getReputation(CHANNEL_ID, PEER_3_ID);
            lowRep.recordFailure();
            lowRep.recordFailure();
            lowRep.recordFailure();

            assertThat(subject.getReputation(CHANNEL_ID, PEER_1_ID).rawScore()).isCloseTo(1.0, offset(0.0001));
            assertThat(subject.getReputation(CHANNEL_ID, PEER_2_ID).rawScore()).isCloseTo(0.7, offset(0.0001));
            assertThat(lowRep.rawScore()).isCloseTo(0.1, offset(0.0001));

            final var endpoints = List.of(PEER_1, PEER_2, PEER_3);
            final int trials = 10_000;
            int highCount = 0;
            int midCount = 0;
            int lowCount = 0;
            for (int i = 0; i < trials; i++) {
                final var selected =
                        subject.selectEndpoint(channel(), endpoints).peerId();
                switch (selected) {
                    case PEER_1_ID -> highCount++;
                    case PEER_2_ID -> midCount++;
                    case PEER_3_ID -> lowCount++;
                    default -> throw new AssertionError("unexpected peer: " + selected);
                }
            }

            // Strict ordering must hold. The expected gaps are wide enough to dwarf the binomial standard
            // deviation at n=10000, so flake risk is minimal.
            assertThat(highCount)
                    .as("high-reputation peer should win more often than mid")
                    .isGreaterThan(midCount);
            assertThat(midCount)
                    .as("mid-reputation peer should win more often than low")
                    .isGreaterThan(lowCount);

            // Sanity-check the proportions land near the analytical expectations (±5%).
            assertThat((double) highCount / trials).isCloseTo(1.0 / 1.8, offset(0.05));
            assertThat((double) midCount / trials).isCloseTo(0.7 / 1.8, offset(0.05));
            assertThat((double) lowCount / trials).isCloseTo(0.1 / 1.8, offset(0.05));
        }
    }

    @Nested
    @DisplayName("per-peer retry delays")
    class RetryDelays {

        @BeforeEach
        void configureRetryDelays() {
            given(versionedConfig.getConfigData(ClprConfig.class))
                    .willReturn(ClprConfigBuilder.newBuilder()
                            .enabled(true)
                            .syncPeerExclusionEnabled(false)
                            .retryInitialDelayMs(1_000)
                            .retryMaxDelayMs(5_000)
                            .build());
        }

        @Test
        void failuresIncreaseDelayToCapAndKeepAllowingFurtherAttempts() {
            // Continue well beyond retryMaxAttempts: a failed endpoint remains eligible after each bounded delay.
            for (final long delayMs : new long[] {1_000, 2_000, 4_000, 5_000, 5_000, 5_000, 5_000, 5_000}) {
                subject.recordFailure(CHANNEL_ID, PEER_1_ID);
                assertThat(subject.selectEndpoint(channel(), List.of(PEER_1))).isNull();

                advanceMillis(delayMs - 1);
                assertThat(subject.selectEndpoint(channel(), List.of(PEER_1))).isNull();

                advanceMillis(1);
                assertThat(subject.selectEndpoint(channel(), List.of(PEER_1)).peerId())
                        .isEqualTo(PEER_1_ID);
            }
        }

        @Test
        void aDelayedPeerDoesNotDelayOtherEndpoints() {
            subject.recordFailure(CHANNEL_ID, PEER_1_ID);

            assertThat(subject.selectEndpoint(channel(), List.of(PEER_1, PEER_2))
                            .peerId())
                    .isEqualTo(PEER_2_ID);
        }

        @Test
        void anotherChannelsFailuresDoNotDelayTheSameAddress() {
            // Another Channel lists the same address with settings that always fail.
            subject.recordFailure(OTHER_CHANNEL_ID, PEER_1_ID);

            assertThat(subject.selectEndpoint(channel(OTHER_CHANNEL_ID), List.of(PEER_1)))
                    .isNull();
            assertThat(subject.selectEndpoint(channel(), List.of(PEER_1)).peerId())
                    .isEqualTo(PEER_1_ID);
        }

        @Test
        void mappedIpv4SpellingsShareRetryDelay() {
            assertAliasesShareRetryDelay(
                    PEER_1_ID, List.of(endpoint("10.0.0.1"), endpoint("::ffff:10.0.0.1"), endpoint("::ffff:a00:1")));
        }

        @Test
        void compressedAndExpandedIpv6SpellingsShareRetryDelay() {
            assertAliasesShareRetryDelay(
                    "2001:db8::1:" + PEER_PORT,
                    List.of(endpoint("2001:db8::1"), endpoint("2001:0DB8:0000:0000:0000:0000:0000:0001")));
        }

        @Test
        void successClearsPendingDelayAndRestartsAtInitialDelay() {
            subject.recordFailure(CHANNEL_ID, PEER_1_ID);
            subject.recordFailure(CHANNEL_ID, PEER_1_ID);
            subject.recordSuccess(CHANNEL_ID, PEER_1_ID);

            assertThat(subject.selectEndpoint(channel(), List.of(PEER_1)).peerId())
                    .isEqualTo(PEER_1_ID);

            subject.recordFailure(CHANNEL_ID, PEER_1_ID);
            advanceMillis(999);
            assertThat(subject.selectEndpoint(channel(), List.of(PEER_1))).isNull();
            advanceMillis(1);
            assertThat(subject.selectEndpoint(channel(), List.of(PEER_1)).peerId())
                    .isEqualTo(PEER_1_ID);
        }

        @Test
        void updatedMaximumDelayCapsTheNextFailure() {
            subject.recordFailure(CHANNEL_ID, PEER_1_ID);
            given(versionedConfig.getConfigData(ClprConfig.class))
                    .willReturn(ClprConfigBuilder.newBuilder()
                            .enabled(true)
                            .syncPeerExclusionEnabled(false)
                            .retryInitialDelayMs(1_000)
                            .retryMaxDelayMs(500)
                            .build());

            subject.recordFailure(CHANNEL_ID, PEER_1_ID);
            advanceMillis(499);
            assertThat(subject.selectEndpoint(channel(), List.of(PEER_1))).isNull();
            advanceMillis(1);
            assertThat(subject.selectEndpoint(channel(), List.of(PEER_1)).peerId())
                    .isEqualTo(PEER_1_ID);
        }

        @Test
        void retryDelayHandlesMonotonicClockWraparound() {
            nanoTime.set(Long.MAX_VALUE - TimeUnit.MILLISECONDS.toNanos(500));
            subject.recordFailure(CHANNEL_ID, PEER_1_ID);

            advanceMillis(999);
            assertThat(subject.selectEndpoint(channel(), List.of(PEER_1))).isNull();
            advanceMillis(1);
            assertThat(subject.selectEndpoint(channel(), List.of(PEER_1)).peerId())
                    .isEqualTo(PEER_1_ID);
        }

        @Test
        void enabledCircuitBreakerStillDefersAttemptsAfterRetryDelay() {
            given(versionedConfig.getConfigData(ClprConfig.class))
                    .willReturn(ClprConfigBuilder.newBuilder()
                            .enabled(true)
                            .syncPeerExclusionEnabled(true)
                            .retryMaxAttempts(1)
                            .retryInitialDelayMs(1_000)
                            .retryMaxDelayMs(5_000)
                            .build());
            subject.recordFailure(CHANNEL_ID, PEER_1_ID);

            advanceMillis(5_000);

            assertThat(subject.getCircuitBreaker(CHANNEL_ID, PEER_1_ID).state()).isEqualTo(CircuitBreaker.State.OPEN);
            assertThat(subject.selectEndpoint(channel(), List.of(PEER_1))).isNull();
        }

        private void advanceMillis(final long millis) {
            nanoTime.addAndGet(TimeUnit.MILLISECONDS.toNanos(millis));
        }

        private void assertAliasesShareRetryDelay(final String peerId, final List<ClprEndpoint> aliases) {
            final var selected = subject.selectEndpoint(channel(), aliases);
            assertThat(selected).isNotNull();
            assertThat(selected.peerId()).isEqualTo(peerId);

            subject.recordFailure(CHANNEL_ID, selected.peerId());

            assertThat(subject.selectEndpoint(channel(), aliases)).isNull();
            for (final var alias : aliases) {
                assertThat(subject.selectEndpoint(channel(), List.of(alias))).isNull();
            }

            advanceMillis(1_000);
            assertThat(subject.selectEndpoint(channel(), aliases).peerId()).isEqualTo(peerId);
        }
    }

    @Nested
    @DisplayName("recording outcomes")
    class RecordingOutcomes {

        @Test
        @DisplayName("given a failure is recorded, then the peer's reputation drops and its breaker counts it")
        void givenFailureRecorded_thenReputationDropsAndBreakerCounts() {
            for (int i = 0; i < FAILURES_TO_OPEN; i++) {
                subject.recordFailure(CHANNEL_ID, PEER_1_ID);
            }

            assertThat(subject.getReputation(CHANNEL_ID, PEER_1_ID).rawScore()).isCloseTo(0.1, offset(0.0001));
            assertThat(subject.getCircuitBreaker(CHANNEL_ID, PEER_1_ID).state()).isEqualTo(CircuitBreaker.State.OPEN);
        }

        @Test
        @DisplayName("given a success is recorded, then the peer's reputation rises and its breaker closes")
        void givenSuccessRecorded_thenReputationRisesAndBreakerCloses() {
            // Degrade both trackers first: reputation saturates at 1.0, so a rise is only visible from below.
            for (int i = 0; i < FAILURES_TO_OPEN; i++) {
                subject.recordFailure(CHANNEL_ID, PEER_1_ID);
            }

            subject.recordSuccess(CHANNEL_ID, PEER_1_ID);

            assertThat(subject.getReputation(CHANNEL_ID, PEER_1_ID).rawScore()).isCloseTo(0.2, offset(0.0001));
            assertThat(subject.getCircuitBreaker(CHANNEL_ID, PEER_1_ID).state()).isEqualTo(CircuitBreaker.State.CLOSED);
        }

        @Test
        @DisplayName("given an outcome for one peer, then other peers are unaffected")
        void givenOutcomeForOnePeer_thenOtherPeersAreUnaffected() {
            subject.recordFailure(CHANNEL_ID, PEER_1_ID);

            assertThat(subject.getReputation(CHANNEL_ID, PEER_2_ID).rawScore()).isCloseTo(1.0, offset(0.0001));
            assertThat(subject.getCircuitBreaker(CHANNEL_ID, PEER_2_ID).state()).isEqualTo(CircuitBreaker.State.CLOSED);
        }
    }

    @Nested
    @DisplayName("isolation between Channels")
    class ChannelIsolation {

        @Test
        @DisplayName("given another Channel opens its breaker for an address, then this Channel still selects it")
        void givenAnotherChannelsOpenBreaker_thenThisChannelStillSelectsTheAddress() {
            for (int i = 0; i < FAILURES_TO_OPEN; i++) {
                subject.recordFailure(OTHER_CHANNEL_ID, PEER_1_ID);
            }
            // Past the retry delay, so only the breaker could exclude the address.
            nanoTime.addAndGet(TimeUnit.HOURS.toNanos(1));

            assertThat(subject.getCircuitBreaker(OTHER_CHANNEL_ID, PEER_1_ID).state())
                    .isEqualTo(CircuitBreaker.State.OPEN);
            assertThat(subject.selectEndpoint(channel(OTHER_CHANNEL_ID), List.of(PEER_1)))
                    .isNull();
            assertThat(subject.getCircuitBreaker(CHANNEL_ID, PEER_1_ID).state()).isEqualTo(CircuitBreaker.State.CLOSED);
            assertThat(subject.selectEndpoint(channel(), List.of(PEER_1)).peerId())
                    .isEqualTo(PEER_1_ID);
        }

        @Test
        @DisplayName("given another Channel's failures for an address, then this Channel's reputation is unchanged")
        void givenAnotherChannelsFailures_thenThisChannelsReputationIsUnchanged() {
            subject.recordFailure(OTHER_CHANNEL_ID, PEER_1_ID);

            assertThat(subject.getReputation(OTHER_CHANNEL_ID, PEER_1_ID).rawScore())
                    .isCloseTo(0.7, offset(0.0001));
            assertThat(subject.getReputation(CHANNEL_ID, PEER_1_ID).rawScore()).isCloseTo(1.0, offset(0.0001));
        }

        @Test
        @DisplayName("given another Channel's success for an address, then this Channel's retry delay remains")
        void givenAnotherChannelsSuccess_thenThisChannelsRetryDelayRemains() {
            subject.recordFailure(CHANNEL_ID, PEER_1_ID);
            subject.recordSuccess(OTHER_CHANNEL_ID, PEER_1_ID);

            assertThat(subject.selectEndpoint(channel(), List.of(PEER_1))).isNull();
        }
    }

    @Nested
    @DisplayName("syncs a peer closes for a close reason")
    class Deferrals {

        @BeforeEach
        void allowTwoDeferrals() {
            givenDeferralAllowance(2);
        }

        @Test
        @DisplayName("given no more than the allowance since the last success, then the peer is left as it was")
        void withinTheAllowance_thenThePeerIsLeftAsItWas() {
            assertThat(subject.recordDeferral(CHANNEL_ID, PEER_1_ID)).isFalse();
            assertThat(subject.recordDeferral(CHANNEL_ID, PEER_1_ID)).isFalse();

            thenUntouched(PEER_1_ID, PEER_1);
        }

        @Test
        @DisplayName("given each one past the allowance, then each counts as a failure")
        void pastTheAllowance_thenEachCountsAsAFailure() {
            subject.recordDeferral(CHANNEL_ID, PEER_1_ID);
            subject.recordDeferral(CHANNEL_ID, PEER_1_ID);

            assertThat(subject.recordDeferral(CHANNEL_ID, PEER_1_ID)).isTrue();
            assertThat(subject.getReputation(CHANNEL_ID, PEER_1_ID).rawScore()).isCloseTo(0.7, offset(0.0001));
            // Like any failure, it holds the peer back for the retry delay...
            assertThat(subject.selectEndpoint(channel(), List.of(PEER_1))).isNull();
            advanceMillis(1_000);
            assertThat(subject.selectEndpoint(channel(), List.of(PEER_1)).peerId())
                    .isEqualTo(PEER_1_ID);

            assertThat(subject.recordDeferral(CHANNEL_ID, PEER_1_ID)).isTrue();
            assertThat(subject.getReputation(CHANNEL_ID, PEER_1_ID).rawScore()).isCloseTo(0.4, offset(0.0001));
            // ...which doubles with the next one.
            advanceMillis(1_999);
            assertThat(subject.selectEndpoint(channel(), List.of(PEER_1))).isNull();
            advanceMillis(1);
            assertThat(subject.selectEndpoint(channel(), List.of(PEER_1)).peerId())
                    .isEqualTo(PEER_1_ID);
        }

        @Test
        @DisplayName("given enough of them past the allowance, then the peer's breaker opens")
        void enoughPastTheAllowance_thenTheBreakerOpens() {
            for (int i = 0; i < 2 + FAILURES_TO_OPEN - 1; i++) {
                subject.recordDeferral(CHANNEL_ID, PEER_1_ID);
            }
            assertThat(subject.getCircuitBreaker(CHANNEL_ID, PEER_1_ID).state()).isEqualTo(CircuitBreaker.State.CLOSED);

            subject.recordDeferral(CHANNEL_ID, PEER_1_ID);

            assertThat(subject.getCircuitBreaker(CHANNEL_ID, PEER_1_ID).state()).isEqualTo(CircuitBreaker.State.OPEN);
        }

        @Test
        @DisplayName("given a successful sync, then the count starts again")
        void aSuccess_thenTheCountStartsAgain() {
            subject.recordDeferral(CHANNEL_ID, PEER_1_ID);
            subject.recordDeferral(CHANNEL_ID, PEER_1_ID);
            subject.recordSuccess(CHANNEL_ID, PEER_1_ID);

            assertThat(subject.recordDeferral(CHANNEL_ID, PEER_1_ID)).isFalse();
            assertThat(subject.recordDeferral(CHANNEL_ID, PEER_1_ID)).isFalse();
            assertThat(subject.recordDeferral(CHANNEL_ID, PEER_1_ID)).isTrue();
        }

        @Test
        @DisplayName("given a failed sync in between, then the count goes on")
        void aFailure_thenTheCountGoesOn() {
            subject.recordDeferral(CHANNEL_ID, PEER_1_ID);
            subject.recordDeferral(CHANNEL_ID, PEER_1_ID);
            subject.recordFailure(CHANNEL_ID, PEER_1_ID);

            assertThat(subject.recordDeferral(CHANNEL_ID, PEER_1_ID)).isTrue();
        }

        @Test
        @DisplayName("given one peer's deferrals, then another peer's count is unaffected")
        void onePeersDeferrals_thenAnotherPeersCountIsUnaffected() {
            subject.recordDeferral(CHANNEL_ID, PEER_1_ID);
            subject.recordDeferral(CHANNEL_ID, PEER_1_ID);
            subject.recordDeferral(CHANNEL_ID, PEER_1_ID);

            assertThat(subject.recordDeferral(CHANNEL_ID, PEER_2_ID)).isFalse();
            assertThat(subject.recordDeferral(CHANNEL_ID, PEER_2_ID)).isFalse();
            thenUntouched(PEER_2_ID, PEER_2);
        }

        @Test
        @DisplayName("given one channel's deferrals, then the same peer's count on another channel is unaffected")
        void oneChannelsDeferrals_thenAnotherChannelsCountIsUnaffected() {
            subject.recordDeferral(CHANNEL_ID, PEER_1_ID);
            subject.recordDeferral(CHANNEL_ID, PEER_1_ID);
            subject.recordDeferral(CHANNEL_ID, PEER_1_ID);

            assertThat(subject.recordDeferral(OTHER_CHANNEL_ID, PEER_1_ID)).isFalse();
            assertThat(subject.recordDeferral(OTHER_CHANNEL_ID, PEER_1_ID)).isFalse();
            assertThat(subject.getReputation(OTHER_CHANNEL_ID, PEER_1_ID).rawScore())
                    .isCloseTo(1.0, offset(0.0001));
            assertThat(subject.getCircuitBreaker(OTHER_CHANNEL_ID, PEER_1_ID).state())
                    .isEqualTo(CircuitBreaker.State.CLOSED);
        }

        @Test
        @DisplayName("given an allowance of zero, then every one counts as a failure")
        void zeroAllowance_thenEveryOneCounts() {
            givenDeferralAllowance(0);

            assertThat(subject.recordDeferral(CHANNEL_ID, PEER_1_ID)).isTrue();
            assertThat(subject.getReputation(CHANNEL_ID, PEER_1_ID).rawScore()).isCloseTo(0.7, offset(0.0001));
        }

        @Test
        @DisplayName("given a lowered allowance, then it applies to the deferrals already counted")
        void aLoweredAllowance_thenItAppliesToTheDeferralsAlreadyCounted() {
            subject.recordDeferral(CHANNEL_ID, PEER_1_ID);
            subject.recordDeferral(CHANNEL_ID, PEER_1_ID);
            givenDeferralAllowance(1);

            assertThat(subject.recordDeferral(CHANNEL_ID, PEER_1_ID)).isTrue();
        }

        @Test
        @DisplayName("given the default configuration, then five are allowed")
        void defaultConfiguration_thenFiveAreAllowed() {
            given(versionedConfig.getConfigData(ClprConfig.class))
                    .willReturn(HederaTestConfigBuilder.createConfig().getConfigData(ClprConfig.class));

            for (int i = 0; i < 5; i++) {
                assertThat(subject.recordDeferral(CHANNEL_ID, PEER_1_ID)).isFalse();
            }
            assertThat(subject.recordDeferral(CHANNEL_ID, PEER_1_ID)).isTrue();
        }

        private void givenDeferralAllowance(final int allowance) {
            lenient()
                    .when(versionedConfig.getConfigData(ClprConfig.class))
                    .thenReturn(ClprConfigBuilder.newBuilder()
                            .enabled(true)
                            .syncPeerExclusionEnabled(false)
                            .syncMaxDeferralsWithoutSuccess(allowance)
                            .build());
        }

        private void thenUntouched(final String peerId, final ClprEndpoint endpoint) {
            assertThat(subject.getReputation(CHANNEL_ID, peerId).rawScore()).isCloseTo(1.0, offset(0.0001));
            assertThat(subject.getCircuitBreaker(CHANNEL_ID, peerId).state()).isEqualTo(CircuitBreaker.State.CLOSED);
            // No retry delay holds it back.
            assertThat(subject.selectEndpoint(channel(), List.of(endpoint)).peerId())
                    .isEqualTo(peerId);
        }

        private void advanceMillis(final long millis) {
            nanoTime.addAndGet(TimeUnit.MILLISECONDS.toNanos(millis));
        }
    }

    private void openBreaker(final String peerId) {
        final var breaker = subject.getCircuitBreaker(CHANNEL_ID, peerId);
        for (int i = 0; i < FAILURES_TO_OPEN; i++) {
            breaker.recordFailure();
        }
    }

    private static ClprChannel channel() {
        return channel(CHANNEL_ID);
    }

    private static ClprChannel channel(final Bytes channelId) {
        return ClprChannel.newBuilder()
                .channelId(channelId)
                .status(ClprChannelStatus.ACTIVE)
                .build();
    }

    private static ClprEndpoint endpoint(final String host) {
        return ClprEndpoint.newBuilder()
                .serviceEndpoint(ClprServiceEndpoint.newBuilder()
                        .ipAddress(host)
                        .port(PEER_PORT)
                        .build())
                .tlsCertificate(Bytes.wrap(new byte[] {1, 2, 3}))
                .build();
    }
}
