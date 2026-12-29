// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.contract.impl.exec.systemcontracts.besuqbft.verify;

import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_BUNDLE_VERIFICATION_FAILED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.SUCCESS;
import static com.hedera.node.app.service.clpr.impl.verifier.ClprVerifierAbi.VERIFY_BUNDLE_RETURN;
import static com.hedera.node.app.service.clpr.impl.verifier.ClprVerifierAbi.absentMetadataTuple;
import static com.hedera.node.app.service.clpr.impl.verifier.ClprVerifierAbi.manifestStructTuple;
import static com.hedera.node.app.service.clpr.impl.verifier.ClprVerifierAbi.metadataTuple;
import static com.hedera.node.app.service.contract.impl.exec.systemcontracts.FullResult.ordinalRevertResult;
import static com.hedera.node.app.service.contract.impl.exec.systemcontracts.FullResult.successResult;
import static com.hedera.node.app.service.contract.impl.exec.systemcontracts.besuqbft.verify.BesuQBFTVerifierGas.BASE_GAS;
import static com.hedera.node.app.service.contract.impl.exec.systemcontracts.besuqbft.verify.BesuQBFTVerifierGas.gasRequirement;
import static com.hedera.node.app.service.contract.impl.exec.systemcontracts.common.Call.PricedResult.gasOnly;
import static java.util.Objects.requireNonNull;

import com.esaulpaugh.headlong.abi.Tuple;
import com.hedera.hapi.node.state.clpr.ClprBundleContent;
import com.hedera.hapi.node.state.clpr.ClprEndpointManifest;
import com.hedera.hapi.node.state.clpr.ClprMessagePayload;
import com.hedera.hapi.node.state.clpr.ClprQueueMetadata;
import com.hedera.node.app.service.clpr.impl.verifier.BesuQbftVerifier;
import com.hedera.node.app.service.clpr.impl.verifier.ProofException;
import com.hedera.node.app.service.contract.impl.exec.gas.SystemContractGasCalculator;
import com.hedera.node.app.service.contract.impl.exec.systemcontracts.common.AbstractCall;
import com.hedera.node.app.service.contract.impl.hevm.HederaWorldUpdater;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.HexFormat;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hyperledger.besu.evm.frame.MessageFrame;

/**
 * Implements {@code verifyBundle(bytes bundlePayload, bytes trustAnchor, bytes channelContext)} for
 * the Besu QBFT verifier system contract (EVM address {@code 0x16f}).
 *
 * <p>The {@code bundlePayload} is the RLP-encoded structure produced by
 * {@code QbftBundleConstructor.PayloadRlpEncoder} in the {@code clpr-evm-endpoint} repo
 * (5-item top-level list {@code [blockHeader, validatorSource, accountProof[], storageProof[[key, proof[]]],
 * bundleContent]}, or 7 items with an endpoint-manifest update).
 *
 * <p>The {@code trustAnchor} is a {@link BesuQbftVerifier.TrustAnchor} of header or contract mode:
 * {@code RLP([mode, validatorSet, serviceAddress, codeHash, anchorBlockNumber, ...])}. The validator set
 * authenticates the committed seals; the service address and code hash pin the account the state proof
 * must resolve to; the anchor block number is the replay floor for hops and the current block. A
 * contract-mode anchor also names the validator contract the set is proven from.
 *
 * <p>The {@code channelContext} is {@code channelId(32) || serviceAddress(20)}, as returned by
 * {@code verifyConfig}. Its service address must equal the trust anchor's, and its channel id binds the
 * proven storage slots to the channel.
 *
 * <p>Decoding and Merkle-proof verification are delegated to
 * {@link BesuQbftVerifier#verifyBundle(byte[], BesuQbftVerifier.TrustAnchor, byte[])}. Everything this call returns comes from
 * the proof: the relayed queue metadata must equal the proven Channel slots, a partial bundle's metadata is
 * scoped to its proven last message, and a new trust anchor is returned only when the verifier proved a
 * rotation. The proven manifest is appended as the fifth tuple member.
 *
 * <p>The gas requirement grows with the headers the bundle authenticates and the committed seals they carry
 * ({@link BesuQBFTVerifierGas}). It is counted with {@link BesuQbftVerifier#bundleWork}, which also refuses a bundle
 * that crosses more than {@code BesuQbftVerifier.MAX_HOPS} hops, and checked against the frame's remaining gas before
 * any seal is recovered.
 */
public class BesuQBFTVerifyBundleCall extends AbstractCall {
    private static final Logger log = LogManager.getLogger(BesuQBFTVerifyBundleCall.class);

    private static final int ADDRESS_LENGTH = 20;
    private static final int CHANNEL_ID_LENGTH = 32;
    private static final int CHANNEL_CONTEXT_LENGTH = CHANNEL_ID_LENGTH + ADDRESS_LENGTH;

    private final byte[] bundlePayload;
    private final byte[] trustAnchor;
    private final byte[] channelContext;

    public BesuQBFTVerifyBundleCall(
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
                "verifyBundle (QBFT) ENTER: bundlePayload={} bytes, trustAnchor={} bytes, channelContext={} bytes",
                bundlePayload.length,
                trustAnchor.length,
                channelContext.length);

        // Decode the trust anchor: the validator set that authenticates the committed seals, the
        // CLPR-service address / code hash that pin the account proof, and the anchor block (replay floor).
        final BesuQbftVerifier.TrustAnchor anchor;
        try {
            anchor = BesuQbftVerifier.TrustAnchor.decode(trustAnchor);
        } catch (final Exception e) {
            log.warn("verifyBundle (QBFT): malformed trustAnchor ({})", e.getMessage());
            return fail(BASE_GAS);
        }
        final byte[] trustedClprServiceAddress20 = anchor.serviceAddress20();
        final byte[] trustedClprServiceCodeHash32 = anchor.codeHash32();

        log.info(
                "verifyBundle (QBFT) trustAnchor decoded: trustedValidatorSet={}, trustedClprService={}, trustedClprServiceCodeHash={}",
                Bytes.wrap(anchor.validatorSetEncoded()),
                Bytes.wrap(trustedClprServiceAddress20),
                Bytes.wrap(trustedClprServiceCodeHash32));

        // The channel context must name the same peer service as the trust anchor; its channel id binds
        // the proven Channel storage slots to this channel.
        if (channelContext.length != CHANNEL_CONTEXT_LENGTH
                || !Arrays.equals(
                        channelContext,
                        CHANNEL_ID_LENGTH,
                        CHANNEL_CONTEXT_LENGTH,
                        trustedClprServiceAddress20,
                        0,
                        ADDRESS_LENGTH)) {
            log.warn(
                    "verifyBundle (QBFT): channelContext ({} bytes) does not match the trusted service address",
                    channelContext.length);
            return fail(BASE_GAS);
        }
        final byte[] channelId32 = Arrays.copyOfRange(channelContext, 0, CHANNEL_ID_LENGTH);

        final var verifier = new BesuQbftVerifier(
                new BesuQbftVerifier.Config(trustedClprServiceAddress20, trustedClprServiceCodeHash32));

        // Price the bundle by its headers and seals before recovering any seal. The enclosing system contract only
        // compares remaining gas to the requirement after execute() returns; checking first means an underfunded
        // frame fails with INSUFFICIENT_GAS before any signature is recovered.
        final long gasRequirement;
        try {
            gasRequirement = gasRequirement(verifier.bundleWork(bundlePayload, anchor));
        } catch (final ProofException e) {
            log.warn("verifyBundle (QBFT): bundle cannot be priced: {}", e.getMessage());
            return fail(BASE_GAS);
        } catch (final Exception e) {
            log.warn("verifyBundle (QBFT): unexpected error pricing the bundle", e);
            return fail(BASE_GAS);
        }
        if (frame.getRemainingGas() < gasRequirement) {
            log.debug(
                    "verifyBundle (QBFT): insufficient gas, remaining={} required={}",
                    frame.getRemainingGas(),
                    gasRequirement);
            return fail(gasRequirement);
        }

        final BesuQbftVerifier.VerifiedBundle verified;
        try {
            verified = verifier.verifyBundle(bundlePayload, anchor, channelId32);
        } catch (final ProofException e) {
            log.warn("verifyBundle (QBFT): proof rejected: {}", e.getMessage());
            return fail(gasRequirement);
        } catch (final Exception e) {
            log.warn("verifyBundle (QBFT): unexpected error", e);
            return fail(gasRequirement);
        }

        final var bundleContentBytes = verified.bundleContentBytes();

        // A trust anchor comes only from an advance the verifier proved, anchored at the block its id names.
        // The service contract address and code hash (and, in contract mode, the validator contract, array slot
        // and code hash) are stable across advances and carry forward from the current trust anchor.
        if (verified.newTrustAnchor().length > 0 && verified.newTrustAnchorId().length != Long.BYTES) {
            log.warn("verifyBundle (QBFT): proven trust anchor id is not an 8-byte block number");
            return fail(gasRequirement);
        }
        final byte[] provenTrustAnchor;
        try {
            provenTrustAnchor = verified.newTrustAnchor().length > 0
                    ? anchor.advance(
                                    verified.newTrustAnchor(),
                                    ByteBuffer.wrap(verified.newTrustAnchorId()).getLong(),
                                    verified.newValidatorStorageRoot32())
                            .encode()
                    : null;
        } catch (final IllegalArgumentException e) {
            log.warn("verifyBundle (QBFT): proven trust anchor advance is malformed ({})", e.getMessage());
            return fail(gasRequirement);
        }
        if (provenTrustAnchor != null) {
            log.info(
                    "verifyBundle (QBFT): trust anchor advanced to {} trustAnchorId=0x{}",
                    Bytes.wrap(verified.newTrustAnchor()),
                    HexFormat.of().formatHex(verified.newTrustAnchorId()));
        }

        // A bundle without content carries only a proven state update: an endpoint-manifest recovery (spec §8.1.4)
        // and/or a trust-anchor rotation. Both are returned, so a rotation the verifier proved is not lost.
        if (bundleContentBytes.length == 0) {
            if (verified.newEndpointManifestBytes().length > 0 || provenTrustAnchor != null) {
                return stateUpdateOnlySuccess(
                        verified.newEndpointManifestBytes(),
                        provenTrustAnchor,
                        verified.newTrustAnchorId(),
                        gasRequirement);
            }
            return fail(gasRequirement);
        }

        final ClprBundleContent parsedContent;
        try {
            parsedContent = ClprBundleContent.PROTOBUF.parseStrict(
                    Bytes.wrap(bundleContentBytes).toReadableSequentialData());
            requireNonNull(parsedContent);
        } catch (final Exception e) {
            log.warn("verifyBundle (QBFT): inner bytes are not a valid ClprBundleContent", e);
            return fail(gasRequirement);
        }

        if (!relayedMetadataMatchesProven(parsedContent, verified.queueMetadata())) {
            return fail(gasRequirement);
        }
        final ClprBundleContent scopedContent =
                scopeToLastMessage(parsedContent, verified.queueMetadata(), channelId32);
        if (scopedContent == null) {
            return fail(gasRequirement);
        }

        final ClprBundleContent reconciledContent =
                reconcileTrustAnchor(scopedContent, provenTrustAnchor, verified.newTrustAnchorId());
        if (reconciledContent == null) {
            return fail(gasRequirement);
        }
        final byte[] finalBundleContentBytes =
                ClprBundleContent.PROTOBUF.toBytes(reconciledContent).toByteArray();

        log.info(
                "verifyBundle (QBFT) EXIT: SUCCESS blockHash={} content={} bytes trustAnchorAdvanced={}",
                Bytes.wrap(verified.blockHash32()),
                finalBundleContentBytes.length,
                provenTrustAnchor != null);
        // Source endpointManifestVersion from the PROVEN queue metadata (Channel offset 15), never from
        // the relayed content: a relay could otherwise inflate it to make the peer look up-to-date and suppress
        // our manifest re-pushes (spec §4.5, liveness).
        return bundleSuccess(
                finalBundleContentBytes,
                verified.newEndpointManifestBytes(),
                verified.queueMetadata().endpointManifestVersion(),
                gasRequirement);
    }

    /**
     * Returns {@code true} when the relayed queue metadata equals the queue state proven from the peer's
     * Channel storage slots. The relay carries the metadata in the bundle content, but only the proven
     * values may reach the CLPR Service: they drive the running-hash check and the ack, so a relayed value
     * that differs would let a relay inject messages.
     */
    private static boolean relayedMetadataMatchesProven(
            @NonNull final ClprBundleContent content, @NonNull final BesuQbftVerifier.QueueMetadata proven) {
        final ClprQueueMetadata metadata = content.metadata();
        if (metadata == null) {
            log.warn("verifyBundle (QBFT): bundle content metadata is missing");
            return false;
        }
        if (metadata.nextMessageId() != proven.nextMessageId()
                || metadata.receivedMessageId() != proven.receivedMessageId()
                || metadata.status().protoOrdinal() != proven.status()
                || !metadata.sentRunningHash().equals(Bytes.wrap(proven.sentRunningHash()))
                || !metadata.receivedRunningHash().equals(Bytes.wrap(proven.receivedRunningHash()))) {
            log.warn(
                    "verifyBundle (QBFT): bundle content metadata does not match proven queue state:"
                            + " content(nextMessageId={}, receivedMessageId={}, status={}),"
                            + " proven(nextMessageId={}, receivedMessageId={}, status={})",
                    metadata.nextMessageId(),
                    metadata.receivedMessageId(),
                    metadata.status().protoOrdinal(),
                    proven.nextMessageId(),
                    proven.receivedMessageId(),
                    proven.status());
            return false;
        }
        return true;
    }

    /**
     * Scopes the queue metadata of a partial bundle to its last message.
     *
     * <p>A bundle need not carry every message the peer has queued: when it ends at a message {@code L} before
     * {@code nextMessageId - 1}, the proof carries a 6th slot, the running hash after {@code L}. The CLPR Service
     * checks the bundle's messages against {@code sentRunningHash} and places them before {@code nextMessageId},
     * so for such a bundle both are replaced with their values as of {@code L}: {@code nextMessageId = L + 1} and
     * {@code sentRunningHash = runningHash(L)}. {@code L} is the message whose running-hash slot is the proven
     * 6th slot ({@link BesuQbftVerifier#findLastMessageId}); a slot that matches no message fails the bundle. A
     * bundle without messages has nothing to scope, and its 6th slot is ignored.
     *
     * @return the content with metadata as of the bundle's last message, the content unchanged when the bundle
     *     ends at the peer's last message, or {@code null} when the 6th slot does not belong to the bundle
     */
    @Nullable
    private static ClprBundleContent scopeToLastMessage(
            @NonNull final ClprBundleContent content,
            @NonNull final BesuQbftVerifier.QueueMetadata proven,
            @NonNull final byte[] channelId32) {
        final byte[] lastMessageSlotKey = proven.lastMessageSlotKey();
        final int messageCount = content.messages().size();
        if (lastMessageSlotKey.length == 0 || messageCount == 0) {
            return content;
        }
        final var lastMessageId = BesuQbftVerifier.findLastMessageId(
                channelId32, lastMessageSlotKey, proven.ackedMessageId(), proven.nextMessageId(), messageCount);
        if (lastMessageId.isEmpty()) {
            log.warn(
                    "verifyBundle (QBFT): last-message slot matches no message in [{}, {}) for a bundle of {} messages",
                    proven.ackedMessageId() + messageCount,
                    proven.nextMessageId(),
                    messageCount);
            return null;
        }
        final ClprQueueMetadata metadata = requireNonNull(content.metadata());
        return content.copyBuilder()
                .metadata(metadata.copyBuilder()
                        .nextMessageId(lastMessageId.getAsLong() + 1)
                        .sentRunningHash(Bytes.wrap(proven.lastMessageRunningHash()))
                        .build())
                .build();
    }

    /**
     * Reconciles the trust anchor claimed in the bundle content with the one the verifier proved.
     *
     * <p>When the verifier proved a rotation, the proven anchor and id replace any claim; a claimed anchor
     * that differs from the proven one fails the bundle. When there is no proven rotation, the content must
     * not claim one.
     *
     * @param content the parsed bundle content
     * @param provenTrustAnchor the full proven successor anchor, or {@code null} when no rotation was proven
     * @param provenTrustAnchorId the proven successor anchor id (ignored when no rotation was proven)
     * @return the content carrying only the proven anchor, or {@code null} when the claim is not proven
     */
    @Nullable
    private static ClprBundleContent reconcileTrustAnchor(
            @NonNull final ClprBundleContent content,
            @Nullable final byte[] provenTrustAnchor,
            @NonNull final byte[] provenTrustAnchorId) {
        if (provenTrustAnchor == null) {
            if (content.newTrustAnchor().length() != 0
                    || content.newTrustAnchorId().length() != 0) {
                log.warn("verifyBundle (QBFT): content claims a trust anchor rotation that was not proven");
                return null;
            }
            return content;
        }
        final var provenAnchor = Bytes.wrap(provenTrustAnchor);
        if (content.newTrustAnchor().length() != 0 && !content.newTrustAnchor().equals(provenAnchor)) {
            log.warn("verifyBundle (QBFT): content new_trust_anchor differs from the proven successor");
            return null;
        }
        return content.copyBuilder()
                .newTrustAnchor(provenAnchor)
                .newTrustAnchorId(Bytes.wrap(provenTrustAnchorId))
                .build();
    }

    @NonNull
    private PricedResult bundleSuccess(
            @NonNull final byte[] finalBundleContentBytes,
            @NonNull final byte[] newEndpointManifestBytes,
            final long provenEndpointManifestVersion,
            final long gasRequirement) {
        final ClprBundleContent outContent;
        try {
            outContent = ClprBundleContent.PROTOBUF.parseStrict(
                    Bytes.wrap(finalBundleContentBytes).toReadableSequentialData());
        } catch (final Exception e) {
            log.warn("verifyBundle (QBFT): failed to parse final bundle content", e);
            return fail(gasRequirement);
        }
        final ClprQueueMetadata meta = outContent.metadataOrElse(ClprQueueMetadata.DEFAULT);
        final Tuple metaTuple = metadataTuple(meta, provenEndpointManifestVersion);
        if (metaTuple == null) {
            log.warn("verifyBundle (QBFT): queue metadata is not ABI-encodable");
            return fail(gasRequirement);
        }
        final byte[][] messageBytes = outContent.messages().stream()
                .map(msg -> ClprMessagePayload.PROTOBUF.toBytes(msg).toByteArray())
                .toArray(byte[][]::new);
        final byte[] newTrustAnchor = outContent.newTrustAnchor().toByteArray();
        final byte[] newTrustAnchorId = outContent.newTrustAnchorId().toByteArray();
        // §4.2 Step 1b: the QBFT verifier extracts the manifest into newEndpointManifestBytes;
        // append it as the 5th member (empty bytes → version 0 = absent).
        ClprEndpointManifest manifest = ClprEndpointManifest.DEFAULT;
        if (newEndpointManifestBytes.length > 0) {
            try {
                manifest = ClprEndpointManifest.PROTOBUF.parseStrict(
                        Bytes.wrap(newEndpointManifestBytes).toReadableSequentialData());
            } catch (final Exception e) {
                log.warn("verifyBundleWithManifest (QBFT): newEndpointManifestBytes are not a ClprEndpointManifest", e);
                return fail(gasRequirement);
            }
        }
        return gasOnly(
                successResult(
                        VERIFY_BUNDLE_RETURN.encode(Tuple.of(
                                metaTuple,
                                messageBytes,
                                newTrustAnchor,
                                newTrustAnchorId,
                                manifestStructTuple(manifest))),
                        gasRequirement),
                SUCCESS,
                true);
    }

    /**
     * Success return for a bundle without content: a state update only, carrying the proven endpoint manifest
     * (spec §8.1.4 recovery) and/or the proven trust-anchor rotation, with an empty message set. Metadata is signalled
     * absent via a zero {@code nextMessageId} sentinel (a normal bundle's is always {@code >= 1}), which
     * {@link com.hedera.node.app.service.clpr.impl.verifier.EvmClprVerifier} decodes to a null metadata so
     * {@code ClprSubmitBundleHandler} takes its state-update-only path, which installs the new anchor and manifest.
     *
     * @param newEndpointManifestBytes the proven manifest, or empty when there is none
     * @param provenTrustAnchor the proven successor anchor, or {@code null} when there was no rotation
     * @param provenTrustAnchorId the successor's id (ignored when there was no rotation)
     * @param gasRequirement the bundle's gas requirement
     */
    @NonNull
    private PricedResult stateUpdateOnlySuccess(
            @NonNull final byte[] newEndpointManifestBytes,
            @Nullable final byte[] provenTrustAnchor,
            @NonNull final byte[] provenTrustAnchorId,
            final long gasRequirement) {
        ClprEndpointManifest manifest = ClprEndpointManifest.DEFAULT;
        if (newEndpointManifestBytes.length > 0) {
            try {
                manifest = ClprEndpointManifest.PROTOBUF.parseStrict(
                        Bytes.wrap(newEndpointManifestBytes).toReadableSequentialData());
            } catch (final Exception e) {
                log.warn("verifyBundle (QBFT): manifest-only recovery bytes are not a ClprEndpointManifest", e);
                return fail(gasRequirement);
            }
        }
        final Tuple absentMetadata = absentMetadataTuple();
        return gasOnly(
                successResult(
                        VERIFY_BUNDLE_RETURN.encode(Tuple.of(
                                absentMetadata,
                                new byte[0][],
                                provenTrustAnchor == null ? new byte[0] : provenTrustAnchor,
                                provenTrustAnchor == null ? new byte[0] : provenTrustAnchorId,
                                manifestStructTuple(manifest))),
                        gasRequirement),
                SUCCESS,
                true);
    }

    @NonNull
    private PricedResult fail(final long gasRequirement) {
        return gasOnly(
                ordinalRevertResult(CLPR_BUNDLE_VERIFICATION_FAILED, gasRequirement),
                CLPR_BUNDLE_VERIFICATION_FAILED,
                true);
    }
}
