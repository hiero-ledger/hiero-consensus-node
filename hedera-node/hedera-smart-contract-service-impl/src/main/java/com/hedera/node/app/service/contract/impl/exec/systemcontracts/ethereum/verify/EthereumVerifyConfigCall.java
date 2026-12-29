// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.contract.impl.exec.systemcontracts.ethereum.verify;

import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_VERIFIER_CONFIG_FAILED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.SUCCESS;
import static com.hedera.node.app.service.clpr.impl.verifier.ClprVerifierAbi.manifestStructTuple;
import static com.hedera.node.app.service.contract.impl.exec.systemcontracts.FullResult.ordinalRevertResult;
import static com.hedera.node.app.service.contract.impl.exec.systemcontracts.FullResult.successResult;
import static com.hedera.node.app.service.contract.impl.exec.systemcontracts.common.Call.PricedResult.gasOnly;
import static java.util.Objects.requireNonNull;

import com.esaulpaugh.headlong.abi.Tuple;
import com.hedera.hapi.node.state.clpr.ClprEndpointManifest;
import com.hedera.hapi.node.state.clpr.ClprLedgerConfiguration;
import com.hedera.hapi.node.state.clpr.ClprThrottles;
import com.hedera.node.app.service.clpr.impl.verifier.ProofException;
import com.hedera.node.app.service.clpr.impl.verifier.ethereum.EthereumSyncCommitteeProofVerifier;
import com.hedera.node.app.service.clpr.impl.verifier.ethereum.NativeBlsSignatureVerifier;
import com.hedera.node.app.service.clpr.impl.verifier.ethereum.VerifiedConfig;
import com.hedera.node.app.service.contract.impl.exec.gas.SystemContractGasCalculator;
import com.hedera.node.app.service.contract.impl.exec.systemcontracts.common.AbstractCall;
import com.hedera.node.app.service.contract.impl.hevm.HederaWorldUpdater;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.math.BigInteger;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hyperledger.besu.evm.frame.MessageFrame;

/**
 * Implements the Ethereum verifier system contract's {@code verifyConfig} selector (EVM address
 * {@code 0x171}), mirroring the Hiero TSS verifier (spec §4.8):
 * <ul>
 *   <li><b>Endpoint manifest</b> {@code verifyConfig(bytes,bytes32,bytes)} — config fields plus a {@link ClprEndpointManifest}. For
 *       Ethereum the third argument is a sync-committee proof of the manifest commitment in the peer's CLPR service
 *       storage, signed by a committee of the initial trust anchor. An empty proof yields the uninitialized manifest
 *       (version 0).</li>
 * </ul>
 *
 * <p>The {@code configPayload} is the protobuf {@code EthereumPosLedgerConfigurationPayload} carrying the initial sync
 * committee, the chain-pinning {@code genesisValidatorsRoot}/{@code forkVersion}, and the advertised
 * {@link ClprLedgerConfiguration}. Decoding and verification are delegated to
 * {@link EthereumSyncCommitteeProofVerifier#verifyConfigPayload(byte[], byte[], long)}, which derives the initial trust
 * anchor, attaches it as {@code initial_trust_anchor} / {@code initial_trust_anchor_id}, and proves the manifest
 * under it. The anchor records the frame's consensus time as the time this ledger set it, from which the bundle
 * verifier measures its age.
 */
public class EthereumVerifyConfigCall extends AbstractCall {
    private static final Logger log = LogManager.getLogger(EthereumVerifyConfigCall.class);
    private static final long GAS_REQUIREMENT = 50_000L;

    private final byte[] configPayload;

    @NonNull
    private final byte[] channelId32;

    @NonNull
    private final byte[] manifestProofBytes;

    public EthereumVerifyConfigCall(
            @NonNull final HederaWorldUpdater.Enhancement enhancement,
            @NonNull final SystemContractGasCalculator gasCalculator,
            @NonNull final byte[] configPayload,
            @NonNull final byte[] channelId32,
            @NonNull final byte[] manifestProofBytes) {
        super(gasCalculator, enhancement, true);
        this.configPayload = requireNonNull(configPayload);
        this.channelId32 = requireNonNull(channelId32);
        this.manifestProofBytes = requireNonNull(manifestProofBytes);
    }

    @Override
    public boolean allowsStaticFrame() {
        return true;
    }

    @Override
    public @NonNull PricedResult execute(@NonNull final MessageFrame frame) {
        log.info("[EthereumVerifier] verifyConfig ENTER: configPayload={} bytes", configPayload.length);

        final VerifiedConfig verified = runVerifier(frame.getBlockValues().getTimestamp());
        if (verified == null) {
            return fail();
        }

        final ClprLedgerConfiguration parsed = verified.ledgerConfiguration();
        if (parsed.initialTrustAnchor().length() == 0) {
            log.debug(
                    "[EthereumVerifier] verifyConfig: proven config has empty initial_trust_anchor; rejecting chainId={}",
                    parsed.chainId());
            return fail();
        }

        return manifestSuccess(parsed, verified.endpointManifest());
    }

    /**
     * Runs the config-payload verifier over the payload and the endpoint-manifest proof, recording
     * {@code consensusSeconds} in the initial trust anchor as the time this ledger set it. Returns the verified config,
     * or {@code null} when either is rejected or the verifier errors unexpectedly.
     */
    @Nullable
    private VerifiedConfig runVerifier(final long consensusSeconds) {
        final var verifier = new EthereumSyncCommitteeProofVerifier(NativeBlsSignatureVerifier.INSTANCE);
        final VerifiedConfig verified;
        try {
            verified = verifier.verifyConfigPayload(configPayload, manifestProofBytes, consensusSeconds);
        } catch (final ProofException e) {
            log.info("[EthereumVerifier] verifyConfig: config rejected: {}", e.getMessage());
            return null;
        } catch (final Exception e) {
            log.warn("[EthereumVerifier] verifyConfig: unexpected error", e);
            return null;
        }
        final ClprLedgerConfiguration parsed = verified.ledgerConfiguration();
        log.info(
                "[EthereumVerifier] verifyConfig: verifier returned chainId={}, serviceAddress={}, "
                        + "initialTrustAnchor={} bytes, slot={}",
                parsed.chainId(),
                parsed.serviceAddress(),
                parsed.initialTrustAnchor().length(),
                verified.slot());
        return verified;
    }

    @NonNull
    private PricedResult manifestSuccess(
            @NonNull final ClprLedgerConfiguration parsed, @NonNull final ClprEndpointManifest manifest) {
        final byte[] id32 = requireNonNull(channelId32);
        final byte[] serviceAddressBytes = parsed.serviceAddress().toByteArray();
        final byte[] channelContextBytes = new byte[32 + serviceAddressBytes.length];
        System.arraycopy(id32, 0, channelContextBytes, 0, 32);
        System.arraycopy(serviceAddressBytes, 0, channelContextBytes, 32, serviceAddressBytes.length);

        // headlong requires a Long for each uint32 throttle field and a BigInteger for each uint64 field.
        final ClprThrottles t = parsed.throttlesOrElse(ClprThrottles.DEFAULT);
        final Tuple throttlesTuple = Tuple.from(
                Long.valueOf(t.maxMessagesPerBundle()),
                BigInteger.valueOf(t.maxMessagePayloadBytes()),
                BigInteger.valueOf(t.maxGasPerMessage()),
                Long.valueOf(t.maxQueueDepth()),
                BigInteger.valueOf(t.maxSyncBytes()),
                Long.valueOf(t.maxLocalEndpoints()),
                Long.valueOf(t.maxPeerEndpoints()));

        final var ts = parsed.timestamp();
        final long peerConfigNanos = ts != null ? ts.seconds() * 1_000_000_000L + ts.nanos() : 0L;

        log.debug(
                "[EthereumVerifier] verifyConfigWithManifest EXIT: SUCCESS chainId={} manifestVersion={} manifestEndpoints={}",
                parsed.chainId(),
                manifest.version(),
                manifest.endpoints().size());
        return gasOnly(
                successResult(
                        EthereumVerifyConfigTranslator.VERIFY_CONFIG
                                .getOutputs()
                                .encode(Tuple.from(
                                        channelContextBytes,
                                        parsed.chainId(),
                                        serviceAddressBytes,
                                        BigInteger.valueOf(peerConfigNanos),
                                        throttlesTuple,
                                        parsed.initialTrustAnchor().toByteArray(),
                                        parsed.initialTrustAnchorId().toByteArray(),
                                        manifestStructTuple(manifest))),
                        GAS_REQUIREMENT),
                SUCCESS,
                false);
    }

    @NonNull
    private PricedResult fail() {
        return gasOnly(
                ordinalRevertResult(CLPR_VERIFIER_CONFIG_FAILED, GAS_REQUIREMENT), CLPR_VERIFIER_CONFIG_FAILED, false);
    }
}
