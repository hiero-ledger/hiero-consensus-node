// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.config.data;

import com.hedera.node.config.NetworkProperty;
import com.hedera.node.config.NodeProperty;
import com.swirlds.config.api.ConfigData;
import com.swirlds.config.api.ConfigProperty;
import com.swirlds.config.api.validation.annotation.Min;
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

        @ConfigProperty(defaultValue = "5000000") @NetworkProperty
        long endpointPayoutCapTinybars,

        @ConfigProperty(defaultValue = "5000000") @NetworkProperty
        long endpointMisbehaviorPenaltyTinybars,

        @ConfigProperty(defaultValue = "1000000") @NetworkProperty
        long messageExecutionCost,

        @ConfigProperty(defaultValue = "10") @NetworkProperty
        int endpointMarginPercent,
        // --- Sync orchestration (CLPR-4.3) ---
        @ConfigProperty(defaultValue = "4") int maxConcurrentSyncs,
        @ConfigProperty(defaultValue = "30") int syncTimeoutSeconds,
        @ConfigProperty(defaultValue = "300") int reputationDecaySeconds,
        @ConfigProperty(defaultValue = "1000") long retryInitialDelayMs,
        @ConfigProperty(defaultValue = "30000") long retryMaxDelayMs,
        @ConfigProperty(defaultValue = "5") @NetworkProperty int retryMaxAttempts,
        @ConfigProperty(defaultValue = "120") int circuitBreakerCooldownSeconds,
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
        // Bound the work that callers of this node's sync RPC can start; the node's own outbound syncs are not
        // charged. A source is the caller's IPv4 address or IPv6 /64; per-source limits skip loopback callers.
        // A positive limit or budget only delays a caller, which retries on its next sync; a zero one refuses it every
        // time. Zero inboundSyncMaxStreams turns inbound sync off, zero inboundSyncMaxStreamsPerSource refuses every
        // caller but loopback, and a zero verification budget skips every bundle it applies to. Peers' bundles then
        // arrive only on syncs this node starts, which it does only while it has something to send, so if every
        // endpoint a peer can reach refuses it, that peer's messages wait until then. With a zero build budget, peers
        // likewise get this node's bundles, and the acknowledgements they carry, only on syncs this node starts.
        // syncTimeoutSeconds also caps how long an inbound stream may stay open.
        @ConfigProperty(defaultValue = "32") @Min(0) int inboundSyncMaxStreams,
        @ConfigProperty(defaultValue = "4") @Min(0) int inboundSyncMaxStreamsPerSource,
        // Longest wait for the caller's next message, or for it to read this node's reply, before the stream is closed.
        @ConfigProperty(defaultValue = "10s") Duration inboundSyncIdleTimeout,
        // Local verifier calls per second for bundles received on inbound streams: node-wide, per channel, and per
        // source. Each call may use up to verifierGasLimit gas.
        @ConfigProperty(defaultValue = "4") @Min(0) int inboundVerificationsPerSecond,
        @ConfigProperty(defaultValue = "2") @Min(0) int inboundVerificationsPerSecondPerChannel,
        @ConfigProperty(defaultValue = "1") @Min(0) int inboundVerificationsPerSecondPerSource,
        // Bundles built per second in reply to inbound streams: node-wide, per channel, and per source.
        @ConfigProperty(defaultValue = "20") @Min(0) int inboundBundleBuildsPerSecond,
        @ConfigProperty(defaultValue = "4") @Min(0) int inboundBundleBuildsPerSecondPerChannel,
        @ConfigProperty(defaultValue = "4") @Min(0) int inboundBundleBuildsPerSecondPerSource,
        // Longest a submitted bundle holds back further submissions for its channel that do not go beyond it; the hold
        // ends once committed state shows the submission landed.
        @ConfigProperty(defaultValue = "10s") Duration bundleSubmissionInFlightWindow,
        // The nodes take turns submitting a peer's bundle, so that normally one of them pays for it. The node of rank r
        // for a bundle waits r x bundleSubmissionStaggerStep, at most bundleSubmissionStaggerMax, and then submits the
        // bundle only if its effect has not landed yet. Ranks rotate with the bundle. A zero step or maximum turns the
        // wait off.
        @ConfigProperty(defaultValue = "3s") Duration bundleSubmissionStaggerStep,
        @ConfigProperty(defaultValue = "9s") Duration bundleSubmissionStaggerMax,
        // --- Queue monopolization protection (CLPR-3.5) ---
        @ConfigProperty(defaultValue = "50") @NetworkProperty
        int connectorQueueQuotaPct,

        // --- Verifier contract dispatch (CLPR-5.3) ---
        // A 126 KiB Hiero proof plus ABI arguments needs up to 40 gas per calldata byte, plus execution.
        // This also covers Ethereum mainnet verifyConfig with two 512-key sync committees (~2.2M gas).
        @ConfigProperty(defaultValue = "8000000") @NetworkProperty
        long verifierGasLimit,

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
        int manifestSubmissionDistinctTxnIds) {}
