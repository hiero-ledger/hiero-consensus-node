// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.contract.impl.exec.systemcontracts.ethereum.verify;

import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_BUNDLE_VERIFICATION_FAILED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.SUCCESS;
import static com.hedera.node.app.service.clpr.impl.verifier.ClprVerifierAbi.VERIFY_BUNDLE_RETURN;
import static com.hedera.node.app.service.clpr.impl.verifier.ClprVerifierAbi.absentMetadataTuple;
import static com.hedera.node.app.service.clpr.impl.verifier.ClprVerifierAbi.manifestStructTuple;
import static com.hedera.node.app.service.clpr.impl.verifier.ClprVerifierAbi.metadataTuple;
import static com.hedera.node.app.service.contract.impl.exec.systemcontracts.FullResult.ordinalRevertResult;
import static com.hedera.node.app.service.contract.impl.exec.systemcontracts.FullResult.successResult;
import static com.hedera.node.app.service.contract.impl.exec.systemcontracts.common.Call.PricedResult.gasOnly;
import static com.hedera.node.app.service.contract.impl.exec.systemcontracts.ethereum.verify.EthereumVerifierGas.BASE_GAS;
import static com.hedera.node.app.service.contract.impl.exec.systemcontracts.ethereum.verify.EthereumVerifierGas.gasRequirement;
import static com.hedera.node.app.service.contract.impl.exec.utils.FrameUtils.configOf;
import static java.util.Objects.requireNonNull;

import com.esaulpaugh.headlong.abi.Tuple;
import com.google.common.annotations.VisibleForTesting;
import com.hedera.hapi.node.state.clpr.ClprBundleContent;
import com.hedera.hapi.node.state.clpr.ClprEndpointManifest;
import com.hedera.hapi.node.state.clpr.ClprMessagePayload;
import com.hedera.hapi.node.state.clpr.ClprQueueMetadata;
import com.hedera.node.app.service.clpr.impl.verifier.ProofException;
import com.hedera.node.app.service.clpr.impl.verifier.ProvenQueueMetadata;
import com.hedera.node.app.service.clpr.impl.verifier.ethereum.EthereumSyncCommitteeProofVerifier;
import com.hedera.node.app.service.clpr.impl.verifier.ethereum.NativeBlsSignatureVerifier;
import com.hedera.node.app.service.clpr.impl.verifier.ethereum.VerifiedBundle;
import com.hedera.node.app.service.contract.impl.exec.gas.SystemContractGasCalculator;
import com.hedera.node.app.service.contract.impl.exec.systemcontracts.common.AbstractCall;
import com.hedera.node.app.service.contract.impl.hevm.HederaWorldUpdater;
import com.hedera.node.config.data.ClprConfig;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hyperledger.besu.evm.frame.MessageFrame;

/**
 * Implements {@code verifyBundle(bytes bundlePayload, bytes trustAnchor, bytes channelContext)} for the Ethereum verifier
 * system contract (EVM address {@code 0x171}).
 *
 * <p>The {@code bundlePayload} is the RLP-encoded sync-committee bundle payload, the
 * {@code trustAnchor} is the verifier's anchor (the trusted committee and its period), and the
 * {@code channelContext} is the channel's {@code channelId ‖ serviceAddress}, which the CLPR service stored when the
 * channel was completed; all three are passed to
 * {@link EthereumSyncCommitteeProofVerifier#verifyBundle(byte[], byte[], byte[],
 * EthereumSyncCommitteeProofVerifier.AnchorAgeLimit)}.
 * <p>
 * The Ethereum verifier proves the queue metadata via execution-layer storage proofs and computes any trust-anchor
 * rotation itself, so this call enforces two service-level invariants before returning:
 * <ul>
 *   <li>the relayed {@code metadata} must equal the Merkle-proven queue metadata, the bundle's messages must start
 *       after the peer's proven {@code ackedMessageId}, and the metadata is then scoped to the bundle's last message
 *       when the bundle stops before the peer's last queued message; and</li>
 *   <li>{@code new_trust_anchor} is set iff the payload carried a verified sync-committee rotation,
 *       and is always the verifier-computed successor anchor (never the relay's claim).</li>
 * </ul>
 *
 * <p>The gas requirement grows with the rotations and non-signer proofs the payload carries
 * ({@link EthereumVerifierGas}). It is counted with {@link EthereumSyncCommitteeProofVerifier#bundleWork}, which also
 * refuses a payload with too many rotations, and checked against the frame's remaining gas before any signature is
 * checked. The verifier then refuses a trust anchor that has not moved within {@code clpr.ethereumTrustAnchorMaxAge}
 * of the frame's consensus time, and records that time in a successor anchor.
 */
public class EthereumVerifyBundleCall extends AbstractCall {

    private static final Logger log = LogManager.getLogger(EthereumVerifyBundleCall.class);

    private final byte[] bundlePayload;
    private final byte[] trustAnchor;
    private final byte[] channelContext;

    public EthereumVerifyBundleCall(
            @NonNull final HederaWorldUpdater.Enhancement enhancement,
            @NonNull final SystemContractGasCalculator gasCalculator,
            @NonNull final byte[] bundlePayload,
            @NonNull final byte[] trustAnchor,
            @NonNull final byte[] channelContext) {
        super(gasCalculator, enhancement, true);
        this.bundlePayload = requireNonNull(bundlePayload);
        this.trustAnchor = requireNonNull(trustAnchor);
        this.channelContext = requireNonNull(channelContext);
    }

    @Override
    public boolean allowsStaticFrame() {
        return true;
    }

    @Override
    public @NonNull PricedResult execute(@NonNull final MessageFrame frame) {
        log.info(
                "[EthereumVerifier] verifyBundle ENTER: bundlePayload={} bytes, trustAnchor={} bytes",
                bundlePayload.length,
                trustAnchor.length);

        final var verifier = new EthereumSyncCommitteeProofVerifier(NativeBlsSignatureVerifier.INSTANCE);
        // Price the bundle by its rotations and non-signers before checking any signature. The enclosing system
        // contract only compares remaining gas to the requirement after execute() returns; checking first means an
        // underfunded frame fails with INSUFFICIENT_GAS before any signature is checked.
        final long gasRequirement;
        try {
            gasRequirement = gasRequirement(verifier.bundleWork(bundlePayload, trustAnchor));
        } catch (final ProofException e) {
            log.info("[EthereumVerifier] verifyBundle: bundle cannot be priced: {}", e.getMessage());
            return fail(BASE_GAS);
        } catch (final Exception e) {
            log.warn("[EthereumVerifier] verifyBundle: unexpected error pricing the bundle", e);
            return fail(BASE_GAS);
        }
        if (frame.getRemainingGas() < gasRequirement) {
            log.debug(
                    "[EthereumVerifier] verifyBundle: insufficient gas, remaining={} required={}",
                    frame.getRemainingGas(),
                    gasRequirement);
            return fail(gasRequirement);
        }

        final var ageLimit = new EthereumSyncCommitteeProofVerifier.AnchorAgeLimit(
                frame.getBlockValues().getTimestamp(),
                configOf(frame)
                        .getConfigData(ClprConfig.class)
                        .ethereumTrustAnchorMaxAge()
                        .toSeconds());
        final VerifiedBundle verified = runVerifier(verifier, ageLimit);
        if (verified == null) {
            return fail(gasRequirement);
        }

        // Manifest-only recovery bundle (spec §8.1.4): the verifier proved an endpoint manifest with empty
        // bundle content and no queue state. Accepted so the CLPR Service can apply the manifest update
        // out-of-band — no gRPC to any (stale) endpoint. Purely additive: normal bundles carry non-empty
        // content, and an empty-content bundle without a proven manifest falls through to the existing
        // missing-metadata failure path below.
        if (verified.bundleContentBytes().length == 0 && verified.newEndpointManifest() != null) {
            return manifestOnlySuccess(verified, gasRequirement);
        }

        final ClprBundleContent content = parseBundleContent(verified);
        if (content == null) {
            return fail(gasRequirement);
        }

        if (!relayedMetadataMatchesProven(content, verified.queueMetadata())) {
            return fail(gasRequirement);
        }

        if (!startsAfterAckedMessage(content, verified.queueMetadata())) {
            return fail(gasRequirement);
        }

        final ClprBundleContent scopedContent = scopeToLastMessage(content, verified.queueMetadata());

        final ClprBundleContent outContent = reconcileTrustAnchorRotation(scopedContent, verified);
        if (outContent == null) {
            return fail(gasRequirement);
        }

        // Surface the proof-verified endpoint manifest as a trailing return member.
        final ClprBundleContent finalContent = reconcileEndpointManifest(outContent, verified);
        return bundleSuccess(verified, finalContent, gasRequirement);
    }

    @VisibleForTesting
    @NonNull
    byte[] bundlePayload() {
        return bundlePayload.clone();
    }

    @VisibleForTesting
    @NonNull
    byte[] trustAnchor() {
        return trustAnchor.clone();
    }

    @VisibleForTesting
    @NonNull
    byte[] channelContext() {
        return channelContext.clone();
    }

    /**
     * Threads the proof-verified endpoint manifest onto the returned content (spec §4.9). The verifier-proven manifest
     * always wins — any relay claim is discarded, since the manifest is re-derived from the storage proof against the
     * authenticated state root. Absent when the bundle carried no manifest advance; the Step-1b version guard
     * downstream simply skips it.
     *
     * <p>When the proof carries no manifest, a {@code new_endpoint_manifest} in the relayed content is unproven and is
     * stripped: returning it would let a relay install arbitrary peer endpoints and CA certificates via Step 1b.
     */
    @NonNull
    private ClprBundleContent reconcileEndpointManifest(
            @NonNull final ClprBundleContent content, @NonNull final VerifiedBundle verified) {
        if (verified.newEndpointManifest() == null) {
            if (!content.hasNewEndpointManifest()) {
                return content;
            }
            log.warn("[EthereumVerifier] verifyBundle: discarding unproven relay-supplied new_endpoint_manifest");
            return content.copyBuilder()
                    .newEndpointManifest((ClprEndpointManifest) null)
                    .build();
        }
        return content.copyBuilder()
                .newEndpointManifest(verified.newEndpointManifest())
                .build();
    }

    /**
     * Runs the proof verifier under {@code ageLimit}. Returns the verified bundle, or {@code null} when the proof is
     * rejected or the verifier errors unexpectedly.
     */
    @Nullable
    private VerifiedBundle runVerifier(
            @NonNull final EthereumSyncCommitteeProofVerifier verifier,
            @NonNull final EthereumSyncCommitteeProofVerifier.AnchorAgeLimit ageLimit) {
        final VerifiedBundle verified;
        try {
            verified = verifier.verifyBundle(bundlePayload, trustAnchor, channelContext, ageLimit);
        } catch (final ProofException e) {
            log.info("[EthereumVerifier] verifyBundle: proof rejected: {}", e.getMessage());
            return null;
        } catch (final Exception e) {
            log.warn("[EthereumVerifier] verifyBundle: unexpected error", e);
            return null;
        }
        final byte[] nextAnchor = verified.nextTrustAnchor();
        log.info(
                "[EthereumVerifier] verifyBundle: verifier returned beaconBlockRoot={}, bundleContent={} bytes, provenMetadata={}, rotation={}",
                Bytes.wrap(verified.beaconBlockRoot32()),
                verified.bundleContentBytes().length,
                metadataSummary(verified.queueMetadata()),
                nextAnchor == null ? "none" : nextAnchor.length + " bytes");
        return verified;
    }

    /**
     * Parses the verifier's verbatim {@code ClprBundleContent} bytes. Returns {@code null} when they are not a valid
     * {@code ClprBundleContent}.
     */
    @Nullable
    private ClprBundleContent parseBundleContent(@NonNull final VerifiedBundle verified) {
        try {
            return ClprBundleContent.PROTOBUF.parseStrict(
                    Bytes.wrap(verified.bundleContentBytes()).toReadableSequentialData());
        } catch (final Exception e) {
            log.warn("[EthereumVerifier] verifyBundle: inner bytes are not a valid ClprBundleContent", e);
            return null;
        }
    }

    /**
     * Checks that the relayed {@code content.metadata()} equals the Merkle-proven queue state exactly — the relay
     * cannot be trusted to report the queue counters/running hashes, so they must match what the storage proofs proved.
     */
    private boolean relayedMetadataMatchesProven(
            @NonNull final ClprBundleContent content, @NonNull final ProvenQueueMetadata proven) {
        final ClprQueueMetadata metadata = content.metadata();
        if (metadata == null) {
            log.warn("[EthereumVerifier] verifyBundle: bundle content metadata is missing");
            return false;
        }
        if (metadata.nextMessageId() != proven.nextMessageId()
                || metadata.receivedMessageId() != proven.receivedMessageId()
                || metadata.status().protoOrdinal() != proven.status()
                || !metadata.sentRunningHash().equals(Bytes.wrap(proven.sentRunningHash()))
                || !metadata.receivedRunningHash().equals(Bytes.wrap(proven.receivedRunningHash()))) {
            log.warn(
                    "[EthereumVerifier] verifyBundle: bundle content metadata does not match proven queue state: content={}, proven={}",
                    metadataSummary(metadata),
                    metadataSummary(proven));
            return false;
        }
        log.info(
                "[EthereumVerifier] verifyBundle: bundle content parsed: messages={}, contentMetadata={}, claimedNewTrustAnchor={} bytes",
                content.messages().size(),
                metadataSummary(metadata),
                content.newTrustAnchor().length());
        return true;
    }

    /**
     * Checks that a bundle with messages starts after the peer's proven {@code ackedMessageId}: the peer has seen every
     * message up to it acknowledged, so a valid bundle never carries those again (verifier interface spec, section 3).
     * A bundle that proves no last-message slot ends at the peer's last queued message, {@code nextMessageId - 1}.
     */
    private static boolean startsAfterAckedMessage(
            @NonNull final ClprBundleContent content, @NonNull final ProvenQueueMetadata proven) {
        final int messageCount = content.messages().size();
        if (messageCount == 0) {
            return true;
        }
        final long lastMessageId =
                proven.lastBundleMessageId() == 0 ? proven.nextMessageId() - 1 : proven.lastBundleMessageId();
        final long firstMessageId = lastMessageId - messageCount + 1;
        if (firstMessageId > proven.ackedMessageId()) {
            return true;
        }
        log.info(
                "[EthereumVerifier] verifyBundle: bundle of {} messages starts at message {}, at or before the peer's"
                        + " acked message {}",
                messageCount,
                firstMessageId,
                proven.ackedMessageId());
        return false;
    }

    /**
     * Scopes the queue metadata of a bundle that stops before the peer's last queued message to the bundle's last
     * message.
     *
     * <p>The relayed metadata describes the peer's whole queue: {@code nextMessageId} and {@code sentRunningHash} are
     * the values after its last queued message. A bundle capped by {@code max_messages_per_bundle} or
     * {@code max_sync_bytes} ends at an earlier message {@code L}, and its proof carries the running-hash slot of
     * {@code L}. The CLPR Service places the bundle's messages before {@code nextMessageId} and checks them against
     * {@code sentRunningHash}, so both are replaced with their values as of {@code L}: {@code nextMessageId = L + 1}
     * and {@code sentRunningHash} = the proven running hash of {@code L}. The verifier has already bound the proven
     * slot to {@code L}. A bundle without messages, without that slot, or that ends at the peer's last queued message
     * keeps the peer's queue metadata.
     *
     * @return the content with its metadata as of the bundle's last message, or unchanged when there is nothing to
     * scope
     */
    @NonNull
    private static ClprBundleContent scopeToLastMessage(
            @NonNull final ClprBundleContent content, @NonNull final ProvenQueueMetadata proven) {
        final int messageCount = content.messages().size();
        if (messageCount == 0) {
            return content;
        }
        final long lastBundleMessageId = proven.lastBundleMessageId();
        if (lastBundleMessageId == 0) {
            log.info(
                    "[EthereumVerifier] verifyBundle: bundle of {} messages proves no last-message slot; keeping the"
                            + " peer's queue metadata",
                    messageCount);
            return content;
        }
        final long lastQueuedMessageId = proven.nextMessageId() - 1;
        if (lastBundleMessageId == lastQueuedMessageId) {
            return content;
        }
        log.info(
                "[EthereumVerifier] verifyBundle: bundle of {} messages stops at message {}, before the peer's last"
                        + " queued message {}",
                messageCount,
                lastBundleMessageId,
                lastQueuedMessageId);
        final ClprQueueMetadata metadata = requireNonNull(content.metadata());
        return content.copyBuilder()
                .metadata(metadata.copyBuilder()
                        .nextMessageId(lastBundleMessageId + 1)
                        .sentRunningHash(Bytes.wrap(proven.lastMessageRunningHash()))
                        .build())
                .build();
    }

    /**
     * Reconciles the trust anchor rotation provided by the verified bundle with the current bundle content.
     *
     * <p>When {@code verified.nextTrustAnchor()} is non-null the verifier has already confirmed both the
     * cryptographic proof and that the period has advanced; the content's claimed anchor (if any) must be the proven
     * successor, with or without the update time the verifier recorded in it, which a relay cannot know
     * ({@link EthereumSyncCommitteeProofVerifier#claimsAnchor}). When it is {@code null} (no proof, or the period has
     * not yet advanced) the content must not claim a rotation.
     */
    @Nullable
    private ClprBundleContent reconcileTrustAnchorRotation(
            @NonNull final ClprBundleContent content, @NonNull final VerifiedBundle verified) {
        final byte[] nextAnchor = verified.nextTrustAnchor();
        final byte[] nextAnchorId = verified.nextTrustAnchorId();
        if (nextAnchor == null || nextAnchorId == null) {
            if (content.newTrustAnchor().length() != 0) {
                log.warn("[EthereumVerifier] verifyBundle: content claims a rotation without a proven rotation");
                return null;
            }
            return content;
        }

        // Verifier confirmed the rotation — activate the proven successor anchor.
        final var provenAnchor = Bytes.wrap(nextAnchor);
        final var provenAnchorId = Bytes.wrap(nextAnchorId);
        if (content.newTrustAnchor().length() != 0
                && !EthereumSyncCommitteeProofVerifier.claimsAnchor(
                        content.newTrustAnchor().toByteArray(), nextAnchor)) {
            log.warn(
                    "[EthereumVerifier] verifyBundle: content new_trust_anchor differs from proven successor:"
                            + " claimed={} bytes, proven={} bytes",
                    content.newTrustAnchor().length(),
                    nextAnchor.length);
            return null;
        }
        if (content.newTrustAnchorId().length() != 0
                && !content.newTrustAnchorId().equals(provenAnchorId)) {
            log.warn(
                    "[EthereumVerifier] verifyBundle: content new_trust_anchor_id differs from proven successor;"
                            + " using the proven one: claimed=0x{}, proven=0x{}",
                    content.newTrustAnchorId().toHex(),
                    provenAnchorId.toHex());
        }
        return content.copyBuilder()
                .newTrustAnchor(provenAnchor)
                .newTrustAnchorId(provenAnchorId)
                .build();
    }

    @NonNull
    private PricedResult bundleSuccess(
            @NonNull final VerifiedBundle verified,
            @NonNull final ClprBundleContent outContent,
            final long gasRequirement) {
        final ClprQueueMetadata meta = outContent.metadataOrElse(ClprQueueMetadata.DEFAULT);
        // Source endpointManifestVersion from the PROVEN Channel slot (offset 15), never the relayed content:
        // a relay could otherwise inflate it to make the peer look up-to-date and suppress our manifest
        // re-pushes (spec §4.5, liveness).
        final Tuple metaTuple = metadataTuple(meta, verified.queueMetadata().endpointManifestVersion());
        if (metaTuple == null) {
            log.warn("[EthereumVerifier] verifyBundle: queue metadata is not ABI-encodable");
            return fail(gasRequirement);
        }
        final byte[][] messageBytes = outContent.messages().stream()
                .map(msg -> ClprMessagePayload.PROTOBUF.toBytes(msg).toByteArray())
                .toArray(byte[][]::new);
        final byte[] newTrustAnchor = outContent.newTrustAnchor().toByteArray();
        final byte[] newTrustAnchorId = outContent.newTrustAnchorId().toByteArray();
        final ClprEndpointManifest manifest = outContent.newEndpointManifestOrElse(ClprEndpointManifest.DEFAULT);
        log.info(
                "[EthereumVerifier] verifyBundle EXIT: SUCCESS beaconBlockRoot={} messages={} manifestVersion={}"
                        + " manifestEndpoints={}",
                Bytes.wrap(verified.beaconBlockRoot32()),
                messageBytes.length,
                manifest.version(),
                manifest.endpoints().size());
        // §4.2 Step 1b: append the extracted manifest as the 5th member (DEFAULT → version 0 = absent).
        final Tuple manifestTuple = manifestStructTuple(manifest);
        return gasOnly(
                successResult(
                        VERIFY_BUNDLE_RETURN.encode(
                                Tuple.of(metaTuple, messageBytes, newTrustAnchor, newTrustAnchorId, manifestTuple)),
                        gasRequirement),
                SUCCESS,
                false);
    }

    /**
     * Manifest-aware success return for a manifest-only recovery bundle (spec §8.1.4): the endpoint manifest with an
     * empty message set and, when the payload carried verified sync-committee rotations, the proven successor trust
     * anchor and its id. The rotations sit beside the delivery in the payload, not in its empty bundle content, so a
     * recovery bundle can still advance the anchor. Metadata is signalled absent via a zero {@code nextMessageId}
     * sentinel (a normal bundle's is always {@code >= 1}), which
     * {@link com.hedera.node.app.service.clpr.impl.verifier.EvmClprVerifier} decodes to a null metadata so
     * {@code ClprSubmitBundleHandler} takes its state-update-only path (applying the already-proven manifest and
     * anchor).
     */
    @NonNull
    private PricedResult manifestOnlySuccess(@NonNull final VerifiedBundle verified, final long gasRequirement) {
        final ClprEndpointManifest manifest = requireNonNull(verified.newEndpointManifest());
        final byte[] nextAnchor = verified.nextTrustAnchor();
        final byte[] nextAnchorId = verified.nextTrustAnchorId();
        final boolean rotated = nextAnchor != null && nextAnchorId != null;
        log.info(
                "[EthereumVerifier] verifyBundle EXIT: SUCCESS manifest-only recovery bundle beaconBlockRoot={}"
                        + " manifestVersion={} manifestEndpoints={} rotation={}",
                Bytes.wrap(verified.beaconBlockRoot32()),
                manifest.version(),
                manifest.endpoints().size(),
                rotated ? "trustAnchorId=0x" + Bytes.wrap(nextAnchorId).toHex() : "none");
        final Tuple absentMetadata = absentMetadataTuple();
        return gasOnly(
                successResult(
                        VERIFY_BUNDLE_RETURN.encode(Tuple.of(
                                absentMetadata,
                                new byte[0][],
                                rotated ? nextAnchor : new byte[0],
                                rotated ? nextAnchorId : new byte[0],
                                manifestStructTuple(manifest))),
                        gasRequirement),
                SUCCESS,
                false);
    }

    @NonNull
    private PricedResult fail(final long gasRequirement) {
        return gasOnly(
                ordinalRevertResult(CLPR_BUNDLE_VERIFICATION_FAILED, gasRequirement),
                CLPR_BUNDLE_VERIFICATION_FAILED,
                false);
    }

    @NonNull
    private static String metadataSummary(@NonNull final ClprQueueMetadata metadata) {
        return "nextMessageId=" + metadata.nextMessageId()
                + ", receivedMessageId=" + metadata.receivedMessageId()
                + ", status=" + metadata.status().protoOrdinal()
                + ", sentRunningHash=" + metadata.sentRunningHash()
                + ", receivedRunningHash=" + metadata.receivedRunningHash()
                + ", trustAnchorId=" + metadata.trustAnchorId();
    }

    @NonNull
    private static String metadataSummary(@NonNull final ProvenQueueMetadata metadata) {
        return "nextMessageId=" + metadata.nextMessageId()
                + ", receivedMessageId=" + metadata.receivedMessageId()
                + ", status=" + metadata.status()
                + ", sentRunningHash=" + Bytes.wrap(metadata.sentRunningHash())
                + ", receivedRunningHash=" + Bytes.wrap(metadata.receivedRunningHash())
                + ", ackedMessageId=" + metadata.ackedMessageId()
                + ", lastBundleMessageId=" + metadata.lastBundleMessageId()
                + ", lastMessageRunningHash=" + Bytes.wrap(metadata.lastMessageRunningHash());
    }
}
