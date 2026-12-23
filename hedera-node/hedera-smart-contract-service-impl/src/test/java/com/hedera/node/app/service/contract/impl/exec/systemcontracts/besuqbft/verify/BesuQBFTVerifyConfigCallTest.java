// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.contract.impl.exec.systemcontracts.besuqbft.verify;

import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_VERIFIER_CONFIG_FAILED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mockConstruction;

import com.esaulpaugh.headlong.abi.Tuple;
import com.hedera.hapi.node.base.Timestamp;
import com.hedera.hapi.node.state.clpr.ClprEndpoint;
import com.hedera.hapi.node.state.clpr.ClprEndpointManifest;
import com.hedera.hapi.node.state.clpr.ClprLedgerConfiguration;
import com.hedera.hapi.node.state.clpr.ClprServiceEndpoint;
import com.hedera.hapi.node.state.clpr.ClprThrottles;
import com.hedera.node.app.service.clpr.impl.verifier.BesuQbftVerifier;
import com.hedera.node.app.service.clpr.impl.verifier.ProofException;
import com.hedera.node.app.service.contract.impl.exec.systemcontracts.common.Call.PricedResult;
import com.hedera.node.app.service.contract.impl.test.exec.systemcontracts.common.CallTestBase;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import java.math.BigInteger;
import org.hyperledger.besu.evm.frame.MessageFrame;
import org.junit.jupiter.api.Test;
import org.mockito.MockedConstruction;

class BesuQBFTVerifyConfigCallTest extends CallTestBase {
    private static final byte[] STATE_PROOF = {1, 2, 3};

    @Test
    void allowsStaticFrame() {
        assertThat(subject().allowsStaticFrame()).isTrue();
    }

    @Test
    void returnsVerifiedLedgerConfiguration() {
        try (final var ignored = mockVerifier(minimalConfig())) {
            final var result = subject().execute(frame);

            assertThat(result.responseCode()).isEqualTo(SUCCESS);
            assertThat(result.fullResult().result().state()).isEqualTo(MessageFrame.State.COMPLETED_SUCCESS);
        }
    }

    @Test
    void rejectsVerifierPayloadException() {
        try (final var ignored = mockVerifierThrowing(new ProofException("QBFT", "bad proof"))) {
            assertFailed(subject().execute(frame));
        }
    }

    @Test
    void rejectsUnexpectedVerifierException() {
        try (final var ignored = mockVerifierThrowing(new IllegalStateException("boom"))) {
            assertFailed(subject().execute(frame));
        }
    }

    @Test
    void rejectsEmptyInitialTrustAnchor() {
        final var config = ClprLedgerConfiguration.newBuilder()
                .chainId("besu:qbft:testnet")
                .serviceAddress(Bytes.wrap(new byte[20]))
                .build();

        try (final var ignored = mockVerifier(config)) {
            assertFailed(subject().execute(frame));
        }
    }

    @Test
    void manifestEncodingReturns8TupleWithAllConfigFields() throws Exception {
        final byte[] channelId32 = new byte[32];
        channelId32[0] = (byte) 0xAB;
        final ClprThrottles throttles = ClprThrottles.newBuilder()
                .maxMessagesPerBundle(100)
                .maxMessagePayloadBytes(65_536)
                .maxGasPerMessage(1_000_000L)
                .maxQueueDepth(10)
                .maxSyncBytes(2_000_000L)
                .build();
        final var config = ClprLedgerConfiguration.newBuilder()
                .chainId("besu:qbft:testnet")
                .serviceAddress(Bytes.wrap(new byte[20]))
                .initialTrustAnchor(Bytes.wrap(new byte[] {9}))
                .initialTrustAnchorId(Bytes.wrap(new byte[] {8}))
                .throttles(throttles)
                .build();

        try (final var ignored = mockVerifier(config)) {
            final var result = new BesuQBFTVerifyConfigCall(
                            mockEnhancement(), gasCalculator, STATE_PROOF, channelId32, new byte[0])
                    .execute(frame);

            assertThat(result.responseCode()).isEqualTo(SUCCESS);
            assertThat(result.fullResult().result().state()).isEqualTo(MessageFrame.State.COMPLETED_SUCCESS);

            final var decoded = BesuQBFTVerifyConfigTranslator.VERIFY_CONFIG
                    .getOutputs()
                    .decode(result.fullResult().output().toArray());
            // field 0: channelContext = channelId32 ++ serviceAddress
            final byte[] ctx = decoded.get(0);
            assertThat(ctx[0]).isEqualTo((byte) 0xAB);
            // field 1: chainId
            assertThat((String) decoded.get(1)).isEqualTo("besu:qbft:testnet");
            // field 2: serviceAddress
            assertThat(((byte[]) decoded.get(2)).length).isEqualTo(20);
            // field 4: throttles tuple — index 0 = maxMessagesPerBundle, index 2 = maxGasPerMessage
            final Tuple throttlesTuple = decoded.get(4);
            assertThat(((Number) throttlesTuple.get(0)).intValue()).isEqualTo(100);
            assertThat(((BigInteger) throttlesTuple.get(2)).longValue()).isEqualTo(1_000_000L);
            // field 7: no manifest proof supplied → uninitialized manifest (version 0, config's
            // serviceAddress, no endpoints), matching the Solidity verifiers.
            final Tuple manifestTuple = decoded.get(7);
            assertThat(((BigInteger) manifestTuple.get(0)).longValue()).isZero();
            assertThat(((byte[]) manifestTuple.get(1)).length).isEqualTo(20);
            assertThat((Tuple[]) manifestTuple.get(2)).isEmpty();
        }
    }

    @Test
    void returnsProvenManifestVerbatim() {
        final var provenManifest = ClprEndpointManifest.newBuilder()
                .version(3L)
                .serviceAddress(Bytes.wrap(new byte[20]))
                .endpoints(ClprEndpoint.newBuilder()
                        .serviceEndpoint(ClprServiceEndpoint.newBuilder()
                                .ipAddress("10.0.0.1")
                                .port(50211)
                                .build())
                        .build())
                .build();
        final byte[] manifestBytes =
                ClprEndpointManifest.PROTOBUF.toBytes(provenManifest).toByteArray();

        try (final var ignored = mockVerifier(minimalConfig(), manifestBytes)) {
            final var result = subject().execute(frame);

            assertThat(result.responseCode()).isEqualTo(SUCCESS);
            final var decoded = BesuQBFTVerifyConfigTranslator.VERIFY_CONFIG
                    .getOutputs()
                    .decode(result.fullResult().output().toArray());
            final Tuple manifestTuple = decoded.get(7);
            assertThat(((BigInteger) manifestTuple.get(0)).longValue()).isEqualTo(3L);
            final Tuple[] endpoints = manifestTuple.get(2);
            assertThat(endpoints).hasSize(1);
            assertThat((String) endpoints[0].get(0)).isEqualTo("10.0.0.1");
        }
    }

    @Test
    void rejectsMalformedProvenManifest() {
        try (final var ignored = mockVerifier(minimalConfig(), new byte[] {(byte) 0xFF, (byte) 0xFF})) {
            assertFailed(subject().execute(frame));
        }
    }

    @Test
    void encodesThrottlesAtTheSignBitAsUnsigned() {
        // PBJ reads a protobuf uint32 of 2^32 - 1 as the int -1 and a uint64 of 2^64 - 1 as the long -1
        final var config = minimalConfig()
                .copyBuilder()
                .throttles(ClprThrottles.newBuilder()
                        .maxMessagesPerBundle(-1)
                        .maxMessagePayloadBytes(-1)
                        .maxGasPerMessage(-1L)
                        .maxQueueDepth(Integer.MIN_VALUE)
                        .maxSyncBytes(Long.MIN_VALUE)
                        .maxLocalEndpoints(-1)
                        .maxPeerEndpoints(-1))
                .build();
        final long uint32Max = 0xFFFF_FFFFL;
        final BigInteger uint64Max = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);

        try (final var ignored = mockVerifier(config)) {
            final var result = subject().execute(frame);

            assertThat(result.responseCode()).isEqualTo(SUCCESS);
            final Tuple out = BesuQBFTVerifyConfigTranslator.VERIFY_CONFIG
                    .getOutputs()
                    .decode(result.fullResult().output().toArray());
            assertThat((Tuple) out.get(4))
                    .isEqualTo(Tuple.from(
                            uint32Max,
                            BigInteger.valueOf(uint32Max),
                            uint64Max,
                            1L << 31,
                            BigInteger.ONE.shiftLeft(63),
                            uint32Max,
                            uint32Max));
        }
    }

    @Test
    void revertsOnANegativeTimestamp() {
        final var config = minimalConfig()
                .copyBuilder()
                .timestamp(Timestamp.newBuilder().seconds(-1L))
                .build();

        try (final var ignored = mockVerifier(config)) {
            assertFailed(subject().execute(frame));
        }
    }

    @Test
    void encodesATimestampBeyondALongOfNanoseconds() {
        final var config = minimalConfig()
                .copyBuilder()
                .timestamp(Timestamp.newBuilder().seconds(Long.MAX_VALUE))
                .build();

        try (final var ignored = mockVerifier(config)) {
            final var result = subject().execute(frame);

            assertThat(result.responseCode()).isEqualTo(SUCCESS);
            final Tuple out = BesuQBFTVerifyConfigTranslator.VERIFY_CONFIG
                    .getOutputs()
                    .decode(result.fullResult().output().toArray());
            assertThat((BigInteger) out.get(3))
                    .isEqualTo(BigInteger.valueOf(Long.MAX_VALUE).multiply(BigInteger.valueOf(1_000_000_000L)));
        }
    }

    private BesuQBFTVerifyConfigCall subject() {
        return new BesuQBFTVerifyConfigCall(mockEnhancement(), gasCalculator, STATE_PROOF, new byte[32], new byte[0]);
    }

    private static ClprLedgerConfiguration minimalConfig() {
        return ClprLedgerConfiguration.newBuilder()
                .chainId("besu:qbft:testnet")
                .serviceAddress(Bytes.wrap(new byte[20]))
                .initialTrustAnchor(Bytes.wrap(new byte[] {9}))
                .initialTrustAnchorId(Bytes.wrap(new byte[] {8}))
                .build();
    }

    private static MockedConstruction<BesuQbftVerifier> mockVerifier(final ClprLedgerConfiguration config) {
        return mockVerifier(config, new byte[0]);
    }

    private static MockedConstruction<BesuQbftVerifier> mockVerifier(
            final ClprLedgerConfiguration config, final byte[] endpointManifestBytes) {
        return mockConstruction(
                BesuQbftVerifier.class,
                (mock, ctx) -> given(mock.verifyConfigPayload(any(), any()))
                        .willReturn(new BesuQbftVerifier.VerifiedConfig(new byte[32], config, endpointManifestBytes)));
    }

    private static MockedConstruction<BesuQbftVerifier> mockVerifierThrowing(final RuntimeException toThrow) {
        return mockConstruction(
                BesuQbftVerifier.class,
                (mock, ctx) -> given(mock.verifyConfigPayload(any(), any())).willThrow(toThrow));
    }

    private static void assertFailed(final PricedResult result) {
        assertThat(result.responseCode()).isEqualTo(CLPR_VERIFIER_CONFIG_FAILED);
        assertThat(result.fullResult().result().state()).isEqualTo(MessageFrame.State.REVERT);
    }
}
