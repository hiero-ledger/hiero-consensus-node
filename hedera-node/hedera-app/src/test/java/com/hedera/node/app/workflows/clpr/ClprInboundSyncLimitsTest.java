// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows.clpr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.hedera.node.config.ConfigProvider;
import com.hedera.node.config.VersionedConfigImpl;
import com.hedera.node.config.VersionedConfiguration;
import com.hedera.node.config.testfixtures.HederaTestConfigBuilder;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.List;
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
    @DisplayName("sourceOf")
    class SourceOf {
        @Test
        @DisplayName("an IPv4 caller is limited by its address")
        void ipv4() throws Exception {
            assertThat(ClprInboundSyncLimits.sourceOf(at("203.0.113.7"))).isEqualTo("203.0.113.7");
        }

        @Test
        @DisplayName("an IPv6 caller is limited by its /64, so one host cannot rotate through its addresses")
        void ipv6() throws Exception {
            final var first = ClprInboundSyncLimits.sourceOf(at("2001:db8:1:2:aaaa::1"));
            final var sameSubnet = ClprInboundSyncLimits.sourceOf(at("2001:db8:1:2:bbbb::2"));
            final var otherSubnet = ClprInboundSyncLimits.sourceOf(at("2001:db8:1:3::1"));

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

            assertThat(ClprInboundSyncLimits.sourceOf(new InetSocketAddress(mapped, 50211)))
                    .isEqualTo("203.0.113.7");
            assertThat(ClprInboundSyncLimits.sourceOf(new InetSocketAddress(mappedLoopback, 50211)))
                    .isNull();
        }

        @Test
        @DisplayName("a loopback caller has no source, so per-source limits skip it")
        void loopback() throws Exception {
            assertThat(ClprInboundSyncLimits.sourceOf(at("127.0.0.1"))).isNull();
            assertThat(ClprInboundSyncLimits.sourceOf(at("::1"))).isNull();
        }

        @Test
        @DisplayName("a caller without an IP address shares one source with all such callers")
        void unknown() {
            assertThat(ClprInboundSyncLimits.sourceOf(null)).isEqualTo("unknown");
            assertThat(ClprInboundSyncLimits.sourceOf(InetSocketAddress.createUnresolved("peer.example", 50211)))
                    .isEqualTo("unknown");
            assertThat(ClprInboundSyncLimits.sourceOf(new SocketAddress() {})).isEqualTo("unknown");
        }

        private static InetSocketAddress at(final String address) throws Exception {
            return new InetSocketAddress(InetAddress.getByName(address), 50211);
        }
    }

    @Nested
    @DisplayName("admission")
    class Admission {
        @Test
        @DisplayName("streams beyond the node-wide limit are refused until a permit is closed")
        void nodeLimit() {
            final var subject = limits("clpr.inboundSyncMaxStreams", "2");

            final var first = subject.tryAdmit("192.0.2.1");
            final var second = subject.tryAdmit("192.0.2.2");
            assertThat(first).isNotNull();
            assertThat(second).isNotNull();
            assertThat(subject.tryAdmit("192.0.2.3")).isNull();

            first.close();
            assertThat(subject.tryAdmit("192.0.2.3")).isNotNull();
        }

        @Test
        @DisplayName("a source beyond its stream limit is refused while other sources are admitted")
        void sourceLimit() {
            final var subject = limits("clpr.inboundSyncMaxStreamsPerSource", "1");

            final var first = subject.tryAdmit("192.0.2.1");
            assertThat(first).isNotNull();
            assertThat(subject.tryAdmit("192.0.2.1")).isNull();
            assertThat(subject.tryAdmit("192.0.2.2")).isNotNull();

            first.close();
            assertThat(subject.tryAdmit("192.0.2.1")).isNotNull();
        }

        @Test
        @DisplayName("loopback callers skip the per-source limit but not the node-wide one")
        void loopbackSkipsOnlyThePerSourceLimit() {
            final var subject = limits("clpr.inboundSyncMaxStreams", "3", "clpr.inboundSyncMaxStreamsPerSource", "1");

            assertThat(subject.tryAdmit(null)).isNotNull();
            assertThat(subject.tryAdmit(null)).isNotNull();
            assertThat(subject.tryAdmit(null)).isNotNull();
            assertThat(subject.tryAdmit(null)).isNull();
        }

        @Test
        @DisplayName("closing a permit twice releases its slot once")
        void closeIsIdempotent() {
            final var subject = limits();
            final var permit = subject.tryAdmit("192.0.2.1");
            assertThat(subject.tryAdmit("192.0.2.2")).isNotNull();
            assertThat(subject.openStreams()).isEqualTo(2);

            permit.close();
            permit.close();

            assertThat(subject.openStreams()).isEqualTo(1);
        }

        @Test
        @DisplayName("a node-wide limit of zero turns inbound sync off")
        void zeroTurnsInboundSyncOff() {
            final var subject = limits("clpr.inboundSyncMaxStreams", "0");

            assertThat(subject.tryAdmit("192.0.2.1")).isNull();
            assertThat(subject.tryAdmit(null)).isNull();
        }
    }

    @Nested
    @DisplayName("budgets")
    class Budgets {
        @Test
        @DisplayName("the node-wide budget refills continuously")
        void nodeBudgetRefills() {
            final var permit = admit(limits(
                    "clpr.inboundVerificationsPerSecond", "2",
                    "clpr.inboundVerificationsPerSecondPerChannel", "100",
                    "clpr.inboundVerificationsPerSecondPerSource", "100"));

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
                    "clpr.inboundVerificationsPerSecondPerSource", "100"));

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
        @DisplayName("a charge refused by one budget leaves the others untouched")
        void chargesAreAllOrNothing() {
            final var permit = admit(limits(
                    "clpr.inboundVerificationsPerSecond", "2",
                    "clpr.inboundVerificationsPerSecondPerChannel", "1",
                    "clpr.inboundVerificationsPerSecondPerSource", "100"));

            assertThat(permit.tryStartVerification(CHANNEL_A)).isTrue();
            // Refused by channel A's budget; the node-wide unit it took first is given back...
            assertThat(permit.tryStartVerification(CHANNEL_A)).isFalse();
            // ...so channel B still gets the node's second unit.
            assertThat(permit.tryStartVerification(CHANNEL_B)).isTrue();
            assertThat(permit.tryStartVerification(CHANNEL_C)).isFalse();
        }

        @Test
        @DisplayName("each channel and each source has its own budget")
        void budgetsArePerKey() {
            final var subject = limits(
                    "clpr.inboundVerificationsPerSecond", "100",
                    "clpr.inboundVerificationsPerSecondPerChannel", "1",
                    "clpr.inboundVerificationsPerSecondPerSource", "2");
            final var first = admit(subject, "192.0.2.1");
            final var second = admit(subject, "192.0.2.2");

            assertThat(first.tryStartVerification(CHANNEL_A)).isTrue();
            assertThat(first.tryStartVerification(CHANNEL_B)).isTrue();
            // The source's budget is spent, though channel C's is not.
            assertThat(first.tryStartVerification(CHANNEL_C)).isFalse();
            // Another source on channel C is not affected; on channel A it meets that channel's spent budget.
            assertThat(second.tryStartVerification(CHANNEL_C)).isTrue();
            assertThat(second.tryStartVerification(CHANNEL_A)).isFalse();
        }

        @Test
        @DisplayName("a per-source budget of zero refuses every caller except loopback")
        void zeroSourceBudgetSkipsLoopback() {
            final var subject = limits("clpr.inboundVerificationsPerSecondPerSource", "0");

            assertThat(admit(subject, "192.0.2.1").tryStartVerification(CHANNEL_A))
                    .isFalse();
            assertThat(admit(subject, null).tryStartVerification(CHANNEL_A)).isTrue();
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
        @DisplayName("a changed budget applies to the next charge")
        void configurationChangesApplyAtOnce() {
            final var subject = limits(
                    "clpr.inboundVerificationsPerSecond", "1",
                    "clpr.inboundVerificationsPerSecondPerChannel", "100",
                    "clpr.inboundVerificationsPerSecondPerSource", "100");
            final var permit = admit(subject);
            assertThat(permit.tryStartVerification(CHANNEL_A)).isTrue();
            assertThat(permit.tryStartVerification(CHANNEL_A)).isFalse();

            setConfig(
                    "clpr.inboundVerificationsPerSecond", "3",
                    "clpr.inboundVerificationsPerSecondPerChannel", "100",
                    "clpr.inboundVerificationsPerSecondPerSource", "100");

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
                    "clpr.inboundVerificationsPerSecondPerSource", String.valueOf(Integer.MAX_VALUE)));

            assertThat(permit.tryStartVerification(CHANNEL_A)).isTrue();
        }

        @Test
        @DisplayName("tracking many sources stays bounded and keeps working")
        void manySourcesStayBounded() {
            final var subject = limits(
                    "clpr.inboundSyncMaxStreams", String.valueOf(2 * ClprInboundSyncLimits.MAX_TRACKED_KEYS),
                    "clpr.inboundVerificationsPerSecond", String.valueOf(4 * ClprInboundSyncLimits.MAX_TRACKED_KEYS),
                    "clpr.inboundVerificationsPerSecondPerChannel",
                            String.valueOf(4 * ClprInboundSyncLimits.MAX_TRACKED_KEYS));
            final List<ClprInboundSyncLimits.Permit> permits = new ArrayList<>();
            for (int i = 0; i < 2 * ClprInboundSyncLimits.MAX_TRACKED_KEYS; i++) {
                final var permit = admit(subject, "10.0." + (i / 256) + "." + (i % 256));
                assertThat(permit.tryStartVerification(CHANNEL_A)).isTrue();
                permits.add(permit);
            }
            permits.forEach(ClprInboundSyncLimits.Permit::close);
            assertThat(subject.openStreams()).isZero();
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

    private static ClprInboundSyncLimits.Permit admit(final ClprInboundSyncLimits subject) {
        return admit(subject, "192.0.2.1");
    }

    private static ClprInboundSyncLimits.Permit admit(final ClprInboundSyncLimits subject, final String source) {
        final var permit = subject.tryAdmit(source);
        assertThat(permit).isNotNull();
        return permit;
    }
}
