// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.clpr.impl.handlers;

import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_CHANNEL_ALREADY_EXISTS;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_VERIFIER_CONFIG_FAILED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INVALID_TRANSACTION_BODY;
import static com.hedera.node.app.service.clpr.ClprServiceConstants.CLPR_EVM_ADDRESS_BYTES;
import static com.hedera.node.app.service.clpr.impl.ClprThrottlesValidator.channelFitsSingleMessageProof;
import static com.hedera.node.app.spi.workflows.HandleException.validateTrue;
import static com.hedera.node.app.spi.workflows.PreCheckException.validateTruePreCheck;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Objects.requireNonNull;

import com.hedera.hapi.node.base.ContractID;
import com.hedera.hapi.node.clpr.ClprCreateChannelTransactionBody;
import com.hedera.hapi.node.state.clpr.ClprChannel;
import com.hedera.hapi.node.state.clpr.ClprChannelStatus;
import com.hedera.hapi.node.state.clpr.ClprEndpoint;
import com.hedera.hapi.node.state.clpr.ClprEndpointManifest;
import com.hedera.hapi.node.state.clpr.ClprLedgerConfiguration;
import com.hedera.hapi.node.state.clpr.ClprThrottles;
import com.hedera.node.app.hapi.utils.ClprChannelId;
import com.hedera.node.app.hapi.utils.MiscCryptoUtils;
import com.hedera.node.app.service.clpr.ClprChannelLifecycle;
import com.hedera.node.app.service.clpr.ReadableLedgerConfigurationStore;
import com.hedera.node.app.service.clpr.impl.ClprChainIdValidator;
import com.hedera.node.app.service.clpr.impl.ClprGasAccounting;
import com.hedera.node.app.service.clpr.impl.ClprPeerManifestPolicy;
import com.hedera.node.app.service.clpr.impl.WritableChannelStore;
import com.hedera.node.app.service.clpr.impl.calculator.ClprFeeCalculator;
import com.hedera.node.app.service.clpr.impl.verifier.ClprVerifier;
import com.hedera.node.app.service.clpr.impl.verifier.ClprVerifiers;
import com.hedera.node.app.service.clpr.impl.verifier.VerifiedConfig;
import com.hedera.node.app.service.contract.api.SmartContractServiceApi;
import com.hedera.node.app.service.token.ReadableAccountStore;
import com.hedera.node.app.spi.workflows.HandleContext;
import com.hedera.node.app.spi.workflows.HandleException;
import com.hedera.node.app.spi.workflows.PreCheckException;
import com.hedera.node.app.spi.workflows.PreHandleContext;
import com.hedera.node.app.spi.workflows.PureChecksContext;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.List;
import javax.inject.Inject;
import javax.inject.Singleton;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Handles {@link com.hedera.hapi.node.base.HederaFunctionality#CLPR_CREATE_CHANNEL} transactions.
 *
 * <p>Verifies the peer configuration and binds both ledger identities and verifiers to the channel ID.
 */
@Singleton
public final class ClprCreateChannelHandler extends AbstractClprHandler {
    private static final Logger log = LoggerFactory.getLogger(ClprCreateChannelHandler.class);
    private static final Bytes ZERO_HASH = Bytes.wrap(new byte[32]);

    private final ClprVerifiers verifiers;
    private final ClprChannelLifecycle channelLifecycle;

    @Inject
    public ClprCreateChannelHandler(
            @NonNull final ClprVerifiers verifiers, @NonNull final ClprChannelLifecycle channelLifecycle) {
        this.verifiers = requireNonNull(verifiers);
        this.channelLifecycle = requireNonNull(channelLifecycle);
    }

    @Override
    public void pureChecks(@NonNull final PureChecksContext context) throws PreCheckException {
        final var op = context.body().clprCreateChannelOrThrow();
        validateTruePreCheck(op.channelId().length() == CHANNEL_ID_LENGTH, INVALID_TRANSACTION_BODY);
        validateTruePreCheck(op.salt().length() == 32, INVALID_TRANSACTION_BODY);
        validateTruePreCheck(op.hasVerifierContract(), INVALID_TRANSACTION_BODY);
        validateTruePreCheck(op.configProofBytes().length() > 0, INVALID_TRANSACTION_BODY);
    }

    @Override
    public void preHandle(@NonNull final PreHandleContext context) throws PreCheckException {
        // Permissionless — no additional key requirements beyond payer
    }

    @Override
    protected void doHandle(@NonNull final HandleContext context) throws HandleException {
        try {
            createChannel(context);
        } catch (final HandleException failure) {
            throw ClprGasAccounting.preservingChargesOnRollback(context, failure);
        } catch (final RuntimeException failure) {
            throw ClprGasAccounting.preservingChargesOnRollback(context, failure);
        }
    }

    private void createChannel(@NonNull final HandleContext context) {
        final var op = context.body().clprCreateChannelOrThrow();
        final var channelStore = context.storeFactory().writableStore(WritableChannelStore.class);
        final var accountStore = context.storeFactory().readableStore(ReadableAccountStore.class);

        if (channelStore.getChannel(op.channelId()) != null) {
            log.debug("[ClprCreateChannel] channel already active channelId={}", shortHex(op.channelId()));
            throw new HandleException(CLPR_CHANNEL_ALREADY_EXISTS);
        }

        final var verifierId = op.verifierContractOrThrow();
        final var verifier = verifiers.createVerifier(verifierId);
        final var verifierIdentity = verifiers.resolveIdentity(
                verifierId, accountStore, context.storeFactory().serviceApi(SmartContractServiceApi.class));
        log.debug(
                "[ClprCreateChannel] verifier contract validation PASS channelId={} verifierContract={} verifierName={}",
                shortHex(op.channelId()),
                op.verifierContractOrThrow(),
                verifierIdentity.displayName());

        // Call verifier.verifyConfig(config_proof_bytes) to get peer configuration. The trust
        // anchor used to authenticate the proof comes from the proven config's
        // initial_trust_anchor field (populated by the source ledger), so no separate registrant
        // claim is needed; the verifier rejects a proof whose inner config has an empty anchor.
        log.debug(
                "[ClprCreateChannel] verifyConfig START channelId={} verifierContract={} configProofBytes={} "
                        + "configProofHash={}",
                shortHex(op.channelId()),
                op.verifierContractOrThrow(),
                op.configProofBytes().length(),
                shortHex(MiscCryptoUtils.keccak256DigestOf(op.configProofBytes())));
        // Thread endpoint_manifest_proof_bytes into the manifest-aware verifyConfig ABI
        // (spec §4.8). No freshness check is applied at createChannel time.
        final var verifiedConfig = verifyPeerConfig(
                verifier,
                op.verifierContractOrThrow(),
                op.channelId(),
                op.configProofBytes(),
                op.endpointManifestProofBytes(),
                context);
        final var peerConfig = verifiedConfig.config();
        final var localConfig = context.storeFactory()
                .readableStore(ReadableLedgerConfigurationStore.class)
                .getConfiguration();
        validateTrue(!localConfig.chainId().isEmpty(), CLPR_VERIFIER_CONFIG_FAILED);
        // The peer chain id is verifier-supplied and stored in state, so it must be well formed.
        if (!ClprChainIdValidator.isValidChainId(peerConfig.chainId())) {
            // Log the length and a hash only; the raw value may contain control characters.
            log.warn(
                    "[ClprCreateChannel] verified config rejected: malformed peer chain id channelId={} "
                            + "chainIdLength={} chainIdHash={}",
                    shortHex(op.channelId()),
                    peerConfig.chainId().length(),
                    shortHex(MiscCryptoUtils.keccak256DigestOf(
                            Bytes.wrap(peerConfig.chainId().getBytes(UTF_8)))));
            throw new HandleException(CLPR_VERIFIER_CONFIG_FAILED);
        }
        // The identity gives one 20-byte verifier address for every way of naming the verifier contract.
        final var expectedId = ClprChannelId.derive(
                localConfig.chainId(),
                CLPR_EVM_ADDRESS_BYTES,
                verifierIdentity.evmAddress(),
                peerConfig.chainId(),
                peerConfig.serviceAddress(),
                op.peerVerifier(),
                op.salt());
        validateTrue(expectedId.equals(op.channelId()), INVALID_TRANSACTION_BODY);
        final var peerManifest = verifiedConfig.manifest();
        // The authoritative peer-endpoint source is the ClprEndpointManifest, mirroring
        // ClprChannelManager.resolveDialTargets (the runtime consumer) so producer and consumer
        // stay symmetric. The endpoints live solely in the ClprEndpointManifest (config.endpoints is
        // deprecated and left empty per spec §4.8).
        final List<ClprEndpoint> peerEndpoints = peerManifest.endpoints();
        log.debug(
                "[ClprCreateChannel] verifyConfig PASS channelId={} verifierContract={} chainId={} "
                        + "serviceAddress={} endpoints={} throttlesPresent={} initialTrustAnchorBytes={} "
                        + "initialTrustAnchorHash={} initialTrustAnchorId={}",
                shortHex(op.channelId()),
                op.verifierContractOrThrow(),
                peerConfig.chainId(),
                shortHex(peerConfig.serviceAddress()),
                peerEndpoints.size(),
                peerConfig.throttles() != null,
                peerConfig.initialTrustAnchor().length(),
                shortHex(MiscCryptoUtils.keccak256DigestOf(peerConfig.initialTrustAnchor())),
                shortHex(peerConfig.initialTrustAnchorId()));

        // Reject configs missing peerThrottles. peerThrottles is read by
        // ClprChannelManager.syncTick via peerThrottlesOrThrow() — a null value would
        // NPE the background sync thread (untraceable), instead of failing the transaction
        // cleanly. This is an upstream config error and should surface here, not at runtime.
        if (peerConfig.throttles() == null) {
            log.warn(
                    "[ClprCreateChannel] verified config rejected: missing peerThrottles channelId={} "
                            + "chainId={} serviceAddress={} configProofHash={} initialTrustAnchorHash={}",
                    shortHex(op.channelId()),
                    peerConfig.chainId(),
                    shortHex(peerConfig.serviceAddress()),
                    shortHex(MiscCryptoUtils.keccak256DigestOf(op.configProofBytes())),
                    shortHex(MiscCryptoUtils.keccak256DigestOf(peerConfig.initialTrustAnchor())));
        }
        validateTrue(peerConfig.throttles() != null, CLPR_VERIFIER_CONFIG_FAILED);
        // A manifest-backed channel may legitimately start empty: ClprEndpointManifest permits an
        // empty endpoint list at version >= 1, and genesis creates exactly that — later
        // manifest-update bundles populate it. So an empty peer-endpoint list is not rejected here.

        // channel_context = abi.encodePacked(bytes32 channelId, bytes serviceAddress)
        final var channelContextBytes = buildChannelContext(peerConfig, op);
        final Bytes channelContext = Bytes.wrap(channelContextBytes);

        // Record an informational verifier fingerprint: a fixed identity hash for built-ins,
        // or keccak256 of deployed verifier bytecode. Keep readable names in diagnostics as well.
        final var verifierFingerprint = verifierIdentity.fingerprint();
        log.debug(
                "[ClprCreateChannel] verifier fingerprint channelId={} verifierName={} verifierContract={} fingerprint={}",
                shortHex(op.channelId()),
                verifierIdentity.displayName(),
                op.verifierContractOrThrow(),
                shortHex(verifierFingerprint));

        // Apply local count and byte limits before storing any peer-controlled manifest data.
        final var localThrottles = localConfig.throttlesOrElse(ClprThrottles.DEFAULT);
        final int rawPeerLimit = localThrottles.maxPeerEndpoints();
        final ClprEndpointManifest storedManifest;
        try {
            storedManifest = ClprPeerManifestPolicy.boundedManifest(peerManifest, rawPeerLimit);
        } catch (final IllegalArgumentException e) {
            log.warn(
                    "[ClprCreateChannel] peer endpoint manifest rejected channelId={} version={} entries={} reason={}",
                    shortHex(op.channelId()),
                    peerManifest.version(),
                    peerEndpoints.size(),
                    e.getMessage());
            throw new HandleException(CLPR_VERIFIER_CONFIG_FAILED);
        }
        final List<ClprEndpoint> truncatedPeerEndpoints = storedManifest.endpoints();
        final long malformedEndpoints = ClprPeerManifestPolicy.malformedEndpointCount(peerManifest);
        if (malformedEndpoints > 0) {
            log.warn(
                    "[ClprCreateChannel] dropped peer endpoints with a malformed host channelId={} version={} "
                            + "dropped={} entries={}",
                    shortHex(op.channelId()),
                    peerManifest.version(),
                    malformedEndpoints,
                    peerEndpoints.size());
        }
        log.debug(
                "[ClprCreateChannel] endpoint policy channelId={} peerEndpoints={} localMaxPeerEndpoints={} "
                        + "storedEndpoints={}",
                shortHex(op.channelId()),
                peerEndpoints.size(),
                rawPeerLimit,
                truncatedPeerEndpoints.size());

        // Reject peer configs with a semantically invalid timestamp
        validateTimestamp(peerConfig.timestamp(), CLPR_VERIFIER_CONFIG_FAILED);

        // Seed Channel.trust_anchor / trust_anchor_id from the verified config's
        // initial_trust_anchor / initial_trust_anchor_id. For Hiero TSS this is the peer
        // ledger_id (populated by the source ledger on its config). createChannel is the
        // only path other than verifyBundle that writes these.
        final var channelBuilder = ClprChannel.newBuilder()
                .channelId(op.channelId())
                .chainId(peerConfig.chainId())
                .serviceAddress(peerConfig.serviceAddress())
                .verifierContract(op.verifierContractOrThrow())
                .verifierFingerprint(verifierFingerprint)
                .status(ClprChannelStatus.ACTIVE)
                .peerConfigTimestamp(peerConfig.timestamp())
                .peerThrottles(peerConfig.throttles())
                .nextMessageId(1L)
                .ackedMessageId(0L)
                .sentRunningHash(ZERO_HASH)
                .receivedMessageId(0L)
                .receivedRunningHash(ZERO_HASH)
                .lastConfigTimestamp(toTimestamp(context.consensusNow()))
                .salt(op.salt())
                .trustAnchor(peerConfig.initialTrustAnchor())
                .trustAnchorId(peerConfig.initialTrustAnchorId())
                .channelContext(channelContext);
        // Attach the peer endpoint manifest: it is the runtime dial-target source (spec §4.7,
        // ClprChannelManager.resolveDialTargets).
        //
        // Store the manifest carrying the LOCALLY TRUNCATED endpoint list (this ledger's
        // max_peer_endpoints policy), not the peer's full list — the stored manifest IS what the
        // orchestrator dials, so it must honor the same bound applied to the seeded cache below.
        channelBuilder.endpointManifest(storedManifest).endpointManifestVersion(storedManifest.version());
        final var channel = channelBuilder.build();
        validateTrue(
                channelFitsSingleMessageProof(
                        context.configuration(),
                        channel,
                        peerConfig.throttlesOrThrow().maxSyncBytes()),
                CLPR_VERIFIER_CONFIG_FAILED);
        ClprFeeCalculator.settleCreateChannelFee(
                context, 0L, Math.toIntExact(ClprChannel.PROTOBUF.measureRecord(channel)));
        channelStore.putAndIncrementCount(channel);
        log.debug(
                "[ClprCreateChannel] channel ACTIVE channelId={} peerChainId={} endpointsStored={} "
                        + " trustAnchorBytes={} trustAnchorId={} endpointManifestVersion={} "
                        + "endpointManifestEntries={}",
                shortHex(op.channelId()),
                peerConfig.chainId(),
                truncatedPeerEndpoints.size(),
                peerConfig.initialTrustAnchor().length(),
                shortHex(peerConfig.initialTrustAnchorId()),
                peerManifest.version(),
                truncatedPeerEndpoints.size());
        ClprGasAccounting.refundUnusedGas(context);
        // Notify the runtime sync orchestrator. If the surrounding transaction
        // rolls back, the orchestrator will self-correct on its next tick by
        // detecting the missing state record.
        channelLifecycle.onChannelActivated(op.channelId());
    }

    private static byte[] buildChannelContext(
            final ClprLedgerConfiguration peerConfig, final ClprCreateChannelTransactionBody op) {
        final byte[] serviceAddressBytes = peerConfig.serviceAddress().toByteArray();
        final byte[] connIdRaw = op.channelId().toByteArray();
        final byte[] connId32 = new byte[32];
        System.arraycopy(connIdRaw, 0, connId32, 0, Math.min(connIdRaw.length, 32));
        final byte[] channelContextBytes = new byte[32 + serviceAddressBytes.length];
        System.arraycopy(connId32, 0, channelContextBytes, 0, 32);
        System.arraycopy(serviceAddressBytes, 0, channelContextBytes, 32, serviceAddressBytes.length);
        return channelContextBytes;
    }

    @NonNull
    private VerifiedConfig verifyPeerConfig(
            @NonNull final ClprVerifier verifier,
            @NonNull final ContractID verifierContract,
            @NonNull final Bytes channelId,
            @NonNull final Bytes configProofBytes,
            @NonNull final Bytes endpointManifestProofBytes,
            @NonNull final HandleContext context) {
        try {
            return verifier.verifyConfig(configProofBytes, channelId, endpointManifestProofBytes, context);
        } catch (final HandleException e) {
            log.debug(
                    "[ClprCreateChannel] verifyConfig FAILED channelId={} verifierContract={} status={} "
                            + "configProofBytes={} configProofHash={} configProofPrefix={}",
                    shortHex(channelId),
                    verifierContract,
                    e.getStatus(),
                    configProofBytes.length(),
                    shortHex(MiscCryptoUtils.keccak256DigestOf(configProofBytes)),
                    shortHex(configProofBytes));
            throw e;
        }
    }

    private static String shortHex(@NonNull final Bytes bytes) {
        final var hex = bytes.toHex();
        if (hex.length() <= 64) {
            return hex;
        }
        return hex.substring(0, 64) + "...";
    }
}
