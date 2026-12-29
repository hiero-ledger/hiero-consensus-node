// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.clpr.impl.verifier.ethereum;

import static com.hedera.node.app.service.clpr.impl.verifier.evm.ProofBytes.endpointManifestCommitmentSlot;
import static com.hedera.node.app.service.clpr.impl.verifier.evm.ProofBytes.leftPad32;

import com.hedera.hapi.node.state.clpr.ClprEndpointManifest;
import com.hedera.node.app.hapi.utils.MiscCryptoUtils;
import com.hedera.node.app.service.clpr.impl.verifier.ProofException;
import com.hedera.node.app.service.clpr.impl.verifier.ProvenQueueMetadata;
import com.hedera.node.app.service.clpr.impl.verifier.Rlp;
import com.hedera.node.app.service.clpr.impl.verifier.ethereum.BundlePayload.CommitteeRotation;
import com.hedera.node.app.service.clpr.impl.verifier.ethereum.BundlePayload.FinalizedExecution;
import com.hedera.node.app.service.clpr.impl.verifier.ethereum.BundlePayload.MessageDelivery;
import com.hedera.node.app.service.clpr.impl.verifier.ethereum.BundlePayload.NonSignerProof;
import com.hedera.node.app.service.clpr.impl.verifier.ethereum.BundlePayload.ServiceAccountProof;
import com.hedera.node.app.service.clpr.impl.verifier.ethereum.BundlePayload.SignedHeader;
import com.hedera.node.app.service.clpr.impl.verifier.ethereum.Ssz.SszMerkleBranch;
import com.hedera.node.app.service.clpr.impl.verifier.evm.ClprContractStorage;
import com.hedera.node.app.service.clpr.impl.verifier.evm.EvmAccount;
import com.hedera.node.app.service.clpr.impl.verifier.evm.RlpDecoder;
import com.hedera.pbj.runtime.ParseException;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Verifies Ethereum proofs via the consensus-layer light client protocol (sync committees, BLS aggregate signatures),
 * for the Gloas fork (EIP-7732) onwards:
 *
 * <ul>
 *   <li>{@link #verifyBundle} verifies a bundle proof against a known trust anchor: it advances the trusted sync
 *       committee through the bundle's rotations, authenticates the delivery's attested beacon header through a
 *       sync-committee BLS aggregate signature, follows the finality branch to a finalized header, and extends that
 *       trust down to the CLPR contract's execution-layer state via the execution block header and Merkle-Patricia
 *       Trie proofs — see its javadoc for the verification steps.</li>
 *   <li>{@link #verifyConfigPayload} bootstraps the initial trust anchor from a light-client bootstrap and a signed
 *       update: it opens both committees against their beacon state roots, requires their aggregate keys to be valid
 *       BLS public keys, and checks that the current committee signed the update. The bootstrap header itself is not
 *       authenticated; the approving party is the trust gate — see its javadoc for the trust model. It then proves the
 *       peer's endpoint manifest under that anchor, through the same chain of proofs as a bundle.</li>
 * </ul>
 *
 * <p>This class is the orchestration layer. The wire formats are decoded by {@link PayloadDecoder} into typed object
 * graphs ({@link BundlePayload}, {@link PeerLedgerConfigPayload}) and the anchor by {@link TrustAnchor}; SSZ hashing
 * and Merkle-branch math live in {@link Ssz}; MPT proof and account decoding live in the shared {@code verifier.evm}
 * package. This class reads the decoded graph and performs the trust decisions (supermajority, non-signer membership,
 * BLS, branch and MPT verification).
 *
 * <p>The trust anchor holds the committees of two consecutive periods, {@code P} and {@code P + 1} (see
 * {@link TrustAnchor}). A delivery's signature slot selects which of them signed it. A rotation carries no signature
 * slot, so it is always signed by the committee of {@code P + 1}; it proves the committee of {@code P + 2}. The CLPR
 * service contract address and the channel id come from the {@code channelContext}, which the
 * CLPR service stored for the channel when it was completed, so the relay cannot choose which contract or channel the
 * storage proofs are for. The contract's code hash is pinned in the anchor, so the proven account must carry it.
 *
 * <p>Scope note: the anchor pins one fork version, so a hard fork that changes it requires a configuration update.
 */
public final class EthereumSyncCommitteeProofVerifier {

    private static final Logger log = LogManager.getLogger(EthereumSyncCommitteeProofVerifier.class);

    /**
     * Length of the channel id that opens {@code channelContext}, which the CLPR service stores as
     * {@code channelId (32) ‖ serviceAddress (20)}.
     */
    private static final int CHANNEL_ID_LENGTH = 32;

    /**
     * Length of the service contract address that closes {@code channelContext}.
     */
    private static final int SERVICE_ADDRESS_LENGTH = 20;

    /**
     * Index of {@code stateRoot} in an RLP-encoded EVM block header.
     */
    private static final int BLOCK_HEADER_INDEX_STATE_ROOT = 3;

    private final BlsSignatureVerifier blsVerifier;

    /**
     * The CLPR service account a {@link ServiceAccountProof} authenticated.
     *
     * @param beaconBlockRoot32 the attested header's {@code hash_tree_root}
     * @param account           the proven account, whose storage root the slot proofs are checked against
     */
    private record AuthenticatedAccount(
            @NonNull byte[] beaconBlockRoot32, @NonNull EvmAccount account) {}

    /**
     * The consensus time a bundle is verified at, and the longest the channel's trust anchor may have gone without
     * moving. See {@link #verifyBundle(byte[], byte[], byte[], AnchorAgeLimit)}.
     *
     * @param consensusSeconds the consensus time of the verification, in seconds since the epoch
     * @param maxAgeSeconds    the longest, in seconds, an anchor may go without this ledger setting it
     */
    public record AnchorAgeLimit(long consensusSeconds, long maxAgeSeconds) {}

    /**
     * The signature work of verifying a bundle, counted from its shape alone so a caller can price the bundle before
     * any signature is checked.
     *
     * @param rotations  the committee rotations; each is one BLS aggregate signature check and one committee key check,
     *                   and the delivery is one more aggregate signature check
     * @param nonSigners the non-signer proofs of the rotations and the delivery; each is a key check, a key subtraction
     *                   and a membership branch
     */
    public record BundleWork(int rotations, int nonSigners) {}

    public EthereumSyncCommitteeProofVerifier(@NonNull final BlsSignatureVerifier blsVerifier) {
        this.blsVerifier = Objects.requireNonNull(blsVerifier, "blsVerifier");
    }

    /**
     * Decodes and verifies a bundle payload, returning the attested beacon block root, the (verbatim)
     * protobuf-serialized {@code ClprBundleContent} bytes, the proven queue metadata, the proven endpoint manifest
     * update, if any, and — when the payload carries rotations — the successor trust anchor.
     *
     * <p>Verification steps:
     * <ol>
     *   <li>For each rotation, in order: verify the attested header's signature under the anchor's next committee;
     *       verify the finality branch to a finalized header in the same period; verify the branch of the committee
     *       after it in the attested state root; then slide the anchor by one period.</li>
     *   <li>Verify the delivery's attested header signature under the committee of its signature slot's period, which
     *       must be one of the two the anchor trusts after the rotations, and its finality branch to a finalized
     *       header.</li>
     *   <li>Verify the execution block hash ({@code keccak256(blockHeaderRlp)}) against the finalized header's
     *       {@code bodyRoot} and read the execution state root from that block header.</li>
     *   <li>Verify the MPT account proof of the CLPR service contract against the execution state root, require its
     *       code hash to be the pinned one, verify the Channel slot proofs against its storage root, and decode the
     *       queue metadata.</li>
     *   <li>Verify the endpoint-manifest update, if the bundle carries one.</li>
     * </ol>
     *
     * <p>This form applies no age limit to the anchor, and a successor anchor keeps the anchor's update time: it is
     * for checking proofs offline. The verifier system contract uses
     * {@link #verifyBundle(byte[], byte[], byte[], AnchorAgeLimit)}.
     *
     * @param bundlePayload  the RLP-encoded bundle payload {@code [ [rotation...], delivery ]}
     * @param trustAnchor    the {@link TrustAnchor} encoding
     * @param channelContext {@code channelId (32) ‖ serviceAddress (20)}
     * @return the verified bundle
     * @throws ProofException if decoding fails or any verification step is violated
     */
    @NonNull
    public VerifiedBundle verifyBundle(
            @NonNull final byte[] bundlePayload,
            @NonNull final byte[] trustAnchor,
            @NonNull final byte[] channelContext) {
        return verifyBundleWithin(bundlePayload, trustAnchor, channelContext, null);
    }

    /**
     * As {@link #verifyBundle(byte[], byte[], byte[])}, but first refuses a trust anchor that has not moved within
     * {@code ageLimit}, and records the verification's consensus time in a successor anchor. This is the form the
     * verifier system contract uses.
     *
     * <p>The committees an anchor trusts sign for two periods only; a validator that has since exited the beacon chain
     * can sell its key at no risk, and enough such keys of an old committee would sign a forged rotation, or a forged
     * delivery, that this anchor still accepts. So the anchor records the consensus time at which this ledger last set
     * it, and a bundle is refused when that time is unknown (zero) or more than {@code maxAgeSeconds} before the
     * bundle's consensus time. An honest channel moves its anchor at least every other period (about 55 hours on
     * mainnet) while it carries traffic, so the limit only refuses a channel that has been idle for longer; such a
     * channel must be configured again from a recent light-client bootstrap.
     *
     * @param ageLimit the verification's consensus time and the longest an anchor may go without moving
     * @throws ProofException if the anchor is too old, or as {@link #verifyBundle(byte[], byte[], byte[])}
     */
    @NonNull
    public VerifiedBundle verifyBundle(
            @NonNull final byte[] bundlePayload,
            @NonNull final byte[] trustAnchor,
            @NonNull final byte[] channelContext,
            @NonNull final AnchorAgeLimit ageLimit) {
        return verifyBundleWithin(
                bundlePayload, trustAnchor, channelContext, Objects.requireNonNull(ageLimit, "ageLimit"));
    }

    /**
     * Verifies a bundle, refusing an anchor older than {@code ageLimit} unless it is {@code null}.
     */
    @NonNull
    private VerifiedBundle verifyBundleWithin(
            @NonNull final byte[] bundlePayload,
            @NonNull final byte[] trustAnchor,
            @NonNull final byte[] channelContext,
            @Nullable final AnchorAgeLimit ageLimit) {
        Objects.requireNonNull(bundlePayload, "bundlePayload");
        Objects.requireNonNull(trustAnchor, "trustAnchor");
        Objects.requireNonNull(channelContext, "channelContext");
        log.debug(
                "EthSyncCommitteeProofVerifier.verifyBundle ENTER: bundlePayload={} bytes, trustAnchor={} bytes",
                bundlePayload.length,
                trustAnchor.length);

        final TrustAnchor currentAnchor = TrustAnchor.decode(trustAnchor);
        if (ageLimit != null) {
            requireRecentlyMoved(currentAnchor, ageLimit);
        }
        validateChannelContext(channelContext);
        final byte[] channelId32 = Arrays.copyOf(channelContext, CHANNEL_ID_LENGTH);
        final byte[] serviceAddress20 = Arrays.copyOfRange(channelContext, CHANNEL_ID_LENGTH, channelContext.length);
        final BundlePayload bundle = PayloadDecoder.decodeBundle(bundlePayload, currentAnchor.preset());
        try {
            return verifyDecodedBundle(
                    bundle,
                    currentAnchor,
                    channelId32,
                    serviceAddress20,
                    ageLimit == null ? currentAnchor.updatedAtSeconds() : ageLimit.consensusSeconds());
        } catch (final ProofException e) {
            throw EthProofs.withContext(describeBundleRejection(bundle, currentAnchor), e);
        }
    }

    /**
     * Counts the rotations and non-signer proofs of a bundle payload without checking any signature, so the caller can
     * price the bundle first. Every non-signer proof counts, including ones verification would reject, so padding a
     * bundle only raises its price. This decodes the payload as {@link #verifyBundle} does, so a payload it rejects is
     * one verification would reject too; in particular one with more than {@link PayloadDecoder#MAX_ROTATIONS}
     * rotations.
     *
     * @param bundlePayload the RLP-encoded bundle payload
     * @param trustAnchor   the {@link TrustAnchor} encoding, whose preset fixes the committee size
     * @return the rotations and non-signer proofs verification checks
     * @throws ProofException if the anchor or the payload is malformed
     */
    @NonNull
    public BundleWork bundleWork(@NonNull final byte[] bundlePayload, @NonNull final byte[] trustAnchor) {
        Objects.requireNonNull(bundlePayload, "bundlePayload");
        Objects.requireNonNull(trustAnchor, "trustAnchor");
        final BundlePayload bundle = PayloadDecoder.decodeBundle(
                bundlePayload, TrustAnchor.decode(trustAnchor).preset());
        int nonSigners = bundle.delivery()
                .serviceAccount()
                .signedHeader()
                .nonSignerProofs()
                .size();
        for (final CommitteeRotation rotation : bundle.rotations()) {
            nonSigners += rotation.signedHeader().nonSignerProofs().size();
        }
        return new BundleWork(bundle.rotations().size(), nonSigners);
    }

    /**
     * Whether a relay's claimed successor anchor names the one {@link #verifyBundle} proved: the same bytes, or the
     * same anchor without the update time, which a relay cannot know because it is the consensus time of the
     * verification.
     *
     * @param claimedAnchor the anchor the relay claimed
     * @param provenAnchor  the successor anchor a verification returned
     * @return whether the claim names the proven anchor
     */
    public static boolean claimsAnchor(@NonNull final byte[] claimedAnchor, @NonNull final byte[] provenAnchor) {
        if (Arrays.equals(claimedAnchor, provenAnchor)) {
            return true;
        }
        try {
            return Arrays.equals(
                    claimedAnchor,
                    TrustAnchor.decode(provenAnchor).withUpdatedAt(0L).encode());
        } catch (final ProofException e) {
            return false;
        }
    }

    /**
     * Requires {@code anchor} to have been set by this ledger no more than {@code ageLimit.maxAgeSeconds()} before
     * {@code ageLimit.consensusSeconds()}.
     *
     * @throws ProofException if the anchor records no update time, or an older one
     */
    private static void requireRecentlyMoved(
            @NonNull final TrustAnchor anchor, @NonNull final AnchorAgeLimit ageLimit) {
        final long updatedAt = anchor.updatedAtSeconds();
        if (updatedAt == 0L) {
            throw EthProofs.fail("trust anchor of period " + anchor.period()
                    + " records no update time; the channel must be configured again");
        }
        // An update time past 2^63 reads as negative and so as too old; one in the future (a query run before the
        // consensus time that set it) is not refused.
        final long age = ageLimit.consensusSeconds() - updatedAt;
        if (updatedAt < 0 || age > ageLimit.maxAgeSeconds()) {
            throw EthProofs.fail("trust anchor of period " + anchor.period() + " was last set at consensus second "
                    + Long.toUnsignedString(updatedAt) + ", more than " + ageLimit.maxAgeSeconds()
                    + " seconds before " + ageLimit.consensusSeconds()
                    + "; the channel must be configured again from a recent bootstrap");
        }
    }

    /**
     * Decodes and verifies a sync-committee config payload and the peer's endpoint-manifest proof, returning the
     * advertised ledger configuration with the initial trust anchor, and the proven endpoint manifest.
     *
     * <p>The payload carries a light-client bootstrap and a signed update. The verifier opens the current committee
     * under the anchor header's state root, opens the next committee under the update header's state root, requires
     * both aggregate keys to be valid BLS public keys, and checks that the current committee signed the update header,
     * which lies in the anchor header's period. The anchor then trusts both committees from the anchor header's period
     * on, pins the service contract's code hash, and takes the preset from the committee size.
     *
     * <p>The endpoint-manifest proof is verified under that anchor as a bundle delivery is, without the Channel slots:
     * the committee of its signature slot's period signed its attested header, whose state names a finalized header;
     * the execution state of that finalized block holds the CLPR service account at the configured service address,
     * with the pinned code hash; and the account's manifest commitment slot holds {@code keccak256(manifestPreimage)}.
     * The manifest must be of version 1 or later and bound to the configured service address. An empty proof yields the
     * uninitialized manifest (version 0, no endpoints), as the Solidity verifier does; the first bundle that carries a
     * manifest then installs it.
     *
     * <p>Time window: the anchor trusts only the committees of the anchor header's period P and of P+1, so the
     * endpoint-manifest proof must be signed by the end of P+1. It is built from the peer's latest finality update (a
     * non-archive execution node proves accounts only at recent blocks), so it must be built by then too: on mainnet,
     * where a period is 8192 slots of 12 seconds (about 27.3 hours), within about 27 to 55 hours of the anchor header,
     * depending on where in P that header lies. A later proof is rejected because the trust anchor does not trust its
     * signing period.
     *
     * <p>Trust model: the anchor header is not authenticated against Ethereum, so the committees vouch only for each
     * other. The party approving the configuration update must check that the anchor header, the preset,
     * {@code genesisValidatorsRoot}, {@code forkVersion} and the code hash match the intended Ethereum network and
     * contract. Steady-state authentication begins with the first bundle, whose sync-aggregate signature is verified
     * against these now-trusted committees. The endpoint manifest is only as trustworthy as these committees.
     *
     * @param configPayload         the protobuf {@code EthereumPosLedgerConfigurationPayload}
     * @param endpointManifestProof the RLP-encoded {@link ConfigManifestProof}, or empty
     * @throws ProofException if decoding fails or any check is violated
     */
    @NonNull
    public VerifiedConfig verifyConfigPayload(
            @NonNull final byte[] configPayload, @NonNull final byte[] endpointManifestProof) {
        return verifyConfigPayload(configPayload, endpointManifestProof, 0L);
    }

    /**
     * As {@link #verifyConfigPayload(byte[], byte[])}, but records {@code consensusSeconds} in the initial trust anchor
     * as the time this ledger set it, which {@link #verifyBundle(byte[], byte[], byte[], AnchorAgeLimit)} measures the
     * anchor's age from. This is the form the verifier system contract uses.
     *
     * @param consensusSeconds the consensus time of the verification, in seconds since the epoch; 0 records none
     */
    @NonNull
    public VerifiedConfig verifyConfigPayload(
            @NonNull final byte[] configPayload,
            @NonNull final byte[] endpointManifestProof,
            final long consensusSeconds) {
        Objects.requireNonNull(configPayload, "configPayload");
        Objects.requireNonNull(endpointManifestProof, "endpointManifestProof");
        log.info(
                "EthSyncCommitteeProofVerifier.verifyConfigPayload ENTER: {} bytes, endpointManifestProof={} bytes",
                configPayload.length,
                endpointManifestProof.length);

        final PeerLedgerConfigPayload payload = PayloadDecoder.decodeConfig(configPayload);
        final SyncCommitteePreset preset = payload.preset();
        final BeaconHeader anchorHeader = payload.anchorHeader();
        if (payload.slot() != anchorHeader.slot()) {
            throw EthProofs.fail("configPayload slot " + Long.toUnsignedString(payload.slot())
                    + " is not the anchor header slot " + Long.toUnsignedString(anchorHeader.slot()));
        }
        final long period = preset.periodOf(anchorHeader.slot());
        requirePeriod(payload.updateHeader().slot(), period, preset, "update header slot");
        final SyncCommittee currentCommittee = payload.current().toSyncCommittee();
        verifyCommitteeBranch(
                currentCommittee,
                payload.currentBranch(),
                Gloas.CURRENT_SYNC_COMMITTEE,
                anchorHeader,
                "current sync committee");
        final SyncCommittee nextCommittee = payload.next().toSyncCommittee();
        verifyCommitteeBranch(
                nextCommittee,
                payload.nextBranch(),
                Gloas.NEXT_SYNC_COMMITTEE,
                payload.updateHeader(),
                "next sync committee");
        requireValidAggregatePubkey(currentCommittee.decompressAggregatePubkey(), "current sync committee");
        requireValidAggregatePubkey(nextCommittee.decompressAggregatePubkey(), "next sync committee");
        final TrustAnchor initialAnchor = new TrustAnchor(
                preset,
                payload.genesisValidatorsRoot32(),
                payload.forkVersion4(),
                period,
                currentCommittee,
                nextCommittee,
                payload.codeHash32(),
                consensusSeconds);
        verifyUpdateSignature(payload, initialAnchor);
        final ClprEndpointManifest endpointManifest = verifyConfigEndpointManifest(
                endpointManifestProof,
                initialAnchor,
                payload.ledgerConfiguration().serviceAddress().toByteArray());

        final var ledgerCfg = payload.ledgerConfiguration()
                .copyBuilder()
                .initialTrustAnchor(Bytes.wrap(initialAnchor.encode()))
                .initialTrustAnchorId(Bytes.wrap(initialAnchor.id()))
                .build();
        // The anchor header is not authenticated (see the trust model above), so record what the approver accepted.
        log.info(
                "EthSyncCommitteeProofVerifier.verifyConfigPayload EXIT: SUCCESS chainId={} preset={} period={}"
                        + " anchorSlot={} anchorHeaderRoot=0x{} genesisValidatorsRoot=0x{} forkVersion=0x{}"
                        + " codeHash=0x{} endpointManifestVersion={}",
                ledgerCfg::chainId,
                () -> preset,
                initialAnchor::period,
                () -> Long.toUnsignedString(anchorHeader.slot()),
                () -> HexFormat.of().formatHex(anchorHeader.hashTreeRoot()),
                () -> HexFormat.of().formatHex(initialAnchor.genesisValidatorsRoot32()),
                () -> HexFormat.of().formatHex(initialAnchor.forkVersion4()),
                () -> HexFormat.of().formatHex(initialAnchor.codeHash32()),
                endpointManifest::version);
        return new VerifiedConfig(ledgerCfg, payload.slot(), endpointManifest);
    }

    private static void validateChannelContext(final byte[] channelContext) {
        if (channelContext.length != CHANNEL_ID_LENGTH + SERVICE_ADDRESS_LENGTH) {
            throw EthProofs.fail("channelContext must be " + (CHANNEL_ID_LENGTH + SERVICE_ADDRESS_LENGTH)
                    + " bytes (channelId ‖ serviceAddress), got " + channelContext.length);
        }
    }

    /**
     * Verifies a decoded bundle under {@code currentAnchor}.
     *
     * @param updatedAtSeconds the update time to record in the successor anchor, when the bundle rotates
     */
    @NonNull
    private VerifiedBundle verifyDecodedBundle(
            @NonNull final BundlePayload bundle,
            @NonNull final TrustAnchor currentAnchor,
            @NonNull final byte[] channelId32,
            @NonNull final byte[] serviceAddress20,
            final long updatedAtSeconds) {
        // --- Advance the trusted committee through the rotations -----
        final TrustAnchor anchor = verifyRotations(bundle.rotations(), currentAnchor);

        // --- Authenticate the chain down to the CLPR contract account -----
        final MessageDelivery delivery = bundle.delivery();
        final ServiceAccountProof serviceAccount = delivery.serviceAccount();
        final AuthenticatedAccount authenticated = authenticateServiceAccount(serviceAccount, anchor, serviceAddress20);
        final byte[] beaconBlockRoot32 = authenticated.beaconBlockRoot32();
        final EvmAccount provenAccount = authenticated.account();

        // --- Prove the queue metadata and the bundle's last message -----
        // A bundle with no queue storage proof simply has no queue metadata — the all-zero absent sentinel
        // (nextMessageId == 0). It is decoded and treated as any other bundle; the §8.1.4 invariant is enforced after
        // the manifest step below.
        final ProvenQueueMetadata queueMetadata;
        if (delivery.storageProof().isEmpty()) {
            log.debug("EthSyncCommitteeProofVerifier: no queue storage proof; queue metadata is absent");
            queueMetadata = ProvenQueueMetadata.absent();
        } else {
            queueMetadata = proveQueueMetadata(delivery.storageProof(), provenAccount, channelId32);
        }

        // --- Endpoint-manifest update (spec §4.9), if the bundle carries one -----
        // Verified against the SAME proven account storage root as the queue metadata. Null when absent.
        final ClprEndpointManifest newEndpointManifest = verifyEndpointManifestProof(
                delivery.manifestPreimage(), delivery.manifestStorageProof(), provenAccount, serviceAddress20);

        // A bundle must carry SOMETHING: queue metadata, message content, or a manifest advance. When both the
        // queue metadata and the content are absent, the bundle MUST carry a manifest advance (spec §8.1.4);
        // otherwise it is empty/meaningless and verification fails.
        if (delivery.storageProof().isEmpty() && delivery.bundleContent().length == 0 && newEndpointManifest == null) {
            throw EthProofs.fail("bundle has no queue metadata, no content, and no endpoint-manifest advance");
        }

        // --- Trust anchor rotation -----
        final boolean rotated = !bundle.rotations().isEmpty();
        log.debug(
                "EthSyncCommitteeProofVerifier.verifyBundle EXIT: SUCCESS beaconBlockRoot=0x{}, rotations={}, period={},"
                        + " signatureSlot={}, attestedSlot={}, finalizedSlot={}",
                () -> HexFormat.of().formatHex(beaconBlockRoot32),
                () -> bundle.rotations().size(),
                anchor::period,
                () -> Long.toUnsignedString(serviceAccount.signatureSlot()),
                () -> Long.toUnsignedString(
                        serviceAccount.signedHeader().attestedHeader().slot()),
                () -> Long.toUnsignedString(
                        serviceAccount.finalizedExecution().finalizedHeader().slot()));
        return VerifiedBundle.builder()
                .beaconBlockRoot32(beaconBlockRoot32)
                .bundleContentBytes(delivery.bundleContent())
                .queueMetadata(queueMetadata)
                .nextTrustAnchor(
                        rotated ? anchor.withUpdatedAt(updatedAtSeconds).encode() : null)
                .nextTrustAnchorId(rotated ? anchor.id() : null)
                .newEndpointManifest(newEndpointManifest)
                .build();
    }

    /**
     * Describes the decoded bundle for a rejection message: the anchor it was verified against and the delivery's
     * slots.
     */
    @NonNull
    private static String describeBundleRejection(
            @NonNull final BundlePayload bundle, @NonNull final TrustAnchor anchor) {
        final ServiceAccountProof serviceAccount = bundle.delivery().serviceAccount();
        return "bundle rejected (anchorPeriod=" + anchor.period()
                + ", preset=" + anchor.preset()
                + ", rotations=" + bundle.rotations().size()
                + ", signatureSlot=" + Long.toUnsignedString(serviceAccount.signatureSlot())
                + ", attestedSlot="
                + Long.toUnsignedString(
                        serviceAccount.signedHeader().attestedHeader().slot())
                + ", finalizedSlot="
                + Long.toUnsignedString(
                        serviceAccount.finalizedExecution().finalizedHeader().slot())
                + ")";
    }

    /**
     * Verifies the rotations in order, each under the anchor the previous one produced, and returns the anchor trusted
     * after the last one ({@code anchor} itself when there are none).
     *
     * @throws ProofException if any rotation fails to verify
     */
    @NonNull
    private TrustAnchor verifyRotations(
            @NonNull final List<CommitteeRotation> rotations, @NonNull final TrustAnchor anchor) {
        TrustAnchor trusted = anchor;
        for (final CommitteeRotation rotation : rotations) {
            trusted = verifyRotation(rotation, trusted);
        }
        return trusted;
    }

    /**
     * Verifies one committee rotation under {@code anchor}, which trusts periods {@code P} and {@code P + 1}, and
     * returns the anchor that trusts periods {@code P + 1} and {@code P + 2}.
     *
     * <p>The rotation is an update of period {@code P + 1}: its attested header lies in that period and is signed by
     * the anchor's next committee (see {@link CommitteeRotation}), and its beacon state proves the committee of
     * {@code P + 2}, whose aggregate key must be a valid BLS public key. Like the light-client protocol, a next committee is adopted only from an update whose finalized
     * header lies in the attested header's period, so the committee is taken from finalized state.
     *
     * @throws ProofException if any step is violated
     */
    @NonNull
    private TrustAnchor verifyRotation(@NonNull final CommitteeRotation rotation, @NonNull final TrustAnchor anchor) {
        final SyncCommitteePreset preset = anchor.preset();
        final long rotationPeriod = anchor.period() + 1;
        final BeaconHeader attestedHeader = rotation.signedHeader().attestedHeader();
        requirePeriod(attestedHeader.slot(), rotationPeriod, preset, "rotation attested header slot");
        verifySignedHeader(rotation.signedHeader(), anchor.next(), anchor);
        final BeaconHeader finalizedHeader = rotation.finalizedHeader();
        verifyFinality(finalizedHeader, rotation.finalityBranch(), attestedHeader);
        requirePeriod(finalizedHeader.slot(), rotationPeriod, preset, "rotation finalized header slot");

        // The beacon state commits to the committee's compressed aggregate; the wire carries it uncompressed.
        final SyncCommittee committeeAfterNext = new SyncCommittee(
                rotation.nextCommittee().pubkeysRoot32(),
                G1Compression.compress(rotation.nextCommittee().aggregatePubkey128(), "nextCommittee.aggregatePubkey"));
        verifyCommitteeBranch(
                committeeAfterNext,
                rotation.nextCommitteeBranch(),
                Gloas.NEXT_SYNC_COMMITTEE,
                attestedHeader,
                "next sync committee");
        requireValidAggregatePubkey(rotation.nextCommittee().aggregatePubkey128(), "next sync committee");
        log.info(
                "EthSyncCommitteeProofVerifier: rotation verified: periods {}-{} -> {}-{}, attestedSlot={},"
                        + " finalizedSlot={}, committee of period {} pubkeysRoot=0x{}",
                anchor.period(),
                rotationPeriod,
                rotationPeriod,
                rotationPeriod + 1,
                Long.toUnsignedString(attestedHeader.slot()),
                Long.toUnsignedString(finalizedHeader.slot()),
                rotationPeriod + 1,
                HexFormat.of().formatHex(committeeAfterNext.pubkeysRoot32()));
        return anchor.rotatedTo(committeeAfterNext);
    }

    /**
     * Requires a committee's aggregate key to be a valid BLS public key: in the prime-order subgroup and not the
     * identity. The BLS check also validates the aggregate on every signature, but a trust anchor holding an invalid
     * one would reject every later bundle, so the key is refused before it enters the anchor.
     *
     * @param aggregatePubkey128 the aggregate key, a 128-byte EIP-2537 G1 point of the curve
     * @param name               the committee's name in the failure message
     * @throws ProofException if the key is not valid, naming it in the compressed form a beacon node reports
     */
    private void requireValidAggregatePubkey(@NonNull final byte[] aggregatePubkey128, @NonNull final String name) {
        if (!blsVerifier.validatePubkeys(List.of(aggregatePubkey128))) {
            final byte[] aggregatePubkey48 = G1Compression.compress(aggregatePubkey128, name + " aggregate pubkey");
            throw EthProofs.fail(name + " aggregate pubkey 0x" + HexFormat.of().formatHex(aggregatePubkey48)
                    + " is not a valid BLS public key");
        }
    }

    /**
     * Verifies a signature slot and returns the committee that signed: the slot follows the attested slot, its period
     * is one of the two the anchor trusts, and it is at most one period after the attested header's. The attested
     * header may lie in the previous period: a header attested in the last slot of a period is signed in the first
     * slot of the next.
     *
     * @throws ProofException if any check fails
     */
    @NonNull
    private static SyncCommittee verifySignatureSlot(
            final long signatureSlot, @NonNull final BeaconHeader attestedHeader, @NonNull final TrustAnchor anchor) {
        if (Long.compareUnsigned(signatureSlot, attestedHeader.slot()) <= 0) {
            throw EthProofs.fail("signature slot " + Long.toUnsignedString(signatureSlot)
                    + " is not after the attested header slot " + Long.toUnsignedString(attestedHeader.slot()));
        }
        final long signingPeriod = anchor.preset().periodOf(signatureSlot);
        final SyncCommittee signer = anchor.committeeFor(signingPeriod);
        // The relay picks the signature slot, which is not signed. Honest committees sign the current head, so a
        // header is signed at most one period after its own.
        final long attestedPeriod = anchor.preset().periodOf(attestedHeader.slot());
        if (signingPeriod > attestedPeriod + 1) {
            throw EthProofs.fail("signature slot " + Long.toUnsignedString(signatureSlot) + " is in period "
                    + signingPeriod + ", more than one period after the attested header slot "
                    + Long.toUnsignedString(attestedHeader.slot()) + " in period " + attestedPeriod);
        }
        log.debug(
                "EthSyncCommitteeProofVerifier: signature slot {} is in period {}; signer is the anchor's {} committee"
                        + " (anchor periods {}-{})",
                () -> Long.toUnsignedString(signatureSlot),
                () -> signingPeriod,
                () -> signingPeriod == anchor.period() ? "current" : "next",
                anchor::period,
                () -> anchor.period() + 1);
        return signer;
    }

    /**
     * Verifies that {@code committee} signed the attested header: at least 2/3 of the committee participated, every
     * non-signer key is a committee member, and the BLS aggregate signature of the participants verifies over the
     * header's sync-committee signing root. The caller has checked that {@code committee} signs for the period of the
     * signature.
     *
     * @return the attested header's {@code hash_tree_root}
     * @throws ProofException if any check fails
     */
    @NonNull
    private byte[] verifySignedHeader(
            @NonNull final SignedHeader signedHeader,
            @NonNull final SyncCommittee committee,
            @NonNull final TrustAnchor anchor) {
        final SyncAggregate syncAggregate = signedHeader.syncAggregate();
        requireSupermajority(syncAggregate, anchor.preset());
        final List<byte[]> nonSignerPubkeys =
                verifyNonSigners(signedHeader.nonSignerProofs(), syncAggregate, committee, anchor.preset());
        return verifyAggregateSignature(
                signedHeader.attestedHeader(), syncAggregate, committee, nonSignerPubkeys, anchor);
    }

    /**
     * Authenticates the non-signers' keys against the committee's {@code pubkeysRoot}. The j-th proof belongs to the
     * j-th clear participation bit, and its branch is folded along that member's committee index, so only the key the
     * beacon state holds at that index verifies.
     *
     * <p>This check is mandatory: the BLS check subtracts the non-signers from the committee aggregate, so without it
     * a relay could pass {@code aggregate − K} as a "non-signer" and have a signature by a key {@code K} it controls
     * accepted.
     *
     * @return the non-signers' uncompressed keys, in committee order
     * @throws ProofException if the proof count does not match the clear bits or any proof does not verify
     */
    @NonNull
    private static List<byte[]> verifyNonSigners(
            @NonNull final List<NonSignerProof> nonSignerProofs,
            @NonNull final SyncAggregate syncAggregate,
            @NonNull final SyncCommittee committee,
            @NonNull final SyncCommitteePreset preset) {
        final int nonSignerCount = preset.committeeSize() - syncAggregate.participantCount();
        if (nonSignerProofs.size() != nonSignerCount) {
            throw EthProofs.fail("expected " + nonSignerCount
                    + " non-signer proofs (one per clear participation bit), got " + nonSignerProofs.size());
        }
        final List<byte[]> nonSignerPubkeys = new ArrayList<>(nonSignerCount);
        for (int index = 0; index < preset.committeeSize(); index++) {
            if (syncAggregate.hasSigned(index)) {
                continue;
            }
            final NonSignerProof proof = nonSignerProofs.get(nonSignerPubkeys.size());
            final byte[] leaf = Ssz.pubkeyHash64(
                    G1Compression.compress(proof.pubkey128(), "non-signer pubkey at committee index " + index));
            final SszMerkleBranch branch = new SszMerkleBranch(proof.branch(), preset.pubkeysBranchDepth(), index);
            if (!branch.proves(leaf, committee.pubkeysRoot32())) {
                throw EthProofs.fail("non-signer pubkey at committee index " + index
                        + " is not the trusted committee's member at that index");
            }
            nonSignerPubkeys.add(proof.pubkey128());
        }
        return nonSignerPubkeys;
    }

    /**
     * Verifies that {@code finalizedHeader} is the finalized checkpoint recorded in the attested header's beacon state:
     * its slot does not exceed the attested slot, and its root sits at the finalized-root position of the attested
     * {@code stateRoot}. There is no force-update path: an attested header is never treated as finalized.
     *
     * @throws ProofException if either check fails
     */
    private static void verifyFinality(
            @NonNull final BeaconHeader finalizedHeader,
            @NonNull final byte[][] finalityBranch,
            @NonNull final BeaconHeader attestedHeader) {
        if (Long.compareUnsigned(finalizedHeader.slot(), attestedHeader.slot()) > 0) {
            throw EthProofs.fail("finalized header slot " + Long.toUnsignedString(finalizedHeader.slot())
                    + " is after the attested header slot " + Long.toUnsignedString(attestedHeader.slot()));
        }
        final SszMerkleBranch branch = new SszMerkleBranch(finalityBranch, Gloas.FINALIZED_ROOT);
        if (!branch.proves(finalizedHeader.hashTreeRoot(), attestedHeader.stateRoot32())) {
            throw EthProofs.fail("finality branch does not verify against the attested header stateRoot");
        }
    }

    /**
     * Verifies the finalized execution block and returns its state root. Since Gloas, the beacon body commits to the
     * execution block hash, not to the state root: the block hash is recomputed as {@code keccak256(blockHeaderRlp)},
     * proven in the finalized header's {@code bodyRoot}, and the now-authenticated block header supplies the state
     * root.
     *
     * @throws ProofException if the branch does not verify or the block header has no 32-byte state root
     */
    @NonNull
    private static byte[] verifyExecutionStateRoot(@NonNull final FinalizedExecution finalizedExecution) {
        final byte[] blockHeaderRlp = finalizedExecution.blockHeaderRlp();
        final byte[] executionBlockHash32 = MiscCryptoUtils.keccak256DigestOf(blockHeaderRlp);
        final SszMerkleBranch branch =
                new SszMerkleBranch(finalizedExecution.executionBranch(), Gloas.EXECUTION_BLOCK_HASH);
        if (!branch.proves(
                executionBlockHash32, finalizedExecution.finalizedHeader().bodyRoot32())) {
            throw EthProofs.fail("execution block hash branch does not verify against the finalized header bodyRoot");
        }
        final Rlp.Item blockHeader;
        try {
            blockHeader = Rlp.decodeOne(blockHeaderRlp);
        } catch (final RuntimeException e) {
            throw EthProofs.fail("execution block header is not a valid RLP item", e);
        }
        if (!blockHeader.isList() || blockHeader.children().size() <= BLOCK_HEADER_INDEX_STATE_ROOT) {
            throw EthProofs.fail("execution block header is not an RLP list with a stateRoot");
        }
        final Rlp.Item stateRoot = blockHeader.children().get(BLOCK_HEADER_INDEX_STATE_ROOT);
        if (stateRoot.isList() || stateRoot.asBytes().length != 32) {
            throw EthProofs.fail("execution block header stateRoot is not 32 bytes");
        }
        return stateRoot.asBytes();
    }

    /**
     * Verifies the MPT account proof for {@code contractAddress20} against {@code stateRoot32}, requires the proven
     * account to carry {@code expectedCodeHash32}, and returns it.
     *
     * @throws ProofException if the account is absent or its code hash differs
     */
    @NonNull
    private static EvmAccount verifyAccountProof(
            @NonNull final byte[] stateRoot32,
            @NonNull final byte[] contractAddress20,
            @NonNull final byte[][] accountProof,
            @NonNull final byte[] expectedCodeHash32) {
        final byte[] accountKey = MiscCryptoUtils.keccak256DigestOf(contractAddress20);
        final byte[] accountRlp = RlpDecoder.decodeMerklePatriciaTrie(stateRoot32, accountProof)
                .provenValue(accountKey)
                .orElseThrow(() -> EthProofs.fail("contract account is absent from state trie"));
        final EvmAccount account = RlpDecoder.decodeAccount(accountRlp);
        if (!Arrays.equals(account.codeHash32(), expectedCodeHash32)) {
            throw EthProofs.fail("contract account code hash does not match the code hash pinned in the trust anchor");
        }
        return account;
    }

    /**
     * Proves every storage entry against the account's storage root, then decodes the queue metadata of
     * {@code channelId32} and the bundle's last message from the proven storage.
     * {@link ClprContractStorage#decodeQueueMetadata} derives the slot keys from the channel id, so every decoded value
     * is bound to this channel.
     *
     * @throws ProofException if a slot key repeats, a proof does not verify, a Channel slot is missing, or a proven
     *     slot does not belong to this channel
     */
    @NonNull
    private static ProvenQueueMetadata proveQueueMetadata(
            @NonNull final List<StorageProofEntry> storageProof,
            @NonNull final EvmAccount provenAccount,
            @NonNull final byte[] channelId32) {
        final ClprContractStorage storage = new ClprContractStorage();
        for (int i = 0; i < storageProof.size(); i++) {
            final byte[] slot32 = leftPad32(storageProof.get(i).key(), "storageProof[" + i + "].key");
            final byte[] value32 =
                    proveStorageValue(provenAccount, slot32, storageProof.get(i).proofNodes());
            storage.addProvenSlot(slot32, value32);
        }
        return storage.decodeQueueMetadata(channelId32);
    }

    /**
     * Verifies an MPT storage proof of {@code slot32} against the account's storage root and returns the proven 32-byte
     * value; an exclusion proof yields 32 zero bytes.
     */
    @NonNull
    private static byte[] proveStorageValue(
            @NonNull final EvmAccount provenAccount, @NonNull final byte[] slot32, @NonNull final byte[][] proofNodes) {
        return RlpDecoder.decodeMerklePatriciaTrie(provenAccount.storageRoot32(), proofNodes)
                .provenValue(MiscCryptoUtils.keccak256DigestOf(slot32))
                .map(Rlp::decodeTrieStorageValueAsBytes32)
                .orElseGet(() -> new byte[32]);
    }

    /**
     * Verifies an optional endpoint-manifest advance (spec §4.9). When {@code manifestPreimage} is present the manifest
     * commitment ({@code keccak256(manifestPreimage)}) is proven at the shared endpoint-manifest commitment slot
     * (slot 14, {@code ProofBytes.endpointManifestCommitmentSlot()}) against the already-authenticated account
     * {@code storageRoot32} — the same root the queue metadata was proven against — and the reconstructed manifest is
     * checked for the spec §4.8 invariants. Returns {@code null} when the bundle carries no manifest advance.
     *
     * @throws ProofException if the storage proof fails, the commitment does not match, or a §4.8 invariant is violated
     */
    @Nullable
    private static ClprEndpointManifest verifyEndpointManifestProof(
            @Nullable final byte[] manifestPreimage,
            @Nullable final StorageProofEntry entry,
            @NonNull final EvmAccount provenAccount,
            @NonNull final byte[] serviceAddress20) {
        // The decoder guarantees the preimage and its proof are both present or both absent.
        if (manifestPreimage == null || entry == null) {
            return null;
        }
        return proveEndpointManifest(manifestPreimage, entry, provenAccount, serviceAddress20);
    }

    /**
     * Requires {@code slot} to lie in {@code expectedPeriod}.
     *
     * @throws ProofException if it lies in another period
     */
    private static void requirePeriod(
            final long slot,
            final long expectedPeriod,
            @NonNull final SyncCommitteePreset preset,
            @NonNull final String name) {
        final long period = preset.periodOf(slot);
        if (period != expectedPeriod) {
            throw EthProofs.fail(name + " " + Long.toUnsignedString(slot) + " is in period " + period
                    + ", expected period " + expectedPeriod);
        }
    }

    /**
     * Verifies that {@code committee} sits at {@code position} of the beacon state whose root {@code header} carries.
     *
     * @throws ProofException if the branch does not verify
     */
    private static void verifyCommitteeBranch(
            @NonNull final SyncCommittee committee,
            @NonNull final byte[][] branch,
            @NonNull final GeneralizedIndex position,
            @NonNull final BeaconHeader header,
            @NonNull final String name) {
        if (!new SszMerkleBranch(branch, position).proves(committee.hashTreeRoot(), header.stateRoot32())) {
            throw EthProofs.fail(name + " branch does not verify against the header stateRoot");
        }
    }

    /**
     * Verifies that the current committee signed the config's update header. The payload carries the committee's full
     * key set, so the non-signers are read from it, with no membership proofs.
     *
     * @throws ProofException if participation is below the supermajority, a non-signer key is malformed, or the BLS
     *                        check fails
     */
    private void verifyUpdateSignature(
            @NonNull final PeerLedgerConfigPayload payload, @NonNull final TrustAnchor anchor) {
        final SyncAggregate syncAggregate = payload.syncAggregate();
        requireSupermajority(syncAggregate, anchor.preset());
        verifyAggregateSignature(
                payload.updateHeader(),
                syncAggregate,
                anchor.current(),
                payload.current().nonSignerPubkeys(syncAggregate),
                anchor);
    }

    /**
     * Requires at least 2/3 of the committee to have signed. Decided from the bits alone, before touching any key
     * material.
     *
     * @throws ProofException if participation is below the supermajority
     */
    private static void requireSupermajority(
            @NonNull final SyncAggregate syncAggregate, @NonNull final SyncCommitteePreset preset) {
        final int participants = syncAggregate.participantCount();
        if (!preset.isSupermajority(participants)) {
            throw EthProofs.fail("sync committee participation " + participants + "/" + preset.committeeSize()
                    + " is below the 2/3 supermajority");
        }
    }

    /**
     * Verifies the BLS aggregate signature of {@code committee}'s participants over {@code header}'s sync-committee
     * signing root, in the anchor's signing domain.
     *
     * @param nonSignerPubkeys the keys of the members that did not sign, 128-byte EIP-2537 points
     * @return {@code header}'s {@code hash_tree_root}
     * @throws ProofException if the signature does not verify; the message carries the header, the participation and
     *     the fork version, to tell a single bad signature from a signing domain that no longer matches the chain
     */
    @NonNull
    private byte[] verifyAggregateSignature(
            @NonNull final BeaconHeader header,
            @NonNull final SyncAggregate syncAggregate,
            @NonNull final SyncCommittee committee,
            @NonNull final List<byte[]> nonSignerPubkeys,
            @NonNull final TrustAnchor anchor) {
        final byte[] headerRoot32 = header.hashTreeRoot();
        final byte[] domain32 = Ssz.computeSyncCommitteeDomain(anchor.forkVersion4(), anchor.genesisValidatorsRoot32());
        final byte[] signingRoot32 = Ssz.computeSigningRoot(headerRoot32, domain32);
        if (!blsVerifier.verifySyncAggregate(
                committee.decompressAggregatePubkey(), nonSignerPubkeys, signingRoot32, syncAggregate.signature())) {
            throw EthProofs.fail("sync aggregate BLS signature verification failed: headerSlot="
                    + Long.toUnsignedString(header.slot()) + ", headerRoot=0x"
                    + HexFormat.of().formatHex(headerRoot32)
                    + ", participants=" + syncAggregate.participantCount() + "/"
                    + anchor.preset().committeeSize()
                    + ", nonSigners=" + nonSignerPubkeys.size() + ", forkVersion=0x"
                    + HexFormat.of().formatHex(anchor.forkVersion4()));
        }
        log.debug(
                "EthSyncCommitteeProofVerifier: BLS aggregate verified: participants={}/{}",
                syncAggregate::participantCount,
                () -> anchor.preset().committeeSize());
        return headerRoot32;
    }

    /**
     * Verifies a config's endpoint-manifest proof under the config's {@code anchor} and returns the proven manifest, or
     * the uninitialized manifest bound to {@code serviceAddress20} when the proof is empty. The proof is followed down
     * to the CLPR service account as a bundle delivery is, then the manifest is proven against the account's storage.
     *
     * @throws ProofException if the proof is malformed or any check fails; the message names the anchor period and the
     *                        proof's slots
     */
    @NonNull
    private ClprEndpointManifest verifyConfigEndpointManifest(
            @NonNull final byte[] endpointManifestProof,
            @NonNull final TrustAnchor anchor,
            @NonNull final byte[] serviceAddress20) {
        if (endpointManifestProof.length == 0) {
            return ClprEndpointManifest.newBuilder()
                    .serviceAddress(Bytes.wrap(serviceAddress20))
                    .build();
        }
        final ConfigManifestProof proof =
                PayloadDecoder.decodeConfigManifestProof(endpointManifestProof, anchor.preset());
        final ServiceAccountProof serviceAccount = proof.serviceAccount();
        try {
            final EvmAccount provenAccount = authenticateServiceAccount(serviceAccount, anchor, serviceAddress20)
                    .account();
            final ClprEndpointManifest manifest = proveEndpointManifest(
                    proof.manifestPreimage(), proof.manifestStorageProof(), provenAccount, serviceAddress20);
            // Installing the peer's endpoints is a trust decision: record which proof vouched for them, with the
            // commitment and block an operator can compare with the peer's endpoint-manifest commitment slot.
            log.info(
                    "EthSyncCommitteeProofVerifier: endpoint manifest proven: version={} endpoints={} commitment=0x{}"
                            + " executionBlockHash=0x{} signatureSlot={} signerPeriod={} attestedSlot={}"
                            + " finalizedSlot={}",
                    manifest::version,
                    () -> manifest.endpoints().size(),
                    () -> HexFormat.of().formatHex(MiscCryptoUtils.keccak256DigestOf(proof.manifestPreimage())),
                    () -> HexFormat.of()
                            .formatHex(MiscCryptoUtils.keccak256DigestOf(
                                    serviceAccount.finalizedExecution().blockHeaderRlp())),
                    () -> Long.toUnsignedString(serviceAccount.signatureSlot()),
                    () -> anchor.preset().periodOf(serviceAccount.signatureSlot()),
                    () -> Long.toUnsignedString(
                            serviceAccount.signedHeader().attestedHeader().slot()),
                    () -> Long.toUnsignedString(serviceAccount
                            .finalizedExecution()
                            .finalizedHeader()
                            .slot()));
            return manifest;
        } catch (final ProofException e) {
            throw EthProofs.withContext(describeManifestRejection(proof, anchor), e);
        }
    }

    /**
     * Authenticates the CLPR service account under {@code anchor}, as both a bundle delivery and a config's
     * endpoint-manifest proof need: the committee of the signature slot's period signed the attested header, whose
     * state names the finalized header; that header's body commits to the execution block; and the block's state holds
     * the account at {@code serviceAddress20} with the code hash the anchor pins.
     *
     * @return the attested header's root and the proven account
     * @throws ProofException if any check fails
     */
    @NonNull
    private AuthenticatedAccount authenticateServiceAccount(
            @NonNull final ServiceAccountProof proof,
            @NonNull final TrustAnchor anchor,
            @NonNull final byte[] serviceAddress20) {
        final BeaconHeader attestedHeader = proof.signedHeader().attestedHeader();
        final SyncCommittee signer = verifySignatureSlot(proof.signatureSlot(), attestedHeader, anchor);
        final byte[] beaconBlockRoot32 = verifySignedHeader(proof.signedHeader(), signer, anchor);
        verifyFinality(proof.finalizedExecution().finalizedHeader(), proof.finalityBranch(), attestedHeader);
        final byte[] executionStateRoot32 = verifyExecutionStateRoot(proof.finalizedExecution());
        final EvmAccount account =
                verifyAccountProof(executionStateRoot32, serviceAddress20, proof.accountProof(), anchor.codeHash32());
        return new AuthenticatedAccount(beaconBlockRoot32, account);
    }

    /**
     * Describes a config's endpoint-manifest proof for a rejection message: the anchor it was verified against and the
     * proof's slots.
     */
    @NonNull
    private static String describeManifestRejection(
            @NonNull final ConfigManifestProof proof, @NonNull final TrustAnchor anchor) {
        final ServiceAccountProof serviceAccount = proof.serviceAccount();
        return "endpoint-manifest proof rejected (anchorPeriod=" + anchor.period()
                + ", signatureSlot=" + Long.toUnsignedString(serviceAccount.signatureSlot())
                + ", attestedSlot="
                + Long.toUnsignedString(
                        serviceAccount.signedHeader().attestedHeader().slot())
                + ", finalizedSlot="
                + Long.toUnsignedString(
                        serviceAccount.finalizedExecution().finalizedHeader().slot())
                + ")";
    }

    /**
     * Proves {@code manifestPreimage} against the endpoint-manifest commitment at slot 14
     * ({@code ProofBytes.endpointManifestCommitmentSlot()}) of the account's {@code storageRoot32}, and checks the
     * reconstructed manifest for the spec §4.8 invariants.
     *
     * @throws ProofException if the storage proof fails, the commitment does not match, or a §4.8 invariant is
     *                        violated
     */
    @NonNull
    private static ClprEndpointManifest proveEndpointManifest(
            @NonNull final byte[] manifestPreimage,
            @NonNull final StorageProofEntry entry,
            @NonNull final EvmAccount provenAccount,
            @NonNull final byte[] serviceAddress20) {
        // Pin the proof to the designated commitment slot so a peer cannot substitute an unrelated slot.
        final byte[] slot32 = leftPad32(entry.key(), "manifestStorageProof.key");
        if (!Arrays.equals(slot32, endpointManifestCommitmentSlot())) {
            throw EthProofs.fail("manifest storage proof is not for the endpoint-manifest commitment slot");
        }
        // Prove the committed value at that slot against the account's storage root.
        final byte[] provenCommitment = RlpDecoder.decodeMerklePatriciaTrie(
                        provenAccount.storageRoot32(), entry.proofNodes())
                .provenValue(MiscCryptoUtils.keccak256DigestOf(slot32))
                .map(Rlp::decodeTrieStorageValueAsBytes32)
                .orElseThrow(() -> EthProofs.fail("endpoint-manifest commitment slot absent from the storage trie"));
        // The on-chain commitment is keccak256 of the manifest protobuf preimage.
        if (!Arrays.equals(provenCommitment, MiscCryptoUtils.keccak256DigestOf(manifestPreimage))) {
            throw EthProofs.fail("endpoint-manifest preimage does not match the proven commitment");
        }
        // Reconstruct the manifest and enforce spec §4.8 invariants.
        final ClprEndpointManifest manifest;
        try {
            // Spec §1: reject a manifest carrying unrecognized fields.
            manifest = ClprEndpointManifest.PROTOBUF.parseStrict(
                    Bytes.wrap(manifestPreimage).toReadableSequentialData());
        } catch (final ParseException | RuntimeException e) {
            throw EthProofs.fail("manifest preimage is not a valid ClprEndpointManifest", e);
        }
        if (manifest.version() == 0L) {
            throw EthProofs.fail("endpoint-manifest version is 0 (must be >= 1)");
        }
        if (!Arrays.equals(manifest.serviceAddress().toByteArray(), serviceAddress20)) {
            throw EthProofs.fail("endpoint-manifest service_address does not match the channel's service address");
        }
        return manifest;
    }
}
