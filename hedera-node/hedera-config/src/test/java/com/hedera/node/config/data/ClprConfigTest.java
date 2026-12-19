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
    void queueDepthCeilingMatchesBundledDefault() {
        assertThat(HederaTestConfigBuilder.createConfig()
                        .getConfigData(ClprConfig.class)
                        .maxQueueDepthCeiling())
                .isEqualTo(10_000);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1, Integer.MIN_VALUE})
    void queueDepthCeilingMustBePositive(final int ceiling) {
        final var builder = HederaTestConfigBuilder.create().withValue("clpr.maxQueueDepthCeiling", ceiling);
        assertThatThrownBy(builder::getOrCreateConfig).isInstanceOf(ConfigViolationException.class);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 10_000, Integer.MAX_VALUE})
    void positiveQueueDepthCeilingsAreAccepted(final int ceiling) {
        final var configuration = HederaTestConfigBuilder.create()
                .withValue("clpr.maxQueueDepthCeiling", ceiling)
                .getOrCreateConfig();
        assertThat(configuration.getConfigData(ClprConfig.class).maxQueueDepthCeiling())
                .isEqualTo(ceiling);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1, -2, Integer.MIN_VALUE})
    void slashMultiplierMustBeAtLeastOne(final int multiplier) {
        // A multiplier below one makes the geometric penalty shrink or, when negative, alternate sign;
        // a negative penalty raises a connector's locked stake and leaves the CLPR staking account
        // recording more stake than it holds (hedera-security-issues#7170).
        final var builder = HederaTestConfigBuilder.create().withValue("clpr.slashMultiplier", multiplier);
        assertThatThrownBy(builder::getOrCreateConfig).isInstanceOf(ConfigViolationException.class);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, Integer.MAX_VALUE})
    void slashMultipliersOfAtLeastOneAreAccepted(final int multiplier) {
        final var config = HederaTestConfigBuilder.create()
                .withValue("clpr.slashMultiplier", multiplier)
                .getOrCreateConfig()
                .getConfigData(ClprConfig.class);

        assertThat(config.slashMultiplier()).isEqualTo(multiplier);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1, Integer.MIN_VALUE})
    void slashBanThresholdMustBePositive(final int threshold) {
        // applySlash bans at slashCount + 1 >= threshold, so a threshold below one bans on the first slash
        // and forfeits the whole stake.
        final var builder = HederaTestConfigBuilder.create().withValue("clpr.slashBanThreshold", threshold);
        assertThatThrownBy(builder::getOrCreateConfig).isInstanceOf(ConfigViolationException.class);
    }

    @ParameterizedTest
    @ValueSource(longs = {-1L, Long.MIN_VALUE})
    void slashBasePenaltyMustNotBeNegative(final long basePenalty) {
        final var builder = HederaTestConfigBuilder.create().withValue("clpr.slashBasePenalty", basePenalty);
        assertThatThrownBy(builder::getOrCreateConfig).isInstanceOf(ConfigViolationException.class);
    }

    @ParameterizedTest
    @ValueSource(longs = {0L, 10_000_000L, Long.MAX_VALUE})
    void nonNegativeSlashBasePenaltiesAreAccepted(final long basePenalty) {
        // Zero is meaningful: computePenalty returns 0 for it, which turns slashing penalties off.
        final var config = HederaTestConfigBuilder.create()
                .withValue("clpr.slashBasePenalty", basePenalty)
                .getOrCreateConfig()
                .getConfigData(ClprConfig.class);

        assertThat(config.slashBasePenalty()).isEqualTo(basePenalty);
    }

    @Test
    void enabledByDefault() {
        final var config = HederaTestConfigBuilder.createConfig().getConfigData(ClprConfig.class);

        assertThat(config.enabled()).isTrue();
    }

    @Test
    void dnsEndpointsAreDisabledUnlessExplicitlyEnabled() {
        final var defaults = HederaTestConfigBuilder.createConfig().getConfigData(ClprConfig.class);
        assertThat(defaults.publishDnsEndpoints()).isFalse();
        assertThat(defaults.allowDnsPeerEndpoints()).isFalse();
    }

    @ParameterizedTest
    @CsvSource({"true,false", "false,true"})
    void dnsPublicationAndDialingCanBeEnabledIndependently(final boolean publish, final boolean dial) {
        final var config = HederaTestConfigBuilder.create()
                .withValue("clpr.publishDnsEndpoints", Boolean.toString(publish))
                .withValue("clpr.allowDnsPeerEndpoints", Boolean.toString(dial))
                .getOrCreateConfig()
                .getConfigData(ClprConfig.class);
        assertThat(config.publishDnsEndpoints()).isEqualTo(publish);
        assertThat(config.allowDnsPeerEndpoints()).isEqualTo(dial);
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
        // EIP-7623 charges at most 40 gas per calldata byte, plus base gas and verifier execution.
        assertThat(config.verifierGasLimit()).isGreaterThan(21_000L + 40L * (128 * 1024));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void verifierGasLimitDoesNotExceedEffectiveMaxGasPerTransaction(final boolean throttleByGas) {
        final var configuration = HederaTestConfigBuilder.create()
                .withValue("contracts.throttle.throttleByGas", throttleByGas)
                .getOrCreateConfig();
        // EvmClprVerifier rejects a verifier dispatch above the EVM's effective per-transaction gas limit
        final ClprConfig clprConfig = configuration.getConfigData(ClprConfig.class);
        final ContractsConfig contractsConfig = configuration.getConfigData(ContractsConfig.class);
        assertThat(clprConfig.verifierGasLimit()).isLessThanOrEqualTo(contractsConfig.effectiveMaxGasPerTransaction());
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

    @Test
    void inboundLimitDefaults() {
        final var config = HederaTestConfigBuilder.createConfig().getConfigData(ClprConfig.class);
        assertThat(config.inboundSyncMaxStreamsPerSourceAddress()).isEqualTo(4);
        assertThat(config.inboundVerificationsPerSecond()).isEqualTo(4);
        assertThat(config.inboundVerificationsPerSecondPerChannel()).isEqualTo(2);
        assertThat(config.inboundVerificationsPerSecondPerSourceAddress()).isEqualTo(2);
        assertThat(config.inboundBundleBuildsPerSecond()).isEqualTo(20);
        assertThat(config.inboundBundleBuildsPerSecondPerChannel()).isEqualTo(4);
        assertThat(config.inboundBundleBuildsPerSecondPerSourceAddress()).isEqualTo(4);
    }

    @Test
    void aSourceAddressGetsAtLeastAChannelsBudgetButNotTheWholeNodes() {
        // One source address can stand for a whole peer ledger behind a NAT or proxy
        final var config = HederaTestConfigBuilder.createConfig().getConfigData(ClprConfig.class);
        assertThat(config.inboundVerificationsPerSecondPerSourceAddress())
                .isGreaterThanOrEqualTo(config.inboundVerificationsPerSecondPerChannel())
                .isLessThan(config.inboundVerificationsPerSecond());
        assertThat(config.inboundBundleBuildsPerSecondPerSourceAddress())
                .isGreaterThanOrEqualTo(config.inboundBundleBuildsPerSecondPerChannel())
                .isLessThan(config.inboundBundleBuildsPerSecond());
        assertThat(config.inboundSyncMaxStreamsPerSourceAddress()).isLessThan(config.inboundSyncMaxStreams());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "clpr.inboundSyncMaxStreams",
                "clpr.inboundSyncMaxStreamsPerSourceAddress",
                "clpr.inboundVerificationsPerSecond",
                "clpr.inboundVerificationsPerSecondPerChannel",
                "clpr.inboundVerificationsPerSecondPerSourceAddress",
                "clpr.inboundBundleBuildsPerSecond",
                "clpr.inboundBundleBuildsPerSecondPerChannel",
                "clpr.inboundBundleBuildsPerSecondPerSourceAddress"
            })
    void inboundLimitsAcceptZeroButNotANegativeValue(final String property) {
        assertThat(HederaTestConfigBuilder.create().withValue(property, 0).getOrCreateConfig())
                .isNotNull();
        final var negative = HederaTestConfigBuilder.create().withValue(property, -1);
        assertThatThrownBy(negative::getOrCreateConfig)
                .isInstanceOf(ConfigViolationException.class)
                .satisfies(e -> assertThat(((ConfigViolationException) e).getViolations())
                        .extracting(ConfigViolation::getPropertyName)
                        .containsExactly(property));
    }

    @Test
    void fiveSyncsClosedWithACloseReasonAreAllowedBetweenSuccessesByDefault() {
        assertThat(HederaTestConfigBuilder.createConfig()
                        .getConfigData(ClprConfig.class)
                        .syncMaxDeferralsWithoutSuccess())
                .isEqualTo(5);
    }

    @Test
    void deferralAllowanceAcceptsZeroButNotANegativeValue() {
        final var property = "clpr.syncMaxDeferralsWithoutSuccess";
        assertThat(HederaTestConfigBuilder.create()
                        .withValue(property, 0)
                        .getOrCreateConfig()
                        .getConfigData(ClprConfig.class)
                        .syncMaxDeferralsWithoutSuccess())
                .isZero();
        final var negative = HederaTestConfigBuilder.create().withValue(property, -1);
        assertThatThrownBy(negative::getOrCreateConfig)
                .isInstanceOf(ConfigViolationException.class)
                .satisfies(e -> assertThat(((ConfigViolationException) e).getViolations())
                        .extracting(ConfigViolation::getPropertyName)
                        .containsExactly(property));
    }

    @Test
    void bundleSubmissionInFlightWindowDefaultsToTenSeconds() {
        final var config = HederaTestConfigBuilder.createConfig().getConfigData(ClprConfig.class);
        assertThat(config.bundleSubmissionInFlightWindow()).isEqualTo(Duration.ofSeconds(10));
    }

    @ParameterizedTest
    @CsvSource({"0s,0", "250ms,250", "1m,60000"})
    void bundleSubmissionInFlightWindowAcceptsZeroAndPositiveValues(final String value, final long expectedMillis) {
        // Zero turns the hold off
        final var config = HederaTestConfigBuilder.create()
                .withValue("clpr.bundleSubmissionInFlightWindow", value)
                .getOrCreateConfig()
                .getConfigData(ClprConfig.class);
        assertThat(config.bundleSubmissionInFlightWindow()).isEqualTo(Duration.ofMillis(expectedMillis));
    }

    @Test
    void negativeBundleSubmissionInFlightWindowIsRefused() {
        // As for the inbound deadlines, the duration converter refuses this form of a negative value
        final var builder = HederaTestConfigBuilder.create().withValue("clpr.bundleSubmissionInFlightWindow", "-1s");
        assertThatThrownBy(builder::getOrCreateConfig).isInstanceOf(RuntimeException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"PT-1S", "-PT0.000000001S", "106752d", "9223372037s"})
    void bundleSubmissionInFlightWindowOutOfRangeIsRejected(final String value) {
        // The converter falls back to ISO-8601, which allows a negative value; the others exceed Long.MAX_VALUE ns
        final var builder = HederaTestConfigBuilder.create().withValue("clpr.bundleSubmissionInFlightWindow", value);
        assertThatThrownBy(builder::getOrCreateConfig)
                .isInstanceOf(ConfigViolationException.class)
                .satisfies(e -> assertThat(((ConfigViolationException) e).getViolations())
                        .extracting(ConfigViolation::getPropertyName)
                        .containsExactly("clpr.bundleSubmissionInFlightWindow"));
    }

    @Test
    void bundleSubmissionInFlightWindowUpToLongMaxValueNanosecondsIsAccepted() {
        final var config = HederaTestConfigBuilder.create()
                .withValue("clpr.bundleSubmissionInFlightWindow", "9223372036854775807ns")
                .getOrCreateConfig()
                .getConfigData(ClprConfig.class);
        assertThat(config.bundleSubmissionInFlightWindow().toNanos()).isEqualTo(Long.MAX_VALUE);
    }
}
