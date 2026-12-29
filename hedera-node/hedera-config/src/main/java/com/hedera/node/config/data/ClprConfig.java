// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.config.data;

import com.hedera.node.config.NetworkProperty;
import com.hedera.node.config.NodeProperty;
import com.swirlds.config.api.ConfigData;
import com.swirlds.config.api.ConfigProperty;
import com.swirlds.config.api.Configuration;
import com.swirlds.config.api.validation.ConfigViolation;
import com.swirlds.config.api.validation.annotation.ConstraintMethod;
import com.swirlds.config.api.validation.annotation.Min;
import com.swirlds.config.extensions.validators.DefaultConfigViolation;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.time.Duration;
import java.util.Set;

/**
 * Configuration for the CLPR (Cross Ledger Protocol) service.
 */
@ConfigData("clpr")
public record ClprConfig(
        @ConfigProperty(defaultValue = "true") @NetworkProperty
        boolean enabled,

        @ConfigProperty(defaultValue = "1") @NetworkProperty int protocolVersion,

        // --- Ledger configuration throttles (loaded like throttles.json) ---
        // Node-local ClprLedgerConfiguration file (protobuf JSON, throttles only) that seeds the throttles at
        // genesis; falls back to the bundled clpr/clprLedgerConfiguration.json resource if absent or invalid.
        // Every node must have an identical file.
        @ConfigProperty(defaultValue = "data/config/clprLedgerConfiguration.json") @NodeProperty
        String ledgerConfigurationFile,
        // Name of the file in networkAdmin.upgradeSysFilesLoc whose throttles are applied at each upgrade
        // with a synthetic ClprUpdateLedgerConfiguration, when they differ from the current ones.
        @ConfigProperty(defaultValue = "clprLedgerConfiguration.json")
        String upgradeLedgerConfigurationFile,

        // Upper bound for new queue credit. Lowering this ceiling does not revoke existing credit.
        @ConfigProperty(defaultValue = "10000") @Min(1) @NetworkProperty
        int maxQueueDepthCeiling,

        @ConfigProperty(defaultValue = "100000000") @NetworkProperty
        long minLockedStake,

        @ConfigProperty(defaultValue = "803") @NetworkProperty
        long stakingAccount,

        @ConfigProperty(defaultValue = "10000000") @NetworkProperty
        long slashBasePenalty,

        @ConfigProperty(defaultValue = "2") @NetworkProperty int slashMultiplier,
        @ConfigProperty(defaultValue = "5") @NetworkProperty int slashBanThreshold,

        // Furthest a peer configuration's timestamp may be ahead of consensus time when a channel is created. Later
        // configuration updates must carry a later timestamp, so one far in the future would block them all.
        @ConfigProperty(defaultValue = "300s") @NetworkProperty
        Duration maxPeerConfigFutureSkew,

        @ConfigProperty(defaultValue = "5000000") @NetworkProperty
        long endpointMisbehaviorPenaltyTinybars,

        @ConfigProperty(defaultValue = "1000000") @NetworkProperty
        long messageExecutionCost,

        @ConfigProperty(defaultValue = "10") @NetworkProperty
        int endpointMarginPercent,
        // --- Sync orchestration (CLPR-4.3) ---
        @ConfigProperty(defaultValue = "4") int maxConcurrentSyncs,
        // Deadline for each sync this node starts, and the longest an inbound stream may stay open; must be positive.
        @ConfigProperty(defaultValue = "30") @Min(1) int syncTimeoutSeconds,
        @ConfigProperty(defaultValue = "300") int reputationDecaySeconds,
        @ConfigProperty(defaultValue = "1000") long retryInitialDelayMs,
        @ConfigProperty(defaultValue = "30000") long retryMaxDelayMs,
        @ConfigProperty(defaultValue = "5") @NetworkProperty int retryMaxAttempts,
        @ConfigProperty(defaultValue = "120") int circuitBreakerCooldownSeconds,
        // Syncs a peer may close for a ClprSyncCloseReason after its last successful sync before each further one
        // counts as a failure. The peer names the reason, which this node cannot check; zero counts every one.
        @ConfigProperty(defaultValue = "5") @Min(0) int syncMaxDeferralsWithoutSuccess,
        // Publish address-book domain names in this ledger's endpoint manifest, as Solo needs. It drives deterministic
        // roster reconciliation, so set it through the network properties file (0.0.121), never per node.
        @ConfigProperty(defaultValue = "false") @NetworkProperty
        boolean publishDnsEndpoints,
        // Let this node resolve and dial DNS names that peers publish. The resolved IP must pass the same checks.
        @ConfigProperty(defaultValue = "false") @NodeProperty
        boolean allowDnsPeerEndpoints,
        // Additional numeric IP ranges this node may dial for CLPR sync, such as a local test network.
        // Ordinary public unicast addresses need no entry; other unicast ranges require an IPv4 or IPv6 CIDR.
        @ConfigProperty(defaultValue = "") @NodeProperty Set<String> additionalPeerEndpointCidrs,
        // --- Local peer exclusion heuristics ---
        // When false, CLPR does not reject inbound requests or remove outbound candidates
        // due to local shunning or open circuit-breaker state.
        @ConfigProperty(defaultValue = "false") boolean syncPeerExclusionEnabled,
        // --- Inbound sync limits (node-local) ---
        // Local resource settings for callers of this node's sync RPC, described in clpr-hiero-endpoint-spec.md
        // §3.3 and listed in §9.2; the throttles a ledger advertises to its peers are separate (§9.5). The node's
        // own outbound syncs are not counted. A source address is the caller's IPv4 address or IPv6 /64 as the
        // transport reports it, so callers behind one proxy or NAT share one; loopback callers skip the
        // per-source-address limits, and callers the transport reports no IP address for share the "unknown" source
        // address. A positive limit or budget only delays a refused caller, which retries on its next sync; a zero
        // one refuses it every time. Zero inboundSyncMaxStreams turns inbound sync off, zero
        // inboundSyncMaxStreamsPerSourceAddress refuses every caller but loopback, and a zero verification budget
        // skips every bundle it applies to. Peers' bundles then arrive only on syncs this node starts, which it does
        // only while it has something to send, so if every endpoint a peer can reach refuses it, that peer's messages
        // wait until then. With a zero build budget, peers likewise get this node's bundles, and the acknowledgements
        // they carry, only on syncs this node starts. syncTimeoutSeconds also caps how long an inbound stream may
        // stay open.
        @ConfigProperty(defaultValue = "32") @Min(0) int inboundSyncMaxStreams,
        @ConfigProperty(defaultValue = "4") @Min(0) int inboundSyncMaxStreamsPerSourceAddress,
        // Longest wait for the caller's first message after its stream is admitted; must be positive and at most
        // Long.MAX_VALUE nanoseconds, the longest delay the deadline timer can take.
        @ConfigProperty(defaultValue = "2s") @ConstraintMethod("inboundSyncFirstFrameTimeoutIsSchedulable")
        Duration inboundSyncFirstFrameTimeout,
        // Longest wait for the caller's next message, or for it to read this node's reply, before the stream is closed;
        // must be positive and at most Long.MAX_VALUE nanoseconds.
        @ConfigProperty(defaultValue = "10s") @ConstraintMethod("inboundSyncIdleTimeoutIsSchedulable")
        Duration inboundSyncIdleTimeout,
        // Local verifier calls per second for bundles received on inbound streams: node-wide, per channel, and per
        // source address. Each call may use up to verifierGasLimit gas.
        // A NAT or proxy can put a whole peer ledger behind one source address, so the per-source-address budgets
        // default to the per-channel ones: such a peer still gets a channel's full budget, and no one address takes
        // more than half of the node's.
        @ConfigProperty(defaultValue = "4") @Min(0) int inboundVerificationsPerSecond,
        @ConfigProperty(defaultValue = "2") @Min(0) int inboundVerificationsPerSecondPerChannel,
        @ConfigProperty(defaultValue = "2") @Min(0) int inboundVerificationsPerSecondPerSourceAddress,
        // Bundles built per second in reply to inbound streams: node-wide, per channel, and per source address.
        @ConfigProperty(defaultValue = "20") @Min(0) int inboundBundleBuildsPerSecond,
        @ConfigProperty(defaultValue = "4") @Min(0) int inboundBundleBuildsPerSecondPerChannel,
        @ConfigProperty(defaultValue = "4") @Min(0) int inboundBundleBuildsPerSecondPerSourceAddress,
        // --- Bundle submission (node-local) ---
        // Longest a bundle this node submitted holds back further submissions for its channel that do not go beyond
        // it, described in sync-workflow.md; the hold ends sooner once committed state shows the submission landed.
        // Zero turns the hold off; must not be negative, and at most Long.MAX_VALUE nanoseconds.
        @ConfigProperty(defaultValue = "10s") @ConstraintMethod("bundleSubmissionInFlightWindowIsInRange")
        Duration bundleSubmissionInFlightWindow,
        // The nodes take turns submitting a peer's bundle, so that normally one of them pays for it. The node of rank r
        // for a bundle waits r x bundleSubmissionStaggerStep, and then submits the bundle only if its effect has not
        // landed yet. When the last ranks would wait past bundleSubmissionStaggerMax, the ranks that do share the last
        // step before it evenly, so no two of them wait the same time. Ranks rotate with the bundle's channel and last
        // message, not its bytes. A zero step or maximum turns the wait off.
        @ConfigProperty(defaultValue = "3s") Duration bundleSubmissionStaggerStep,
        @ConfigProperty(defaultValue = "9s") Duration bundleSubmissionStaggerMax,
        // --- Outbound sync slots, submission bound and verification reserve ---
        // An outbound sync still running after syncSlowThreshold stops counting against maxConcurrentSyncs and
        // counts against maxSlowSyncs instead, so peers that never answer cannot hold every sync slot. Zero
        // maxSlowSyncs keeps a slow sync on its slot.
        @ConfigProperty(defaultValue = "2s") Duration syncSlowThreshold,
        @ConfigProperty(defaultValue = "4") @Min(0) int maxSlowSyncs,
        // Most ClprSubmitBundle transactions this node gossips within any bundleSubmissionInFlightWindow, and at
        // least a second, across all channels; each one enters the platform's priority queue, which has no bound of its
        // own. A bundle beyond it is not submitted on this sync. Zero submits none.
        @ConfigProperty(defaultValue = "64") @Min(0) int bundleSubmissionMaxInFlight,
        // Local verifier calls per second set aside for callers whose source address the channel's peer manifest
        // lists, node-wide and per channel. They come on top of the inboundVerificationsPerSecond budgets, which every
        // caller shares, and a listed caller uses them first.
        @ConfigProperty(defaultValue = "2") @Min(0) int inboundVerificationsReservedPerSecond,
        @ConfigProperty(defaultValue = "1") @Min(0) int inboundVerificationsReservedPerSecondPerChannel,
        // After a bundle from a source address fails local verification, that address waits this long before
        // the shared budgets verify another of its bundles, twice as long after each further failure, at most the
        // maximum; a bundle that verifies ends the wait. Zero turns the wait off.
        @ConfigProperty(defaultValue = "1s") Duration inboundVerificationFailureBackoff,
        @ConfigProperty(defaultValue = "60s") Duration inboundVerificationFailureMaxBackoff,
        // --- Queue monopolization protection (CLPR-3.5) ---
        @ConfigProperty(defaultValue = "50") @NetworkProperty
        int connectorQueueQuotaPct,

        // --- Verifier contract dispatch (CLPR-5.3) ---
        // A 126 KiB Hiero proof plus ABI arguments needs up to 40 gas per calldata byte, plus execution.
        // This also covers Ethereum mainnet verifyConfig with two 512-key sync committees (~2.2M gas).
        @ConfigProperty(defaultValue = "8000000") @NetworkProperty
        long verifierGasLimit,

        // --- Ethereum trust anchor age ---
        // Longest an Ethereum channel's trust anchor may go without moving. The built-in Ethereum verifier refuses
        // every bundle once its anchor was last set (at channel creation or by a rotation) longer ago than this, as
        // the anchor's sync committees may have exited and sold their keys; the channel must then be configured
        // again. An active channel moves its anchor at least every two sync-committee periods (about 55 hours on
        // mainnet), so this must stay well above that; must be positive.
        @ConfigProperty(defaultValue = "14d") @NetworkProperty @ConstraintMethod("ethereumTrustAnchorMaxAgeIsPositive")
        Duration ethereumTrustAnchorMaxAge,

        // --- Node-submitted ClprSubmitBundle fee cap (tinybars) ---
        // Maximum fee the node will pay when submitting an inbound bundle for consensus.
        // Must cover the shared verifier/callback gas reservation as well as base and byte fees.
        @ConfigProperty(defaultValue = "100000000000") @NetworkProperty
        long nodeSubmitBundleMaxFee,

        // --- Sender-side state-proof verification (bring-up sanity check) ---
        // When true, re-parses every freshly built bundle/config StateProof and verifies its TSS
        // signature against the recomputed block root before submitting the bytes to the network
        // (assertValidBundleOrNull / assertValidOrEmpty). Useful during bring-up to fail loudly
        // on a buggy proof builder; can be turned off in steady state to save CPU since the
        // receiver verifies independently.
        @ConfigProperty(defaultValue = "true") boolean verifyProofsAtSender,

        // --- Endpoint manifest construction lifecycle (design doc §8.1) ---
        // Grace period, extension size, and extension budget for the manifest construction that
        // gathers per-node endpoint publications. Defaults mirror the TssConfig envelope so day-one
        // behavior matches the well-tested TSS bootstrap window; independent knobs let CLPR tune
        // without perturbing TSS.
        @ConfigProperty(defaultValue = "300s") @NetworkProperty
        Duration manifestGracePeriod,

        @ConfigProperty(defaultValue = "300s") @NetworkProperty
        Duration manifestGraceExtension,

        @ConfigProperty(defaultValue = "2") @NetworkProperty int manifestMaxGraceExtensions,

        // --- Endpoint publication submission (design doc §8.2) ---
        // Retry knobs for a node's outbound ClprEndpointPublication. Defaults mirror
        // NetworkAdminConfig.{timesToTrySubmission, retryDelay, distinctTxnIdsToTry} so behavior
        // matches the retry envelope TssSubmissions already relies on.
        @ConfigProperty(defaultValue = "50") @NetworkProperty
        int manifestSubmissionRetries,

        @ConfigProperty(defaultValue = "5s") @NetworkProperty
        Duration manifestSubmissionRetryDelay,

        @ConfigProperty(defaultValue = "10") @NetworkProperty
        int manifestSubmissionDistinctTxnIds) {
    /** The longest delay the inbound sync deadline timer can take: its delay in nanoseconds must fit in a long. */
    private static final Duration MAX_DEADLINE = Duration.ofNanos(Long.MAX_VALUE);

    /** The longest in-flight window the submitter can measure: in nanoseconds, it must fit in a long. */
    private static final Duration MAX_IN_FLIGHT_WINDOW = Duration.ofNanos(Long.MAX_VALUE);

    /**
     * A deadline of zero or less would close every inbound stream as soon as it was admitted, and one longer than
     * {@code Long.MAX_VALUE} nanoseconds could not be scheduled, so no stream could start.
     */
    public @Nullable ConfigViolation inboundSyncFirstFrameTimeoutIsSchedulable(
            @NonNull final Configuration configuration) {
        return schedulable("clpr.inboundSyncFirstFrameTimeout", inboundSyncFirstFrameTimeout);
    }

    /**
     * A deadline of zero or less would close every inbound stream as soon as it was admitted, and one longer than
     * {@code Long.MAX_VALUE} nanoseconds could not be scheduled, so no stream could be answered.
     */
    public @Nullable ConfigViolation inboundSyncIdleTimeoutIsSchedulable(@NonNull final Configuration configuration) {
        return schedulable("clpr.inboundSyncIdleTimeout", inboundSyncIdleTimeout);
    }

    /**
     * A negative window has no meaning; zero turns the hold off. The submitter measures the window in nanoseconds of a
     * monotonic clock, so a window longer than {@code Long.MAX_VALUE} nanoseconds could not be measured. The duration
     * converter refuses a value such as {@code -1s}, but an ISO-8601 value such as {@code PT-1S} would get through.
     */
    public @Nullable ConfigViolation bundleSubmissionInFlightWindowIsInRange(
            @NonNull final Configuration configuration) {
        final var name = "clpr.bundleSubmissionInFlightWindow";
        final var value = bundleSubmissionInFlightWindow;
        if (value == null || value.isNegative()) {
            return new DefaultConfigViolation(name, String.valueOf(value), true, name + " must not be negative");
        }
        if (value.compareTo(MAX_IN_FLIGHT_WINDOW) > 0) {
            return new DefaultConfigViolation(
                    name, String.valueOf(value), true, name + " must be at most Long.MAX_VALUE nanoseconds");
        }
        return null;
    }

    /**
     * A zero or negative age would refuse every Ethereum bundle.
     */
    public @Nullable ConfigViolation ethereumTrustAnchorMaxAgeIsPositive(@NonNull final Configuration configuration) {
        final var name = "clpr.ethereumTrustAnchorMaxAge";
        final var value = ethereumTrustAnchorMaxAge;
        if (value == null || value.isZero() || value.isNegative()) {
            return new DefaultConfigViolation(name, String.valueOf(value), true, name + " must be positive");
        }
        return null;
    }

    private static @Nullable ConfigViolation schedulable(@NonNull final String name, @Nullable final Duration value) {
        if (value == null || value.isZero() || value.isNegative()) {
            // clpr.inboundSyncMaxStreams=0 is the way to turn inbound sync off
            return new DefaultConfigViolation(name, String.valueOf(value), true, name + " must be positive");
        }
        if (value.compareTo(MAX_DEADLINE) > 0) {
            return new DefaultConfigViolation(
                    name, String.valueOf(value), true, name + " must be at most Long.MAX_VALUE nanoseconds");
        }
        return null;
    }
}
