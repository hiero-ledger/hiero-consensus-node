// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.config.data;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hedera.node.config.testfixtures.HederaTestConfigBuilder;
import com.swirlds.config.api.validation.ConfigViolation;
import com.swirlds.config.api.validation.ConfigViolationException;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class ClprConfigTest {

    @Test
    void enabledByDefault() {
        final var config = HederaTestConfigBuilder.createConfig().getConfigData(ClprConfig.class);

        assertThat(config.enabled()).isTrue();
    }

    @Test
    void additionalPeerEndpointCidrsAreEmptyByDefault() {
        final var config = HederaTestConfigBuilder.createConfig().getConfigData(ClprConfig.class);

        assertThat(config.additionalPeerEndpointCidrs()).isEmpty();
    }

    @Test
    void additionalPeerEndpointCidrsCanBeConfigured() {
        final var config = HederaTestConfigBuilder.create()
                .withValue("clpr.additionalPeerEndpointCidrs", "127.0.0.1/32,10.0.0.0/24,fd00:1234::/64")
                .getOrCreateConfig()
                .getConfigData(ClprConfig.class);

        assertThat(config.additionalPeerEndpointCidrs())
                .containsExactlyInAnyOrder("127.0.0.1/32", "10.0.0.0/24", "fd00:1234::/64");
    }

    @Test
    void verifierGasLimitCoversCalldataFloorOfHieroStateProofs() {
        final var config = HederaTestConfigBuilder.createConfig().getConfigData(ClprConfig.class);
        // A verifyConfig call with an endpoint manifest proof carries two ~15 KB Hiero state proofs, which
        // need ~1.2M gas to cover their EIP-7623 calldata floor
        assertThat(config.verifierGasLimit()).isGreaterThanOrEqualTo(1_200_000L);
    }

    @Test
    void verifierGasLimitDoesNotExceedMaxGasPerTransaction() {
        final var configuration = HederaTestConfigBuilder.createConfig();
        // EvmClprVerifier rejects a verifier dispatch above contracts.maxGasPerTransaction
        assertThat(configuration.getConfigData(ClprConfig.class).verifierGasLimit())
                .isLessThanOrEqualTo(
                        configuration.getConfigData(ContractsConfig.class).maxGasPerTransaction());
    }

    @ParameterizedTest
    @CsvSource({
        "clpr.inboundSyncIdleTimeout,0s",
        "clpr.inboundSyncIdleTimeout,0ms",
        "clpr.inboundSyncFirstFrameTimeout,0s",
        "clpr.inboundSyncFirstFrameTimeout,0ns"
    })
    void zeroInboundSyncDeadlinesAreRejected(final String property, final String value) {
        final var builder = HederaTestConfigBuilder.create().withValue(property, value);
        assertThatThrownBy(builder::getOrCreateConfig)
                .isInstanceOf(ConfigViolationException.class)
                .satisfies(e -> assertThat(((ConfigViolationException) e).getViolations())
                        .extracting(ConfigViolation::getPropertyName)
                        .containsExactly(property));
    }

    @ParameterizedTest
    @CsvSource({"clpr.inboundSyncIdleTimeout,-1s", "clpr.inboundSyncFirstFrameTimeout,-500ms"})
    void negativeInboundSyncDeadlinesAreRejected(final String property, final String value) {
        // The duration converter refuses this form of a negative value, so the configuration never loads
        final var builder = HederaTestConfigBuilder.create().withValue(property, value);
        assertThatThrownBy(builder::getOrCreateConfig).isInstanceOf(RuntimeException.class);
    }

    @ParameterizedTest
    @CsvSource({
        "clpr.inboundSyncIdleTimeout,PT-1S",
        "clpr.inboundSyncIdleTimeout,-PT0.000000001S",
        "clpr.inboundSyncFirstFrameTimeout,PT-1S",
        "clpr.inboundSyncFirstFrameTimeout,-PT0.000000001S"
    })
    void negativeIsoInboundSyncDeadlinesAreRejected(final String property, final String value) {
        // The duration converter falls back to ISO-8601, which allows a negative value; the constraint refuses it
        final var builder = HederaTestConfigBuilder.create().withValue(property, value);
        assertThatThrownBy(builder::getOrCreateConfig)
                .isInstanceOf(ConfigViolationException.class)
                .satisfies(e -> assertThat(((ConfigViolationException) e).getViolations())
                        .extracting(ConfigViolation::getPropertyName)
                        .containsExactly(property));
    }

    @ParameterizedTest
    @CsvSource({
        "clpr.inboundSyncIdleTimeout,106752d",
        "clpr.inboundSyncIdleTimeout,9223372037s",
        "clpr.inboundSyncFirstFrameTimeout,106752d",
        "clpr.inboundSyncFirstFrameTimeout,9223372037s"
    })
    void inboundSyncDeadlinesTooLongToScheduleAreRejected(final String property, final String value) {
        // The duration converter accepts these, but each is longer than Long.MAX_VALUE nanoseconds
        final var builder = HederaTestConfigBuilder.create().withValue(property, value);
        assertThatThrownBy(builder::getOrCreateConfig)
                .isInstanceOf(ConfigViolationException.class)
                .satisfies(e -> assertThat(((ConfigViolationException) e).getViolations())
                        .extracting(ConfigViolation::getPropertyName)
                        .containsExactly(property));
    }

    @Test
    void inboundSyncDeadlinesUpToLongMaxValueNanosecondsAreAccepted() {
        final var config = HederaTestConfigBuilder.create()
                .withValue("clpr.inboundSyncFirstFrameTimeout", "9223372036854775807ns")
                .withValue("clpr.inboundSyncIdleTimeout", "106751d")
                .getOrCreateConfig()
                .getConfigData(ClprConfig.class);
        // Long.MAX_VALUE nanoseconds is the longest delay the deadline timer accepts
        assertThat(config.inboundSyncFirstFrameTimeout().toNanos()).isEqualTo(Long.MAX_VALUE);
        assertThat(config.inboundSyncIdleTimeout()).isEqualTo(Duration.ofDays(106_751));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void syncTimeoutSecondsMustBePositive(final int seconds) {
        final var builder = HederaTestConfigBuilder.create().withValue("clpr.syncTimeoutSeconds", seconds);
        assertThatThrownBy(builder::getOrCreateConfig)
                .isInstanceOf(ConfigViolationException.class)
                .satisfies(e -> assertThat(((ConfigViolationException) e).getViolations())
                        .extracting(ConfigViolation::getPropertyName)
                        .containsExactly("clpr.syncTimeoutSeconds"));
    }

    @Test
    void inboundSyncDeadlineDefaults() {
        final var config = HederaTestConfigBuilder.createConfig().getConfigData(ClprConfig.class);
        assertThat(config.inboundSyncMaxStreams()).isEqualTo(32);
        assertThat(config.inboundSyncFirstFrameTimeout()).isEqualTo(Duration.ofSeconds(2));
        assertThat(config.inboundSyncIdleTimeout()).isEqualTo(Duration.ofSeconds(10));
        assertThat(config.syncTimeoutSeconds()).isEqualTo(30);
    }

    @Test
    void positiveInboundSyncDeadlinesCanBeOverridden() {
        final var config = HederaTestConfigBuilder.create()
                .withValue("clpr.inboundSyncFirstFrameTimeout", "1ms")
                .withValue("clpr.inboundSyncIdleTimeout", "45s")
                .withValue("clpr.syncTimeoutSeconds", 1)
                .getOrCreateConfig()
                .getConfigData(ClprConfig.class);
        assertThat(config.inboundSyncFirstFrameTimeout()).isEqualTo(Duration.ofMillis(1));
        assertThat(config.inboundSyncIdleTimeout()).isEqualTo(Duration.ofSeconds(45));
        assertThat(config.syncTimeoutSeconds()).isEqualTo(1);
    }
}
