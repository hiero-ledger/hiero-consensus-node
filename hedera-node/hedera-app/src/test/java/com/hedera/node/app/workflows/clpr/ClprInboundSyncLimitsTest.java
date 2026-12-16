// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows.clpr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.hedera.node.config.ConfigProvider;
import com.hedera.node.config.VersionedConfigImpl;
import com.hedera.node.config.VersionedConfiguration;
import com.hedera.node.config.testfixtures.HederaTestConfigBuilder;
import com.swirlds.metrics.api.Counter;
import com.swirlds.metrics.api.IntegerGauge;
import com.swirlds.metrics.api.Metrics;
import java.util.concurrent.atomic.AtomicReference;
import org.hiero.consensus.fakes.noop.NoOpMetrics;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ClprInboundSyncLimitsTest {
    private final AtomicReference<VersionedConfiguration> config = new AtomicReference<>();

    @Test
    @DisplayName("streams beyond the node-wide limit are refused until a permit is closed")
    void nodeLimit() {
        final var subject = limits("clpr.inboundSyncMaxStreams", "2");

        final var first = subject.tryAdmit();
        final var second = subject.tryAdmit();
        assertThat(first).isNotNull();
        assertThat(second).isNotNull();
        assertThat(subject.tryAdmit()).isNull();

        first.close();
        assertThat(subject.tryAdmit()).isNotNull();
    }

    @Test
    @DisplayName("closing a permit twice releases its slot once")
    void closeIsIdempotent() {
        final var subject = limits();
        final var permit = subject.tryAdmit();
        assertThat(subject.tryAdmit()).isNotNull();
        assertThat(subject.openStreams()).isEqualTo(2);

        permit.close();
        permit.close();

        assertThat(subject.openStreams()).isEqualTo(1);
    }

    @Test
    @DisplayName("a node-wide limit of zero turns inbound sync off")
    void zeroTurnsInboundSyncOff() {
        final var subject = limits("clpr.inboundSyncMaxStreams", "0");

        assertThat(subject.tryAdmit()).isNull();
        assertThat(subject.openStreams()).isZero();
    }

    @Test
    @DisplayName("a changed limit applies to the next admission, and admitted streams keep their slots")
    void configurationChangesApplyAtOnce() {
        final var subject = limits("clpr.inboundSyncMaxStreams", "2");
        final var first = subject.tryAdmit();
        final var second = subject.tryAdmit();
        assertThat(first).isNotNull();
        assertThat(second).isNotNull();

        setConfig("clpr.inboundSyncMaxStreams", "1");
        assertThat(subject.tryAdmit()).isNull();
        assertThat(subject.openStreams()).isEqualTo(2);

        first.close();
        assertThat(subject.tryAdmit()).isNull();
        second.close();
        assertThat(subject.tryAdmit()).isNotNull();

        setConfig("clpr.inboundSyncMaxStreams", "3");
        assertThat(subject.tryAdmit()).isNotNull();
    }

    @Test
    @DisplayName("the open-streams gauge follows admissions and releases, and each refusal is counted")
    void reportsMetrics() {
        final var metrics = mock(Metrics.class);
        final var gauge = mock(IntegerGauge.class);
        final var rejected = mock(Counter.class);
        given(metrics.getOrCreate(any(IntegerGauge.Config.class))).willReturn(gauge);
        given(metrics.getOrCreate(any(Counter.Config.class))).willReturn(rejected);
        setConfig("clpr.inboundSyncMaxStreams", "1");
        final ConfigProvider configProvider = config::get;
        final var subject = new ClprInboundSyncLimits(configProvider, metrics);

        final var permit = subject.tryAdmit();
        assertThat(permit).isNotNull();
        assertThat(subject.tryAdmit()).isNull();
        assertThat(subject.tryAdmit()).isNull();
        permit.close();

        final var order = inOrder(gauge);
        order.verify(gauge).set(1);
        order.verify(gauge).set(0);
        verify(rejected, times(2)).increment();
    }

    private ClprInboundSyncLimits limits(final String... keysAndValues) {
        setConfig(keysAndValues);
        final ConfigProvider configProvider = config::get;
        return new ClprInboundSyncLimits(configProvider, new NoOpMetrics());
    }

    private void setConfig(final String... keysAndValues) {
        var builder = HederaTestConfigBuilder.create();
        for (int i = 0; i < keysAndValues.length; i += 2) {
            builder = builder.withValue(keysAndValues[i], keysAndValues[i + 1]);
        }
        config.set(new VersionedConfigImpl(builder.getOrCreateConfig(), 1));
    }
}
