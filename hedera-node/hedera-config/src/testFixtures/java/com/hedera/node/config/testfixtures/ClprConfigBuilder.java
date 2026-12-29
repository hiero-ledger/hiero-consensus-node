// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.config.testfixtures;

import com.hedera.node.config.data.ClprConfig;
import java.time.Duration;
import java.util.Set;

/**
 * Test-only fluent builder for {@link ClprConfig}. Each field is initialized to the
 * {@code @ConfigProperty} default declared on {@link ClprConfig}, so tests only need to
 * override the properties relevant to the scenario under test.
 */
public final class ClprConfigBuilder {
    private boolean enabled = true;
    private int protocolVersion = 1;
    private String ledgerConfigurationFile = "data/config/clprLedgerConfiguration.json";
    private String upgradeLedgerConfigurationFile = "clprLedgerConfiguration.json";
    private int maxQueueDepthCeiling = 10_000;
    private long minLockedStake = 100_000_000L;
    private long stakingAccount = 803L;
    private long slashBasePenalty = 10_000_000L;
    private int slashMultiplier = 2;
    private int slashBanThreshold = 5;
    private Duration maxPeerConfigFutureSkew = Duration.ofSeconds(300);
    private long endpointMisbehaviorPenaltyTinybars = 5_000_000L;
    private long messageExecutionCost = 1_000_000L;
    private int endpointMarginPercent = 10;
    private int maxConcurrentSyncs = 4;
    private int syncTimeoutSeconds = 30;
    private int reputationDecaySeconds = 300;
    private long retryInitialDelayMs = 1000L;
    private long retryMaxDelayMs = 30_000L;
    private int retryMaxAttempts = 5;
    private int circuitBreakerCooldownSeconds = 120;
    private int syncMaxDeferralsWithoutSuccess = 5;
    private boolean publishDnsEndpoints = false;
    private boolean allowDnsPeerEndpoints = false;
    private Set<String> additionalPeerEndpointCidrs = Set.of();
    private boolean syncPeerExclusionEnabled = false;
    private int inboundSyncMaxStreams = 32;
    private int inboundSyncMaxStreamsPerSourceAddress = 4;
    private Duration inboundSyncFirstFrameTimeout = Duration.ofSeconds(2);
    private Duration inboundSyncIdleTimeout = Duration.ofSeconds(10);
    private int inboundVerificationsPerSecond = 4;
    private int inboundVerificationsPerSecondPerChannel = 2;
    private int inboundVerificationsPerSecondPerSourceAddress = 2;
    private int inboundBundleBuildsPerSecond = 20;
    private int inboundBundleBuildsPerSecondPerChannel = 4;
    private int inboundBundleBuildsPerSecondPerSourceAddress = 4;
    private Duration bundleSubmissionInFlightWindow = Duration.ofSeconds(10);
    private Duration bundleSubmissionStaggerStep = Duration.ofSeconds(3);
    private Duration bundleSubmissionStaggerMax = Duration.ofSeconds(9);
    // Outbound sync slots, submission bound and verification reserve
    private Duration syncSlowThreshold = Duration.ofSeconds(2);
    private int maxSlowSyncs = 4;
    private int bundleSubmissionMaxInFlight = 64;
    private int inboundVerificationsReservedPerSecond = 2;
    private int inboundVerificationsReservedPerSecondPerChannel = 1;
    private Duration inboundVerificationFailureBackoff = Duration.ofSeconds(1);
    private Duration inboundVerificationFailureMaxBackoff = Duration.ofSeconds(60);
    private int connectorQueueQuotaPct = 50;
    private long verifierGasLimit = 300_000L;
    private Duration ethereumTrustAnchorMaxAge = Duration.ofDays(14);
    private boolean verifyProofsAtSender = true;
    private long nodeSubmitBundleMaxFee = 1_000_000_000L;
    private Duration manifestGracePeriod = Duration.ofSeconds(300);
    private Duration manifestGraceExtension = Duration.ofSeconds(300);
    private int manifestMaxGraceExtensions = 2;
    private int manifestSubmissionRetries = 50;
    private Duration manifestSubmissionRetryDelay = Duration.ofSeconds(5);
    private int manifestSubmissionDistinctTxnIds = 10;

    private ClprConfigBuilder() {}

    public static ClprConfigBuilder newBuilder() {
        return new ClprConfigBuilder();
    }

    public ClprConfigBuilder enabled(final boolean enabled) {
        this.enabled = enabled;
        return this;
    }

    public ClprConfigBuilder protocolVersion(final int protocolVersion) {
        this.protocolVersion = protocolVersion;
        return this;
    }

    public ClprConfigBuilder ledgerConfigurationFile(final String ledgerConfigurationFile) {
        this.ledgerConfigurationFile = ledgerConfigurationFile;
        return this;
    }

    public ClprConfigBuilder upgradeLedgerConfigurationFile(final String upgradeLedgerConfigurationFile) {
        this.upgradeLedgerConfigurationFile = upgradeLedgerConfigurationFile;
        return this;
    }

    public ClprConfigBuilder minLockedStake(final long minLockedStake) {
        this.minLockedStake = minLockedStake;
        return this;
    }

    public ClprConfigBuilder maxQueueDepthCeiling(final int maxQueueDepthCeiling) {
        this.maxQueueDepthCeiling = maxQueueDepthCeiling;
        return this;
    }

    public ClprConfigBuilder stakingAccount(final long stakingAccount) {
        this.stakingAccount = stakingAccount;
        return this;
    }

    public ClprConfigBuilder slashBasePenalty(final long slashBasePenalty) {
        this.slashBasePenalty = slashBasePenalty;
        return this;
    }

    public ClprConfigBuilder slashMultiplier(final int slashMultiplier) {
        this.slashMultiplier = slashMultiplier;
        return this;
    }

    public ClprConfigBuilder slashBanThreshold(final int slashBanThreshold) {
        this.slashBanThreshold = slashBanThreshold;
        return this;
    }

    public ClprConfigBuilder maxPeerConfigFutureSkew(final Duration maxPeerConfigFutureSkew) {
        this.maxPeerConfigFutureSkew = maxPeerConfigFutureSkew;
        return this;
    }

    public ClprConfigBuilder endpointMisbehaviorPenaltyTinybars(final long endpointMisbehaviorPenaltyTinybars) {
        this.endpointMisbehaviorPenaltyTinybars = endpointMisbehaviorPenaltyTinybars;
        return this;
    }

    public ClprConfigBuilder messageExecutionCost(final long messageExecutionCost) {
        this.messageExecutionCost = messageExecutionCost;
        return this;
    }

    public ClprConfigBuilder endpointMarginPercent(final int endpointMarginPercent) {
        this.endpointMarginPercent = endpointMarginPercent;
        return this;
    }

    public ClprConfigBuilder maxConcurrentSyncs(final int maxConcurrentSyncs) {
        this.maxConcurrentSyncs = maxConcurrentSyncs;
        return this;
    }

    public ClprConfigBuilder syncTimeoutSeconds(final int syncTimeoutSeconds) {
        this.syncTimeoutSeconds = syncTimeoutSeconds;
        return this;
    }

    public ClprConfigBuilder reputationDecaySeconds(final int reputationDecaySeconds) {
        this.reputationDecaySeconds = reputationDecaySeconds;
        return this;
    }

    public ClprConfigBuilder retryInitialDelayMs(final long retryInitialDelayMs) {
        this.retryInitialDelayMs = retryInitialDelayMs;
        return this;
    }

    public ClprConfigBuilder retryMaxDelayMs(final long retryMaxDelayMs) {
        this.retryMaxDelayMs = retryMaxDelayMs;
        return this;
    }

    public ClprConfigBuilder retryMaxAttempts(final int retryMaxAttempts) {
        this.retryMaxAttempts = retryMaxAttempts;
        return this;
    }

    public ClprConfigBuilder circuitBreakerCooldownSeconds(final int circuitBreakerCooldownSeconds) {
        this.circuitBreakerCooldownSeconds = circuitBreakerCooldownSeconds;
        return this;
    }

    public ClprConfigBuilder syncMaxDeferralsWithoutSuccess(final int syncMaxDeferralsWithoutSuccess) {
        this.syncMaxDeferralsWithoutSuccess = syncMaxDeferralsWithoutSuccess;
        return this;
    }

    public ClprConfigBuilder publishDnsEndpoints(final boolean publishDnsEndpoints) {
        this.publishDnsEndpoints = publishDnsEndpoints;
        return this;
    }

    public ClprConfigBuilder allowDnsPeerEndpoints(final boolean allowDnsPeerEndpoints) {
        this.allowDnsPeerEndpoints = allowDnsPeerEndpoints;
        return this;
    }

    public ClprConfigBuilder additionalPeerEndpointCidrs(final Set<String> additionalPeerEndpointCidrs) {
        this.additionalPeerEndpointCidrs = Set.copyOf(additionalPeerEndpointCidrs);
        return this;
    }

    public ClprConfigBuilder syncPeerExclusionEnabled(final boolean syncPeerExclusionEnabled) {
        this.syncPeerExclusionEnabled = syncPeerExclusionEnabled;
        return this;
    }

    public ClprConfigBuilder connectorQueueQuotaPct(final int connectorQueueQuotaPct) {
        this.connectorQueueQuotaPct = connectorQueueQuotaPct;
        return this;
    }

    public ClprConfigBuilder inboundSyncMaxStreams(final int inboundSyncMaxStreams) {
        this.inboundSyncMaxStreams = inboundSyncMaxStreams;
        return this;
    }

    public ClprConfigBuilder inboundSyncMaxStreamsPerSourceAddress(final int inboundSyncMaxStreamsPerSourceAddress) {
        this.inboundSyncMaxStreamsPerSourceAddress = inboundSyncMaxStreamsPerSourceAddress;
        return this;
    }

    public ClprConfigBuilder inboundSyncFirstFrameTimeout(final Duration inboundSyncFirstFrameTimeout) {
        this.inboundSyncFirstFrameTimeout = inboundSyncFirstFrameTimeout;
        return this;
    }

    public ClprConfigBuilder inboundSyncIdleTimeout(final Duration inboundSyncIdleTimeout) {
        this.inboundSyncIdleTimeout = inboundSyncIdleTimeout;
        return this;
    }

    public ClprConfigBuilder inboundVerificationsPerSecond(final int inboundVerificationsPerSecond) {
        this.inboundVerificationsPerSecond = inboundVerificationsPerSecond;
        return this;
    }

    public ClprConfigBuilder inboundVerificationsPerSecondPerChannel(
            final int inboundVerificationsPerSecondPerChannel) {
        this.inboundVerificationsPerSecondPerChannel = inboundVerificationsPerSecondPerChannel;
        return this;
    }

    public ClprConfigBuilder inboundVerificationsPerSecondPerSourceAddress(
            final int inboundVerificationsPerSecondPerSourceAddress) {
        this.inboundVerificationsPerSecondPerSourceAddress = inboundVerificationsPerSecondPerSourceAddress;
        return this;
    }

    public ClprConfigBuilder inboundBundleBuildsPerSecond(final int inboundBundleBuildsPerSecond) {
        this.inboundBundleBuildsPerSecond = inboundBundleBuildsPerSecond;
        return this;
    }

    public ClprConfigBuilder inboundBundleBuildsPerSecondPerChannel(final int inboundBundleBuildsPerSecondPerChannel) {
        this.inboundBundleBuildsPerSecondPerChannel = inboundBundleBuildsPerSecondPerChannel;
        return this;
    }

    public ClprConfigBuilder inboundBundleBuildsPerSecondPerSourceAddress(
            final int inboundBundleBuildsPerSecondPerSourceAddress) {
        this.inboundBundleBuildsPerSecondPerSourceAddress = inboundBundleBuildsPerSecondPerSourceAddress;
        return this;
    }

    public ClprConfigBuilder bundleSubmissionInFlightWindow(final Duration bundleSubmissionInFlightWindow) {
        this.bundleSubmissionInFlightWindow = bundleSubmissionInFlightWindow;
        return this;
    }

    public ClprConfigBuilder bundleSubmissionStaggerStep(final Duration bundleSubmissionStaggerStep) {
        this.bundleSubmissionStaggerStep = bundleSubmissionStaggerStep;
        return this;
    }

    public ClprConfigBuilder bundleSubmissionStaggerMax(final Duration bundleSubmissionStaggerMax) {
        this.bundleSubmissionStaggerMax = bundleSubmissionStaggerMax;
        return this;
    }

    public ClprConfigBuilder syncSlowThreshold(final Duration syncSlowThreshold) {
        this.syncSlowThreshold = syncSlowThreshold;
        return this;
    }

    public ClprConfigBuilder maxSlowSyncs(final int maxSlowSyncs) {
        this.maxSlowSyncs = maxSlowSyncs;
        return this;
    }

    public ClprConfigBuilder bundleSubmissionMaxInFlight(final int bundleSubmissionMaxInFlight) {
        this.bundleSubmissionMaxInFlight = bundleSubmissionMaxInFlight;
        return this;
    }

    public ClprConfigBuilder inboundVerificationsReservedPerSecond(final int inboundVerificationsReservedPerSecond) {
        this.inboundVerificationsReservedPerSecond = inboundVerificationsReservedPerSecond;
        return this;
    }

    public ClprConfigBuilder inboundVerificationsReservedPerSecondPerChannel(
            final int inboundVerificationsReservedPerSecondPerChannel) {
        this.inboundVerificationsReservedPerSecondPerChannel = inboundVerificationsReservedPerSecondPerChannel;
        return this;
    }

    public ClprConfigBuilder inboundVerificationFailureBackoff(final Duration inboundVerificationFailureBackoff) {
        this.inboundVerificationFailureBackoff = inboundVerificationFailureBackoff;
        return this;
    }

    public ClprConfigBuilder inboundVerificationFailureMaxBackoff(final Duration inboundVerificationFailureMaxBackoff) {
        this.inboundVerificationFailureMaxBackoff = inboundVerificationFailureMaxBackoff;
        return this;
    }

    public ClprConfigBuilder verifierGasLimit(final long verifierGasLimit) {
        this.verifierGasLimit = verifierGasLimit;
        return this;
    }

    public ClprConfigBuilder ethereumTrustAnchorMaxAge(final Duration ethereumTrustAnchorMaxAge) {
        this.ethereumTrustAnchorMaxAge = ethereumTrustAnchorMaxAge;
        return this;
    }

    public ClprConfigBuilder nodeSubmitBundleMaxFee(final long nodeSubmitBundleMaxFee) {
        this.nodeSubmitBundleMaxFee = nodeSubmitBundleMaxFee;
        return this;
    }

    public ClprConfigBuilder verifyProofsAtSender(final boolean verifyProofsAtSender) {
        this.verifyProofsAtSender = verifyProofsAtSender;
        return this;
    }

    public ClprConfigBuilder manifestGracePeriod(final Duration manifestGracePeriod) {
        this.manifestGracePeriod = manifestGracePeriod;
        return this;
    }

    public ClprConfigBuilder manifestGraceExtension(final Duration manifestGraceExtension) {
        this.manifestGraceExtension = manifestGraceExtension;
        return this;
    }

    public ClprConfigBuilder manifestMaxGraceExtensions(final int manifestMaxGraceExtensions) {
        this.manifestMaxGraceExtensions = manifestMaxGraceExtensions;
        return this;
    }

    public ClprConfigBuilder manifestSubmissionRetries(final int manifestSubmissionRetries) {
        this.manifestSubmissionRetries = manifestSubmissionRetries;
        return this;
    }

    public ClprConfigBuilder manifestSubmissionRetryDelay(final Duration manifestSubmissionRetryDelay) {
        this.manifestSubmissionRetryDelay = manifestSubmissionRetryDelay;
        return this;
    }

    public ClprConfigBuilder manifestSubmissionDistinctTxnIds(final int manifestSubmissionDistinctTxnIds) {
        this.manifestSubmissionDistinctTxnIds = manifestSubmissionDistinctTxnIds;
        return this;
    }

    public ClprConfig build() {
        return new ClprConfig(
                enabled,
                protocolVersion,
                ledgerConfigurationFile,
                upgradeLedgerConfigurationFile,
                maxQueueDepthCeiling,
                minLockedStake,
                stakingAccount,
                slashBasePenalty,
                slashMultiplier,
                slashBanThreshold,
                maxPeerConfigFutureSkew,
                endpointMisbehaviorPenaltyTinybars,
                messageExecutionCost,
                endpointMarginPercent,
                maxConcurrentSyncs,
                syncTimeoutSeconds,
                reputationDecaySeconds,
                retryInitialDelayMs,
                retryMaxDelayMs,
                retryMaxAttempts,
                circuitBreakerCooldownSeconds,
                syncMaxDeferralsWithoutSuccess,
                publishDnsEndpoints,
                allowDnsPeerEndpoints,
                additionalPeerEndpointCidrs,
                syncPeerExclusionEnabled,
                inboundSyncMaxStreams,
                inboundSyncMaxStreamsPerSourceAddress,
                inboundSyncFirstFrameTimeout,
                inboundSyncIdleTimeout,
                inboundVerificationsPerSecond,
                inboundVerificationsPerSecondPerChannel,
                inboundVerificationsPerSecondPerSourceAddress,
                inboundBundleBuildsPerSecond,
                inboundBundleBuildsPerSecondPerChannel,
                inboundBundleBuildsPerSecondPerSourceAddress,
                bundleSubmissionInFlightWindow,
                bundleSubmissionStaggerStep,
                bundleSubmissionStaggerMax,
                syncSlowThreshold,
                maxSlowSyncs,
                bundleSubmissionMaxInFlight,
                inboundVerificationsReservedPerSecond,
                inboundVerificationsReservedPerSecondPerChannel,
                inboundVerificationFailureBackoff,
                inboundVerificationFailureMaxBackoff,
                connectorQueueQuotaPct,
                verifierGasLimit,
                ethereumTrustAnchorMaxAge,
                nodeSubmitBundleMaxFee,
                verifyProofsAtSender,
                manifestGracePeriod,
                manifestGraceExtension,
                manifestMaxGraceExtensions,
                manifestSubmissionRetries,
                manifestSubmissionRetryDelay,
                manifestSubmissionDistinctTxnIds);
    }
}
