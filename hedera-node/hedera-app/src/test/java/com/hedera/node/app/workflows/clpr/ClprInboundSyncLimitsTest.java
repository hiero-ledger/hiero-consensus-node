// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows.clpr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.hedera.hapi.node.state.clpr.ClprChannel;
import com.hedera.hapi.node.state.clpr.ClprEndpoint;
import com.hedera.hapi.node.state.clpr.ClprEndpointManifest;
import com.hedera.hapi.node.state.clpr.ClprServiceEndpoint;
import com.hedera.node.app.workflows.clpr.ClprInboundSyncLimits.Admission;
import com.hedera.node.app.workflows.clpr.ClprInboundSyncLimits.Admitted;
import com.hedera.node.app.workflows.clpr.ClprInboundSyncLimits.Permit;
import com.hedera.node.app.workflows.clpr.ClprInboundSyncLimits.Refused;
import com.hedera.node.config.ConfigProvider;
import com.hedera.node.config.VersionedConfigImpl;
import com.hedera.node.config.VersionedConfiguration;
import com.hedera.node.config.testfixtures.HederaTestConfigBuilder;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.metrics.api.Counter;
import com.swirlds.metrics.api.IntegerGauge;
import com.swirlds.metrics.api.Metrics;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.hiero.consensus.fakes.noop.NoOpMetrics;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class ClprInboundSyncLimitsTest {
    private static final Bytes CHANNEL_A = Bytes.fromHex("0a".repeat(32));
    private static final Bytes CHANNEL_B = Bytes.fromHex("0b".repeat(32));
    private static final Bytes CHANNEL_C = Bytes.fromHex("0c".repeat(32));
    private static final long MS = TimeUnit.MILLISECONDS.toNanos(1);

    private final AtomicLong nanos = new AtomicLong(1_000_000L);
    private final AtomicReference<VersionedConfiguration> config = new AtomicReference<>();

    @Nested
    @DisplayName("sourceAddressOf")
    class SourceAddressOf {
        @Test
        @DisplayName("an IPv4 caller is limited by its address")
        void ipv4() throws Exception {
            assertThat(ClprInboundSyncLimits.sourceAddressOf(at("203.0.113.7"))).isEqualTo("203.0.113.7");
        }

        @Test
        @DisplayName("an IPv6 caller is limited by its /64, so one host cannot rotate through its addresses")
        void ipv6() throws Exception {
            final var first = ClprInboundSyncLimits.sourceAddressOf(at("2001:db8:1:2:aaaa::1"));
            final var sameSubnet = ClprInboundSyncLimits.sourceAddressOf(at("2001:db8:1:2:bbbb::2"));
            final var otherSubnet = ClprInboundSyncLimits.sourceAddressOf(at("2001:db8:1:3::1"));

            assertThat(first).isEqualTo("20010db800010002::/64").isEqualTo(sameSubnet);
            assertThat(otherSubnet).isNotEqualTo(first);
        }

        @Test
        @DisplayName("an IPv4-mapped IPv6 caller is limited by its IPv4 address")
        void ipv4Mapped() throws Exception {
            // Built as an Inet6Address, as a transport may report it, rather than converted to IPv4 by InetAddress.
            final var mapped = Inet6Address.getByAddress(
                    null,
                    new byte[] {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 0xff, (byte) 0xff, (byte) 203, 0, 113, 7},
                    -1);
            final var mappedLoopback = Inet6Address.getByAddress(
                    null, new byte[] {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 0xff, (byte) 0xff, 127, 0, 0, 1}, -1);

            assertThat(ClprInboundSyncLimits.sourceAddressOf(new InetSocketAddress(mapped, 50211)))
                    .isEqualTo("203.0.113.7");
            assertThat(ClprInboundSyncLimits.sourceAddressOf(new InetSocketAddress(mappedLoopback, 50211)))
                    .isNull();
        }

        @Test
        @DisplayName("a loopback caller has no source address, so per-source-address limits skip it")
        void loopback() throws Exception {
            assertThat(ClprInboundSyncLimits.sourceAddressOf(at("127.0.0.1"))).isNull();
            assertThat(ClprInboundSyncLimits.sourceAddressOf(at("127.0.0.2"))).isNull();
            assertThat(ClprInboundSyncLimits.sourceAddressOf(at("::1"))).isNull();
        }

        @Test
        @DisplayName("a caller without an IP address shares one source address with all such callers")
        void unknown() {
            assertThat(ClprInboundSyncLimits.sourceAddressOf(null))
                    .isEqualTo(ClprInboundSyncLimits.UNKNOWN_SOURCE_ADDRESS);
            assertThat(ClprInboundSyncLimits.sourceAddressOf(InetSocketAddress.createUnresolved("peer.example", 50211)))
                    .isEqualTo(ClprInboundSyncLimits.UNKNOWN_SOURCE_ADDRESS);
            assertThat(ClprInboundSyncLimits.sourceAddressOf(new SocketAddress() {}))
                    .isEqualTo(ClprInboundSyncLimits.UNKNOWN_SOURCE_ADDRESS);
        }

        private static InetSocketAddress at(final String address) throws Exception {
            return new InetSocketAddress(InetAddress.getByName(address), 50211);
        }
    }

    @Nested
    @DisplayName("stream admission")
    class StreamAdmission {
        @Test
        @DisplayName("streams beyond the node-wide limit are refused as busy until a permit is closed")
        void nodeLimit() {
            final var subject = limits("clpr.inboundSyncMaxStreams", "2");

            final var first = admitted(subject.tryAdmit("192.0.2.1"));
            admitted(subject.tryAdmit("192.0.2.2"));
            assertThat(refusal(subject.tryAdmit("192.0.2.3"))).isEqualTo(ClprSyncCloseReason.BUSY);

            first.close();
            admitted(subject.tryAdmit("192.0.2.3"));
        }

        @Test
        @DisplayName("a source address beyond its stream limit is refused while other source addresses are admitted")
        void sourceAddressLimit() {
            final var subject = limits("clpr.inboundSyncMaxStreamsPerSourceAddress", "1");

            final var first = admitted(subject.tryAdmit("192.0.2.1"));
            assertThat(first.sourceAddress()).isEqualTo("192.0.2.1");
            assertThat(refusal(subject.tryAdmit("192.0.2.1"))).isEqualTo(ClprSyncCloseReason.SOURCE_ADDRESS_BUSY);
            admitted(subject.tryAdmit("192.0.2.2"));
            assertThat(subject.openStreams("192.0.2.1")).isEqualTo(1);

            first.close();
            assertThat(subject.openStreams("192.0.2.1")).isZero();
            admitted(subject.tryAdmit("192.0.2.1"));
        }

        @Test
        @DisplayName("a full node-wide limit is reported even when the source address is also at its limit")
        void nodeLimitIsReportedFirst() {
            final var subject =
                    limits("clpr.inboundSyncMaxStreams", "1", "clpr.inboundSyncMaxStreamsPerSourceAddress", "1");
            admitted(subject.tryAdmit("192.0.2.1"));

            assertThat(refusal(subject.tryAdmit("192.0.2.1"))).isEqualTo(ClprSyncCloseReason.BUSY);
        }

        @Test
        @DisplayName("loopback callers skip the per-source-address limit but not the node-wide one")
        void loopbackSkipsOnlyThePerSourceAddressLimit() {
            final var subject =
                    limits("clpr.inboundSyncMaxStreams", "3", "clpr.inboundSyncMaxStreamsPerSourceAddress", "1");

            assertThat(admitted(subject.tryAdmit(null)).sourceAddress()).isNull();
            admitted(subject.tryAdmit(null));
            admitted(subject.tryAdmit(null));
            assertThat(refusal(subject.tryAdmit(null))).isEqualTo(ClprSyncCloseReason.BUSY);
        }

        @Test
        @DisplayName("a per-source-address limit of zero refuses every caller except loopback")
        void zeroSourceAddressLimitSkipsLoopback() {
            final var subject = limits("clpr.inboundSyncMaxStreamsPerSourceAddress", "0");

            assertThat(refusal(subject.tryAdmit("192.0.2.1"))).isEqualTo(ClprSyncCloseReason.SOURCE_ADDRESS_BUSY);
            admitted(subject.tryAdmit(null));
        }

        @Test
        @DisplayName("closing a permit twice releases its slot once")
        void closeIsIdempotent() {
            final var subject = limits();
            final var permit = admitted(subject.tryAdmit("192.0.2.1"));
            admitted(subject.tryAdmit("192.0.2.1"));
            assertThat(subject.openStreams()).isEqualTo(2);
            assertThat(subject.openStreams("192.0.2.1")).isEqualTo(2);

            permit.close();
            permit.close();

            assertThat(subject.openStreams()).isEqualTo(1);
            assertThat(subject.openStreams("192.0.2.1")).isEqualTo(1);
        }

        @Test
        @DisplayName("a source address is tracked only while it has streams admitted")
        void aSourceAddressIsTrackedOnlyWhileItHasStreams() {
            final var subject = limits();
            final var first = admit(subject, "192.0.2.1");
            final var second = admit(subject, "192.0.2.1");
            admit(subject, "192.0.2.2").close();
            admit(subject, null).close();
            assertThat(subject.sourceAddressesWithOpenStreams()).isEqualTo(1);

            first.close();
            assertThat(subject.sourceAddressesWithOpenStreams()).isEqualTo(1);

            second.close();
            assertThat(subject.sourceAddressesWithOpenStreams()).isZero();
        }

        @Test
        @DisplayName("a node-wide limit of zero turns inbound sync off")
        void zeroTurnsInboundSyncOff() {
            final var subject = limits("clpr.inboundSyncMaxStreams", "0");

            assertThat(refusal(subject.tryAdmit("192.0.2.1"))).isEqualTo(ClprSyncCloseReason.BUSY);
            assertThat(refusal(subject.tryAdmit(null))).isEqualTo(ClprSyncCloseReason.BUSY);
            assertThat(subject.openStreams()).isZero();
        }

        @Test
        @DisplayName("a changed limit applies to the next admission, and admitted streams keep their slots")
        void configurationChangesApplyAtOnce() {
            final var subject = limits("clpr.inboundSyncMaxStreams", "2");
            final var first = admitted(subject.tryAdmit("192.0.2.1"));
            final var second = admitted(subject.tryAdmit("192.0.2.2"));

            setConfig("clpr.inboundSyncMaxStreams", "1");
            assertThat(refusal(subject.tryAdmit("192.0.2.3"))).isEqualTo(ClprSyncCloseReason.BUSY);
            assertThat(subject.openStreams()).isEqualTo(2);

            first.close();
            assertThat(refusal(subject.tryAdmit("192.0.2.3"))).isEqualTo(ClprSyncCloseReason.BUSY);
            second.close();
            admitted(subject.tryAdmit("192.0.2.3"));

            setConfig("clpr.inboundSyncMaxStreams", "3");
            admitted(subject.tryAdmit("192.0.2.4"));
        }
    }

    @Nested
    @DisplayName("work budgets")
    class WorkBudgets {
        @Test
        @DisplayName("the node-wide budget refills continuously")
        void nodeBudgetRefills() {
            final var permit = admit(limits(
                    "clpr.inboundVerificationsPerSecond", "2",
                    "clpr.inboundVerificationsPerSecondPerChannel", "100",
                    "clpr.inboundVerificationsPerSecondPerSourceAddress", "100"));

            assertThat(permit.tryStartVerification(CHANNEL_A)).isTrue();
            assertThat(permit.tryStartVerification(CHANNEL_A)).isTrue();
            assertThat(permit.tryStartVerification(CHANNEL_A)).isFalse();

            nanos.addAndGet(500 * MS);
            assertThat(permit.tryStartVerification(CHANNEL_A)).isTrue();
            assertThat(permit.tryStartVerification(CHANNEL_A)).isFalse();
        }

        @Test
        @DisplayName("calls more frequent than one unit's refill still see the budget refill at its configured rate")
        void frequentCallsDoNotStopTheRefill() {
            final var permit = admit(limits(
                    "clpr.inboundVerificationsPerSecond", "4",
                    "clpr.inboundVerificationsPerSecondPerChannel", "100",
                    "clpr.inboundVerificationsPerSecondPerSourceAddress", "100"));

            // A caller retrying every 100 ms, faster than the 250 ms a unit takes to refill, for ten seconds.
            int allowed = 0;
            for (int i = 0; i < 100; i++) {
                if (permit.tryStartVerification(CHANNEL_A)) {
                    allowed++;
                }
                nanos.addAndGet(100 * MS);
            }

            // One second of burst, then four a second.
            assertThat(allowed).isBetween(40, 44);
        }

        @Test
        @DisplayName("a charge the channel's budget refuses gives the node's unit back")
        void channelRefusalGivesBackTheNodeUnit() {
            final var permit = admit(limits(
                    "clpr.inboundVerificationsPerSecond", "2",
                    "clpr.inboundVerificationsPerSecondPerChannel", "1",
                    "clpr.inboundVerificationsPerSecondPerSourceAddress", "100"));

            assertThat(permit.tryStartVerification(CHANNEL_A)).isTrue();
            // Refused by channel A's budget; the node-wide unit it took first is given back...
            assertThat(permit.tryStartVerification(CHANNEL_A)).isFalse();
            // ...so channel B still gets the node's second unit.
            assertThat(permit.tryStartVerification(CHANNEL_B)).isTrue();
            assertThat(permit.tryStartVerification(CHANNEL_C)).isFalse();
        }

        @Test
        @DisplayName("a charge the source address's budget refuses gives the node's and the channel's units back")
        void sourceAddressRefusalGivesBackTheOtherUnits() {
            final var subject = limits(
                    "clpr.inboundVerificationsPerSecond", "2",
                    "clpr.inboundVerificationsPerSecondPerChannel", "2",
                    "clpr.inboundVerificationsPerSecondPerSourceAddress", "1");
            final var first = admit(subject, "192.0.2.1");
            final var second = admit(subject, "192.0.2.2");
            final var third = admit(subject, "192.0.2.3");

            assertThat(first.tryStartVerification(CHANNEL_A)).isTrue();
            // Refused by the first source address's budget after the node and channel A each gave a unit...
            assertThat(first.tryStartVerification(CHANNEL_A)).isFalse();
            // ...which both took back, so another source address gets the second unit of each.
            assertThat(second.tryStartVerification(CHANNEL_A)).isTrue();
            assertThat(third.tryStartVerification(CHANNEL_A)).isFalse();
        }

        @Test
        @DisplayName("each channel and each source address has its own budget")
        void budgetsArePerKey() {
            final var subject = limits(
                    "clpr.inboundVerificationsPerSecond", "100",
                    "clpr.inboundVerificationsPerSecondPerChannel", "1",
                    "clpr.inboundVerificationsPerSecondPerSourceAddress", "2");
            final var first = admit(subject, "192.0.2.1");
            final var second = admit(subject, "192.0.2.2");

            assertThat(first.tryStartVerification(CHANNEL_A)).isTrue();
            assertThat(first.tryStartVerification(CHANNEL_B)).isTrue();
            // The source address's budget is spent, though channel C's is not.
            assertThat(first.tryStartVerification(CHANNEL_C)).isFalse();
            // Another source address on channel C is not affected; on channel A it meets that channel's spent budget.
            assertThat(second.tryStartVerification(CHANNEL_C)).isTrue();
            assertThat(second.tryStartVerification(CHANNEL_A)).isFalse();
        }

        @Test
        @DisplayName("streams from one source address share its budget")
        void streamsShareTheirSourceAddressBudget() {
            final var subject = limits(
                    "clpr.inboundVerificationsPerSecond", "100",
                    "clpr.inboundVerificationsPerSecondPerChannel", "100",
                    "clpr.inboundVerificationsPerSecondPerSourceAddress", "1");
            final var first = admit(subject, "192.0.2.1");
            final var second = admit(subject, "192.0.2.1");

            assertThat(first.tryStartVerification(CHANNEL_A)).isTrue();
            assertThat(second.tryStartVerification(CHANNEL_B)).isFalse();
        }

        @Test
        @DisplayName("loopback callers skip the per-source-address budget but not the node's or the channel's")
        void loopbackSkipsOnlyTheSourceAddressBudget() {
            final var subject = limits(
                    "clpr.inboundVerificationsPerSecond", "100",
                    "clpr.inboundVerificationsPerSecondPerChannel", "1",
                    "clpr.inboundVerificationsPerSecondPerSourceAddress", "0");
            final var loopback = admit(subject, null);

            assertThat(admit(subject, "192.0.2.1").tryStartVerification(CHANNEL_B))
                    .isFalse();
            assertThat(loopback.tryStartVerification(CHANNEL_A)).isTrue();
            assertThat(loopback.tryStartVerification(CHANNEL_A)).isFalse();
        }

        @Test
        @DisplayName("verification and bundle builds draw on separate budgets")
        void verificationAndBuildBudgetsAreSeparate() {
            final var permit = admit(limits(
                    "clpr.inboundVerificationsPerSecond", "1",
                    "clpr.inboundBundleBuildsPerSecond", "1"));

            assertThat(permit.tryStartVerification(CHANNEL_A)).isTrue();
            assertThat(permit.tryStartBundleBuild(CHANNEL_A)).isTrue();
            assertThat(permit.tryStartVerification(CHANNEL_A)).isFalse();
            assertThat(permit.tryStartBundleBuild(CHANNEL_A)).isFalse();
        }

        @Test
        @DisplayName("bundle builds read their own per-channel and per-source-address budgets")
        void buildBudgetsArePerKey() {
            final var subject = limits(
                    "clpr.inboundBundleBuildsPerSecond", "100",
                    "clpr.inboundBundleBuildsPerSecondPerChannel", "1",
                    "clpr.inboundBundleBuildsPerSecondPerSourceAddress", "2");
            final var first = admit(subject, "192.0.2.1");

            assertThat(first.tryStartBundleBuild(CHANNEL_A)).isTrue();
            assertThat(first.tryStartBundleBuild(CHANNEL_A)).isFalse();
            assertThat(first.tryStartBundleBuild(CHANNEL_B)).isTrue();
            assertThat(first.tryStartBundleBuild(CHANNEL_C)).isFalse();
            assertThat(admit(subject, "192.0.2.2").tryStartBundleBuild(CHANNEL_C))
                    .isTrue();
        }

        @Test
        @DisplayName("a changed budget applies to the next charge")
        void configurationChangesApplyAtOnce() {
            final var subject = limits(
                    "clpr.inboundVerificationsPerSecond", "1",
                    "clpr.inboundVerificationsPerSecondPerChannel", "100",
                    "clpr.inboundVerificationsPerSecondPerSourceAddress", "100");
            final var permit = admit(subject);
            assertThat(permit.tryStartVerification(CHANNEL_A)).isTrue();
            assertThat(permit.tryStartVerification(CHANNEL_A)).isFalse();

            setConfig(
                    "clpr.inboundVerificationsPerSecond", "3",
                    "clpr.inboundVerificationsPerSecondPerChannel", "100",
                    "clpr.inboundVerificationsPerSecondPerSourceAddress", "100");

            assertThat(permit.tryStartVerification(CHANNEL_A)).isTrue();
        }

        @Test
        @DisplayName("a clock that steps back does not break the budgets")
        void clockSteppingBackIsTolerated() {
            final var permit = admit(limits());
            assertThat(permit.tryStartVerification(CHANNEL_A)).isTrue();

            nanos.addAndGet(-1_000 * MS);

            assertThatCode(() -> permit.tryStartVerification(CHANNEL_A)).doesNotThrowAnyException();
        }

        @Test
        @DisplayName("a configured rate beyond what a bucket can hold is treated as the largest one")
        void hugeRatesAreClamped() {
            final var permit = admit(limits(
                    "clpr.inboundVerificationsPerSecond", String.valueOf(Integer.MAX_VALUE),
                    "clpr.inboundVerificationsPerSecondPerChannel", String.valueOf(Integer.MAX_VALUE),
                    "clpr.inboundVerificationsPerSecondPerSourceAddress", String.valueOf(Integer.MAX_VALUE)));

            assertThat(permit.tryStartVerification(CHANNEL_A)).isTrue();
        }

        @Test
        @DisplayName("tracking many source addresses stays bounded and keeps working")
        void manySourceAddressesStayBounded() {
            final var subject = limits(
                    "clpr.inboundSyncMaxStreams", String.valueOf(2 * ClprInboundSyncLimits.MAX_TRACKED_KEYS),
                    "clpr.inboundVerificationsPerSecond", String.valueOf(4 * ClprInboundSyncLimits.MAX_TRACKED_KEYS),
                    "clpr.inboundVerificationsPerSecondPerChannel",
                            String.valueOf(4 * ClprInboundSyncLimits.MAX_TRACKED_KEYS));
            final List<Permit> permits = new ArrayList<>();
            for (int i = 0; i < 2 * ClprInboundSyncLimits.MAX_TRACKED_KEYS; i++) {
                final var permit = admit(subject, "10.0." + (i / 256) + "." + (i % 256));
                assertThat(permit.tryStartVerification(CHANNEL_A)).isTrue();
                permits.add(permit);
            }
            permits.forEach(Permit::close);
            assertThat(subject.openStreams()).isZero();
        }

        @Test
        @DisplayName("past the tracked source addresses, the least recently used one is dropped, which only gives it a "
                + "fresh budget")
        void theLeastRecentlyUsedSourceAddressIsDroppedFirst() {
            final int max = ClprInboundSyncLimits.MAX_TRACKED_KEYS;
            final var subject = limits(
                    "clpr.inboundSyncMaxStreams", String.valueOf(2 * max),
                    "clpr.inboundVerificationsPerSecond", String.valueOf(4 * max),
                    "clpr.inboundVerificationsPerSecondPerChannel", String.valueOf(4 * max),
                    "clpr.inboundVerificationsPerSecondPerSourceAddress", "1");
            final var first = admit(subject, sourceAddress(0));
            final var second = admit(subject, sourceAddress(1));
            assertThat(first.tryStartVerification(CHANNEL_A)).isTrue();
            assertThat(second.tryStartVerification(CHANNEL_A)).isTrue();
            // Track as many source addresses as are kept, then use the first again: the second is now the least
            // recently used. The clock stands still, so no budget refills.
            for (int i = 2; i < max; i++) {
                assertThat(admit(subject, sourceAddress(i)).tryStartVerification(CHANNEL_A))
                        .isTrue();
            }
            assertThat(first.tryStartVerification(CHANNEL_A)).isFalse();

            assertThat(admit(subject, sourceAddress(max)).tryStartVerification(CHANNEL_A))
                    .isTrue();

            assertThat(second.tryStartVerification(CHANNEL_A)).isTrue();
            assertThat(first.tryStartVerification(CHANNEL_A)).isFalse();
        }

        private static String sourceAddress(final int i) {
            return "10.1." + (i / 256) + "." + (i % 256);
        }
    }

    @Nested
    @DisplayName("listed peers and failing callers")
    class ListedPeersAndFailingCallers {
        private static final String PEER = "203.0.113.7";
        private static final String STRANGER = "192.0.2.9";

        @Test
        @DisplayName("a caller is listed when the channel's manifest has its numeric address, or it is on loopback")
        void listing() {
            final var channel = channelListing(PEER, "2001:db8:1:2::10", "peer.example");

            assertThat(ClprInboundSyncLimits.isListedPeer(PEER, channel)).isTrue();
            // An IPv6 caller is matched by its /64, as its budgets are.
            assertThat(ClprInboundSyncLimits.isListedPeer("20010db800010002::/64", channel))
                    .isTrue();
            assertThat(ClprInboundSyncLimits.isListedPeer(null, channel)).isTrue();
            assertThat(ClprInboundSyncLimits.isListedPeer(STRANGER, channel)).isFalse();
            assertThat(ClprInboundSyncLimits.isListedPeer(ClprInboundSyncLimits.UNKNOWN_SOURCE_ADDRESS, channel))
                    .isFalse();
            // A DNS name is not resolved, and a channel without a manifest lists no one.
            assertThat(ClprInboundSyncLimits.isListedPeer(PEER, channelListing("peer.example")))
                    .isFalse();
            assertThat(ClprInboundSyncLimits.isListedPeer(
                            PEER, ClprChannel.newBuilder().channelId(CHANNEL_A).build()))
                    .isFalse();
        }

        @Test
        @DisplayName("while one address sends failing bundles, a listed peer's bundle is still verified")
        void listedPeerIsVerifiedWhileAnotherAddressFails() {
            final var subject = limits(
                    "clpr.inboundVerificationsPerSecond", "2",
                    "clpr.inboundVerificationsPerSecondPerChannel", "2",
                    "clpr.inboundVerificationsPerSecondPerSourceAddress", "2",
                    "clpr.inboundVerificationsReservedPerSecond", "1",
                    "clpr.inboundVerificationsReservedPerSecondPerChannel", "1",
                    "clpr.inboundVerificationFailureBackoff", "1s",
                    "clpr.inboundVerificationFailureMaxBackoff", "60s");
            final var channel = channelListing(PEER);
            final var stranger = admit(subject, STRANGER);
            final var peer = admit(subject, PEER);

            // The stranger spends every shared verification on bundles that fail...
            assertThat(stranger.tryStartVerification(channel)).isTrue();
            assertThat(stranger.tryStartVerification(channel)).isTrue();
            stranger.recordVerificationFailure();
            stranger.recordVerificationFailure();
            // ...yet the listed peer's bundle is verified from the share set aside for it.
            assertThat(peer.tryStartVerification(channel)).isTrue();
            peer.recordVerificationSuccess();

            // Once the shared budgets refill, the stranger still waits after its failures, so the peer gets them.
            nanos.addAndGet(600 * MS);
            assertThat(stranger.tryStartVerification(channel)).isFalse();
            assertThat(peer.tryStartVerification(channel)).isTrue();
        }

        @Test
        @DisplayName("a caller that is not listed cannot use the share set aside for listed peers")
        void strangersCannotUseTheReservedShare() {
            final var subject = limits(
                    "clpr.inboundVerificationsPerSecond", "1",
                    "clpr.inboundVerificationsPerSecondPerChannel", "100",
                    "clpr.inboundVerificationsPerSecondPerSourceAddress", "100",
                    "clpr.inboundVerificationsReservedPerSecond", "5",
                    "clpr.inboundVerificationsReservedPerSecondPerChannel", "5");
            final var channel = channelListing(PEER);
            final var stranger = admit(subject, STRANGER);
            final var peer = admit(subject, PEER);

            assertThat(stranger.tryStartVerification(channel)).isTrue();
            assertThat(stranger.tryStartVerification(channel)).isFalse();
            for (int i = 0; i < 5; i++) {
                assertThat(peer.tryStartVerification(channel)).isTrue();
            }
            // With its share spent, the peer falls back to the shared budget, which the stranger spent.
            assertThat(peer.tryStartVerification(channel)).isFalse();
            // The channel-blind charge never uses the reserved share.
            nanos.addAndGet(1_000 * MS);
            assertThat(peer.tryStartVerification(CHANNEL_A)).isTrue();
            assertThat(peer.tryStartVerification(CHANNEL_A)).isFalse();
        }

        @Test
        @DisplayName("each failure doubles a caller's wait up to the maximum, and a bundle that verifies ends it")
        void failingCallersBackOff() {
            final var subject = limits(
                    "clpr.inboundVerificationsPerSecond", "100",
                    "clpr.inboundVerificationsPerSecondPerChannel", "100",
                    "clpr.inboundVerificationsPerSecondPerSourceAddress", "100",
                    "clpr.inboundVerificationFailureBackoff", "1s",
                    "clpr.inboundVerificationFailureMaxBackoff", "3s");
            final var stranger = admit(subject, STRANGER);
            final var other = admit(subject, "192.0.2.10");

            assertThat(stranger.tryStartVerification(CHANNEL_A)).isTrue();
            stranger.recordVerificationFailure();
            // Other source addresses are not held back.
            assertThat(other.tryStartVerification(CHANNEL_A)).isTrue();
            nanos.addAndGet(999 * MS);
            assertThat(stranger.tryStartVerification(CHANNEL_A)).isFalse();
            nanos.addAndGet(MS);
            assertThat(stranger.tryStartVerification(CHANNEL_A)).isTrue();

            stranger.recordVerificationFailure();
            nanos.addAndGet(1_999 * MS);
            assertThat(stranger.tryStartVerification(CHANNEL_A)).isFalse();
            nanos.addAndGet(MS);
            assertThat(stranger.tryStartVerification(CHANNEL_A)).isTrue();

            // The third failure would wait 4 s; the maximum is 3 s.
            stranger.recordVerificationFailure();
            nanos.addAndGet(3_000 * MS);
            assertThat(stranger.tryStartVerification(CHANNEL_A)).isTrue();

            stranger.recordVerificationFailure();
            stranger.recordVerificationSuccess();
            assertThat(stranger.tryStartVerification(CHANNEL_A)).isTrue();
        }

        @Test
        @DisplayName("a zero backoff never holds a caller back, and loopback callers are never held back")
        void backoffCanBeTurnedOff() {
            final var subject = limits(
                    "clpr.inboundVerificationsPerSecond", "100",
                    "clpr.inboundVerificationsPerSecondPerChannel", "100",
                    "clpr.inboundVerificationsPerSecondPerSourceAddress", "100",
                    "clpr.inboundVerificationFailureBackoff", "0s");
            final var stranger = admit(subject, STRANGER);
            final var loopback = admit(subject, null);

            stranger.recordVerificationFailure();
            loopback.recordVerificationFailure();

            assertThat(stranger.tryStartVerification(CHANNEL_A)).isTrue();
            assertThat(loopback.tryStartVerification(CHANNEL_A)).isTrue();
        }

        @Test
        @DisplayName("the wait doubles from the base up to the maximum, and is never longer than the maximum")
        void backoffNanos() {
            final var base = Duration.ofSeconds(1);
            final var max = Duration.ofSeconds(60);

            assertThat(ClprInboundSyncLimits.backoffNanos(base, max, 1))
                    .isEqualTo(Duration.ofSeconds(1).toNanos());
            assertThat(ClprInboundSyncLimits.backoffNanos(base, max, 2))
                    .isEqualTo(Duration.ofSeconds(2).toNanos());
            assertThat(ClprInboundSyncLimits.backoffNanos(base, max, 6))
                    .isEqualTo(Duration.ofSeconds(32).toNanos());
            assertThat(ClprInboundSyncLimits.backoffNanos(base, max, 7)).isEqualTo(max.toNanos());
            assertThat(ClprInboundSyncLimits.backoffNanos(base, max, Integer.MAX_VALUE - 1))
                    .isEqualTo(max.toNanos());
            assertThat(ClprInboundSyncLimits.backoffNanos(Duration.ofSeconds(90), max, 1))
                    .isEqualTo(max.toNanos());
            assertThat(ClprInboundSyncLimits.backoffNanos(base, Duration.ofDays(365L * 1000), Integer.MAX_VALUE - 1))
                    .isLessThan(Long.MAX_VALUE / 2);
        }
    }

    @Nested
    @DisplayName("metrics")
    class Reporting {
        private final Map<String, Counter> counters = new HashMap<>();
        private final IntegerGauge open = mock(IntegerGauge.class);

        @Test
        @DisplayName("the open-streams gauge follows admissions and releases, and each refusal is counted by its limit")
        void reportsAdmissions() {
            final var subject = metered(
                    "clpr.inboundSyncMaxStreams", "2",
                    "clpr.inboundSyncMaxStreamsPerSourceAddress", "1");

            final var permit = admitted(subject.tryAdmit("192.0.2.1"));
            refusal(subject.tryAdmit("192.0.2.1"));
            admitted(subject.tryAdmit("192.0.2.2")).close();
            admitted(subject.tryAdmit("192.0.2.3"));
            refusal(subject.tryAdmit("192.0.2.4"));
            refusal(subject.tryAdmit("192.0.2.4"));
            permit.close();

            final var order = inOrder(open);
            order.verify(open).set(1);
            order.verify(open).set(2);
            order.verify(open).set(1);
            order.verify(open).set(2);
            order.verify(open).set(1);
            verify(counter("inboundSyncStreamsRejectedPerSourceAddress")).increment();
            verify(counter("inboundSyncStreamsRejected"), times(2)).increment();
        }

        @Test
        @DisplayName("each charge of a budget is counted as started or denied")
        void reportsCharges() {
            final var permit = admitted(metered(
                            "clpr.inboundVerificationsPerSecond", "1",
                            "clpr.inboundBundleBuildsPerSecond", "2")
                    .tryAdmit("192.0.2.1"));

            permit.tryStartVerification(CHANNEL_A);
            permit.tryStartVerification(CHANNEL_B);
            permit.tryStartBundleBuild(CHANNEL_A);

            verify(counter("inboundVerifications")).increment();
            verify(counter("inboundVerificationsDenied")).increment();
            verify(counter("inboundBundleBuilds")).increment();
            verify(counter("inboundBundleBuildsDenied"), never()).increment();
        }

        @Test
        @DisplayName("charges to the listed peers' share, failures, and refusals while a caller waits are counted")
        void reportsListedPeersAndFailures() {
            final var subject = metered(
                    "clpr.inboundVerificationsPerSecond", "100",
                    "clpr.inboundVerificationsReservedPerSecond", "1",
                    "clpr.inboundVerificationsReservedPerSecondPerChannel", "1");
            final var channel = channelListing("203.0.113.7");
            final var peer = admitted(subject.tryAdmit("203.0.113.7"));
            final var stranger = admitted(subject.tryAdmit("192.0.2.9"));

            peer.tryStartVerification(channel);
            stranger.tryStartVerification(channel);
            stranger.recordVerificationFailure();
            stranger.tryStartVerification(channel);

            verify(counter("inboundVerifications"), times(2)).increment();
            verify(counter("inboundVerificationsReserved")).increment();
            verify(counter("inboundVerificationFailures")).increment();
            verify(counter("inboundVerificationsDenied")).increment();
            verify(counter("inboundVerificationsDeniedAfterFailures")).increment();
        }

        private ClprInboundSyncLimits metered(final String... keysAndValues) {
            final var metrics = mock(Metrics.class);
            given(metrics.getOrCreate(any(IntegerGauge.Config.class))).willReturn(open);
            given(metrics.getOrCreate(any(Counter.Config.class)))
                    .willAnswer(invocation -> counters.computeIfAbsent(
                            invocation.<Counter.Config>getArgument(0).getName(), name -> mock(Counter.class)));
            setConfig(keysAndValues);
            final ConfigProvider configProvider = config::get;
            return new ClprInboundSyncLimits(configProvider, metrics, nanos::get);
        }

        private Counter counter(final String name) {
            assertThat(counters).containsKey(name);
            return counters.get(name);
        }
    }

    private ClprInboundSyncLimits limits(final String... keysAndValues) {
        setConfig(keysAndValues);
        final ConfigProvider configProvider = config::get;
        return new ClprInboundSyncLimits(configProvider, new NoOpMetrics(), nanos::get);
    }

    private void setConfig(final String... keysAndValues) {
        var builder = HederaTestConfigBuilder.create();
        for (int i = 0; i < keysAndValues.length; i += 2) {
            builder = builder.withValue(keysAndValues[i], keysAndValues[i + 1]);
        }
        config.set(new VersionedConfigImpl(builder.getOrCreateConfig(), 1));
    }

    private static ClprChannel channelListing(final String... addresses) {
        return ClprChannel.newBuilder()
                .channelId(CHANNEL_A)
                .endpointManifest(ClprEndpointManifest.newBuilder()
                        .version(1)
                        .endpoints(Arrays.stream(addresses)
                                .map(address -> ClprEndpoint.newBuilder()
                                        .serviceEndpoint(ClprServiceEndpoint.newBuilder()
                                                .ipAddress(address)
                                                .port(50211))
                                        .build())
                                .toList()))
                .build();
    }

    private static Permit admit(final ClprInboundSyncLimits subject) {
        return admit(subject, "192.0.2.1");
    }

    private static Permit admit(final ClprInboundSyncLimits subject, @Nullable final String sourceAddress) {
        return admitted(subject.tryAdmit(sourceAddress));
    }

    private static Permit admitted(final Admission admission) {
        assertThat(admission).isInstanceOf(Admitted.class);
        return ((Admitted) admission).permit();
    }

    private static ClprSyncCloseReason refusal(final Admission admission) {
        assertThat(admission).isInstanceOf(Refused.class);
        return ((Refused) admission).reason();
    }
}
