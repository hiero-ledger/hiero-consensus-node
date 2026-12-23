// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.clpr.impl.verifier;

import static com.hedera.hapi.node.base.HederaFunctionality.CONTRACT_CALL;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_BUNDLE_VERIFICATION_FAILED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_VERIFIER_CONFIG_FAILED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CONTRACT_REVERT_EXECUTED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INSUFFICIENT_GAS;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INSUFFICIENT_PAYER_BALANCE;
import static com.hedera.hapi.node.base.ResponseCodeEnum.MAX_CHILD_RECORDS_EXCEEDED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.MAX_GAS_LIMIT_EXCEEDED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.SUCCESS;
import static com.hedera.hapi.node.base.SubType.DEFAULT;
import static com.hedera.node.app.service.clpr.ClprServiceConstants.CLPR_EVM_ADDRESS_BYTES;
import static com.hedera.node.app.service.clpr.ClprServiceConstants.CLPR_SERVICE_ACCOUNT_ID;
import static com.hedera.node.app.spi.fees.NoopFeeCharging.DISPATCH_ONLY_NOOP_FEE_CHARGING;
import static com.hedera.node.app.spi.fixtures.workflows.ExceptionConditions.responseCode;
import static com.hedera.node.app.spi.workflows.HandleContext.DispatchMetadata.Type.CLPR_DISPATCH;
import static com.hedera.node.app.spi.workflows.HandleContext.DispatchMetadata.Type.CLPR_VERIFIER;
import static com.hedera.node.app.spi.workflows.HandleContext.DispatchMetadata.Type.CONTRACT_GAS_USAGE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.esaulpaugh.headlong.abi.Function;
import com.esaulpaugh.headlong.abi.Tuple;
import com.esaulpaugh.headlong.abi.TupleType;
import com.hedera.hapi.block.stream.MerklePath;
import com.hedera.hapi.block.stream.SiblingNode;
import com.hedera.hapi.block.stream.StateProof;
import com.hedera.hapi.node.base.AccountID;
import com.hedera.hapi.node.base.ContractID;
import com.hedera.hapi.node.base.FeeData;
import com.hedera.hapi.node.base.Key;
import com.hedera.hapi.node.base.Timestamp;
import com.hedera.hapi.node.state.clpr.ClprEndpoint;
import com.hedera.hapi.node.state.clpr.ClprEndpointManifest;
import com.hedera.hapi.node.state.clpr.ClprLedgerConfiguration;
import com.hedera.hapi.node.state.clpr.ClprServiceEndpoint;
import com.hedera.hapi.node.state.clpr.ClprThrottles;
import com.hedera.hapi.node.transaction.ExchangeRate;
import com.hedera.node.app.hapi.utils.blocks.HashUtils;
import com.hedera.node.app.service.clpr.impl.ClprGasAccounting;
import com.hedera.node.app.service.token.records.HookDispatchStreamBuilder;
import com.hedera.node.app.spi.fees.ExchangeRateInfo;
import com.hedera.node.app.spi.fees.ResourcePriceCalculator;
import com.hedera.node.app.spi.workflows.ClprDispatchMetadata;
import com.hedera.node.app.spi.workflows.ContractGasUsage;
import com.hedera.node.app.spi.workflows.DispatchOptions;
import com.hedera.node.app.spi.workflows.FunctionalityResourcePrices;
import com.hedera.node.app.spi.workflows.HandleContext;
import com.hedera.node.app.spi.workflows.HandleException;
import com.hedera.node.app.spi.workflows.record.StreamBuilder;
import com.hedera.node.config.testfixtures.HederaTestConfigBuilder;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.config.api.Configuration;
import java.math.BigInteger;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.stream.Stream;
import org.hiero.base.crypto.DigestType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Unit test for {@link EvmClprVerifier#verifyConfig}, which dispatches to the channel's verifier
 * contract and decodes the ABI-encoded tuple return. It uses the manifest-aware ABI
 * {@code verifyConfig(bytes,bytes32,bytes)}. The verifier's {@code context.dispatch(...)} is mocked
 * to return the raw ABI tuple the contract would produce, so no real proof/TSS machinery is involved.
 */
@ExtendWith(MockitoExtension.class)
class EvmClprVerifierTest {

    private static final ContractID VERIFIER =
            ContractID.newBuilder().contractNum(0x16eL).build();
    private static final AccountID PAYER = AccountID.newBuilder().accountNum(2L).build();
    private static final long MAX_GAS_PER_TRANSACTION = 15_000_000L;
    private static final long MAX_GAS_PER_SEC = 8_000_000L;
    private static final byte[] SERVICE_ADDR = new byte[20];

    // Manifest-aware config return tuple — single-sourced with the producer + consumer via ClprVerifierAbi.
    private static final TupleType<Tuple> CONFIG_RETURN = ClprVerifierAbi.VERIFY_CONFIG_RETURN;
    // Manifest-aware bundle return tuple — single-sourced with the producer + consumer via ClprVerifierAbi.
    private static final TupleType<Tuple> BUNDLE_RETURN = ClprVerifierAbi.VERIFY_BUNDLE_RETURN;

    @Mock
    private HandleContext context;

    @Mock
    private HookDispatchStreamBuilder dispatchResult;

    @Mock
    private HandleContext.SavepointStack savepointStack;

    private final EvmClprVerifier subject = new EvmClprVerifier(VERIFIER);

    @Test
    @DisplayName("returns the proven config and the state-proven manifest from the tuple return")
    void verifyConfigWithManifestReturnsProvenConfigAndManifest() {
        givenConfig();
        givenDispatchReturns(configWithManifestReturn("295", SERVICE_ADDR, 3L));

        final var verified = subject.verifyConfig(Bytes.EMPTY, Bytes.EMPTY, Bytes.EMPTY, context);

        assertThat(verified.config().chainId()).isEqualTo("295");
        assertThat(verified.config().serviceAddress()).isEqualTo(Bytes.wrap(SERVICE_ADDR));
        assertThat(verified.manifest().version()).isEqualTo(3L);
        assertThat(verified.manifest().serviceAddress()).isEqualTo(Bytes.wrap(SERVICE_ADDR));
    }

    @Test
    @DisplayName("reads back exactly what encodeVerifyConfigReturn encodes, at the unsigned and timestamp limits")
    void verifyConfigReadsBackTheEncodedReturn() {
        // PBJ holds the maximum unsigned value as -1.
        final var config = ClprLedgerConfiguration.newBuilder()
                .chainId("295")
                .serviceAddress(Bytes.wrap(SERVICE_ADDR))
                .timestamp(Timestamp.newBuilder().seconds(Long.MAX_VALUE).nanos(999_999_999))
                .throttles(ClprThrottles.newBuilder()
                        .maxMessagesPerBundle(-1)
                        .maxMessagePayloadBytes(-1)
                        .maxGasPerMessage(-1L)
                        .maxQueueDepth(-1)
                        .maxSyncBytes(-1L)
                        .maxLocalEndpoints(-1)
                        .maxPeerEndpoints(-1))
                .initialTrustAnchor(Bytes.wrap(new byte[] {1}))
                .initialTrustAnchorId(Bytes.wrap(new byte[] {2}))
                .build();
        final var manifest = ClprEndpointManifest.newBuilder()
                .version(-1L)
                .serviceAddress(Bytes.wrap(SERVICE_ADDR))
                .endpoints(ClprEndpoint.newBuilder()
                        .serviceEndpoint(
                                ClprServiceEndpoint.newBuilder().ipAddress("h").port(-1))
                        .build())
                .build();
        final var encoded = ClprVerifierAbi.encodeVerifyConfigReturn(new byte[32], config, manifest);
        assertThat(encoded).isNotNull();
        givenConfig();
        givenDispatchReturns(Bytes.wrap(encoded.array()));

        final var verified = subject.verifyConfig(Bytes.EMPTY, Bytes.EMPTY, Bytes.EMPTY, context);

        assertThat(verified.config()).isEqualTo(config);
        assertThat(verified.manifest()).isEqualTo(manifest);
    }

    @Test
    @DisplayName("a config timestamp whose seconds do not fit an int64 reverts")
    void verifyConfigRejectsATimestampBeyondInt64Seconds() {
        final var tooLate = BigInteger.ONE.shiftLeft(63).multiply(BigInteger.valueOf(1_000_000_000L));
        givenConfig();
        givenDispatchReturns(configWithManifestReturn("295", SERVICE_ADDR, 3L, tooLate));

        assertThatThrownBy(() -> subject.verifyConfig(Bytes.EMPTY, Bytes.EMPTY, Bytes.EMPTY, context))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_VERIFIER_CONFIG_FAILED));
    }

    @Test
    @DisplayName("a bundle manifest version at or above 2^63 is present, not absent")
    void verifyBundleKeepsAManifestVersionAtTheSignBit() {
        givenConfig();
        givenDispatchReturns(bundleWithManifestReturn(1L, Long.MIN_VALUE, SERVICE_ADDR));

        final var content = subject.verifyBundle(Bytes.EMPTY, Bytes.EMPTY, Bytes.EMPTY, context);

        assertThat(content.newEndpointManifestOrThrow().version()).isEqualTo(Long.MIN_VALUE);
    }

    @Test
    @DisplayName("manifest-aware: a return that is not a well-formed config tuple reverts")
    void verifyConfigWithManifestMalformedTupleReverts() {
        givenConfig();
        givenDispatchReturns(Bytes.wrap(new byte[] {(byte) 0xff, (byte) 0xff}));

        assertThatThrownBy(() -> subject.verifyConfig(Bytes.EMPTY, Bytes.EMPTY, Bytes.EMPTY, context))
                .isInstanceOf(HandleException.class);
    }

    /** Verifies that a config return must consume the entire encoded response. */
    @Test
    void verifyConfigRejectsTrailingReturnData() {
        givenConfig();
        final var canonical = configWithManifestReturn("295", SERVICE_ADDR, 3L).toByteArray();
        givenDispatchReturns(Bytes.wrap(Arrays.copyOf(canonical, canonical.length + 32)));

        assertThatThrownBy(() -> subject.verifyConfig(Bytes.EMPTY, Bytes.EMPTY, Bytes.EMPTY, context))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_VERIFIER_CONFIG_FAILED));
    }

    @Test
    @DisplayName("Verifier dispatch suppresses its child fee but allows EVM gas collection")
    void verifierDispatchAllowsEvmGasCollection() {
        givenConfig();
        givenDispatchReturns(configWithManifestReturn("295", SERVICE_ADDR, 1L));

        subject.verifyConfig(Bytes.EMPTY, Bytes.EMPTY, Bytes.EMPTY, context);

        final var optionsCaptor = ArgumentCaptor.forClass(DispatchOptions.class);
        verify(context).dispatch(optionsCaptor.capture());
        final var options = optionsCaptor.getValue();
        assertThat(options.customFeeCharging()).isSameAs(DISPATCH_ONLY_NOOP_FEE_CHARGING);
        assertThat(options.dispatchMetadata().getMetadata(CLPR_VERIFIER, Boolean.class))
                .contains(true);
        final var metadata = options.dispatchMetadata()
                .getMetadata(CLPR_DISPATCH, ClprDispatchMetadata.class)
                .orElseThrow();
        assertThat(metadata.senderId()).isEqualTo(CLPR_SERVICE_ACCOUNT_ID);
        assertThat(metadata.senderAddress()).isEqualTo(CLPR_EVM_ADDRESS_BYTES);
    }

    @Test
    @DisplayName("Verifier dispatch treats no key as signed")
    void verifierDispatchTreatsNoKeyAsSigned() {
        givenConfig();
        givenDispatchReturns(configWithManifestReturn("295", SERVICE_ADDR, 1L));

        subject.verifyConfig(Bytes.EMPTY, Bytes.EMPTY, Bytes.EMPTY, context);

        final var optionsCaptor = ArgumentCaptor.forClass(DispatchOptions.class);
        verify(context).dispatch(optionsCaptor.capture());
        final var keyVerifier = optionsCaptor.getValue().effectiveKeyVerifier();
        assertThat(keyVerifier).isNotNull();
        assertThat(keyVerifier.test(
                        Key.newBuilder().ed25519(Bytes.wrap(new byte[32])).build()))
                .isFalse();
    }

    @Test
    @DisplayName(
            "verifyBundleWithManifest: nextMessageId == 0 sentinel decodes to a manifest-only content (null metadata)")
    void verifyBundleWithManifestManifestOnlySentinelDecodesToNullMetadata() {
        givenConfig();
        givenDispatchReturns(bundleWithManifestReturn(0L, 7L, SERVICE_ADDR));

        final var content = subject.verifyBundle(Bytes.EMPTY, Bytes.EMPTY, Bytes.EMPTY, context);

        // Metadata-absent sentinel → null metadata so ClprSubmitBundleHandler takes its state-update-only path.
        assertThat(content.metadata()).isNull();
        assertThat(content.messages()).isEmpty();
        assertThat(content.newEndpointManifest()).isNotNull();
        assertThat(content.newEndpointManifest().version()).isEqualTo(7L);
        assertThat(content.newEndpointManifest().serviceAddress()).isEqualTo(Bytes.wrap(SERVICE_ADDR));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void returnsTimestampOnlyWhenItAuthenticatesAgainstTheVerifiedBlock(final boolean matchingTimestamp) {
        givenConfig();
        givenDispatchReturns(bundleWithManifestReturn(0L, 7L, SERVICE_ADDR));
        final var digest = DigestType.SHA_384.buildDigest();
        final var timestamp = new Timestamp(100L, 50);
        final var serializedTimestamp = Timestamp.PROTOBUF.toBytes(timestamp);
        final var stateLeaf = Bytes.wrap(new byte[] {1, 2, 3});
        final var statePath = MerklePath.newBuilder()
                .stateItemLeaf(stateLeaf)
                .siblings(SiblingNode.newBuilder()
                        .isLeft(true)
                        .hash(Bytes.wrap(HashUtils.computeRawLeafHash(digest, serializedTimestamp)))
                        .build())
                .nextPathIndex(-1)
                .build();
        final var timestampPath = MerklePath.newBuilder()
                .timestampLeaf(
                        matchingTimestamp ? serializedTimestamp : Timestamp.PROTOBUF.toBytes(new Timestamp(101L, 0)))
                .siblings(SiblingNode.newBuilder()
                        .hash(Bytes.wrap(HashUtils.computeVirtualMapStateLeafHash(digest, stateLeaf)))
                        .build())
                .nextPathIndex(-1)
                .build();
        final var payload = StateProof.PROTOBUF.toBytes(
                StateProof.newBuilder().paths(statePath, timestampPath).build());

        final var content = subject.verifyBundle(payload, Bytes.EMPTY, Bytes.EMPTY, context);

        assertThat(content.manifestProofTimestamp()).isEqualTo(matchingTimestamp ? timestamp : null);
    }

    @Test
    @DisplayName("verifyBundleWithManifest: a normal bundle (nextMessageId >= 1) keeps its queue metadata")
    void verifyBundleWithManifestNormalBundleKeepsMetadata() {
        givenConfig();
        // manifestVersion 0 = absent; nextMessageId 1 = a real (non-sentinel) bundle.
        givenDispatchReturns(bundleWithManifestReturn(1L, 0L, SERVICE_ADDR));

        final var content = subject.verifyBundle(Bytes.EMPTY, Bytes.EMPTY, Bytes.EMPTY, context);

        assertThat(content.metadata()).isNotNull();
        assertThat(content.metadata().nextMessageId()).isEqualTo(1L);
        assertThat(content.newEndpointManifest()).isNull();
    }

    @Test
    @DisplayName("verifyBundle: the sixth metadata member decodes to the sender's view of our manifest version")
    void verifyBundleDecodesPeerObservedEndpointManifestVersion() {
        givenConfig();
        givenDispatchReturns(bundleWithManifestReturn(1L, 0L, SERVICE_ADDR, 9L));

        final var content = subject.verifyBundle(Bytes.EMPTY, Bytes.EMPTY, Bytes.EMPTY, context);

        assertThat(content.metadata()).isNotNull();
        assertThat(content.metadata().endpointManifestVersion()).isEqualTo(9L);
    }

    @Test
    void verifyBundleLocallyEncodesTheSameVerifierCallWithoutDispatch() {
        final var bundlePayload = Bytes.wrap(new byte[33]);
        final var trustAnchor = Bytes.fromHex("abcd");
        final var channelContext = Bytes.wrap(new byte[52]);
        final var expectedCall = Bytes.wrap(new Function("verifyBundle(bytes,bytes,bytes)", "()")
                .encodeCall(
                        Tuple.of(bundlePayload.toByteArray(), trustAnchor.toByteArray(), channelContext.toByteArray()))
                .array());

        final var content = subject.verifyBundleLocally(bundlePayload, trustAnchor, channelContext, callData -> {
            assertThat(callData).isEqualTo(expectedCall);
            return bundleWithManifestReturn(1L, 0L, SERVICE_ADDR, 9L);
        });

        assertThat(content.metadata().endpointManifestVersion()).isEqualTo(9L);
        verifyNoInteractions(context, dispatchResult);
    }

    @Test
    void verifyBundleLocallyDecodesTrustAnchorAndEndpointManifest() {
        final var trustAnchor = Bytes.fromHex("aabbcc");
        final var trustAnchorId = Bytes.fromHex("ddeeff");
        final var endpoint = Tuple.of("127.0.0.1", 50211L, new byte[] {1, 2}, new byte[] {3, 4});
        final var manifest = Tuple.of(BigInteger.valueOf(7L), SERVICE_ADDR, new Tuple[] {endpoint});
        final var rawReturn = Bytes.wrap(BUNDLE_RETURN
                .encode(Tuple.of(
                        ClprVerifierAbi.absentMetadataTuple(),
                        new byte[0][],
                        trustAnchor.toByteArray(),
                        trustAnchorId.toByteArray(),
                        manifest))
                .array());

        final var content = subject.verifyBundleLocally(Bytes.EMPTY, Bytes.EMPTY, Bytes.EMPTY, ignored -> rawReturn);

        assertThat(content.metadata()).isNull();
        assertThat(content.newTrustAnchor()).isEqualTo(trustAnchor);
        assertThat(content.newTrustAnchorId()).isEqualTo(trustAnchorId);
        final var decodedManifest = content.newEndpointManifestOrThrow();
        assertThat(decodedManifest.version()).isEqualTo(7L);
        assertThat(decodedManifest.serviceAddress()).isEqualTo(Bytes.wrap(SERVICE_ADDR));
        assertThat(decodedManifest.endpoints()).hasSize(1);
        final var decodedEndpoint = decodedManifest.endpoints().getFirst();
        assertThat(decodedEndpoint.serviceEndpointOrThrow().ipAddress()).isEqualTo("127.0.0.1");
        assertThat(decodedEndpoint.serviceEndpointOrThrow().port()).isEqualTo(50211);
        assertThat(decodedEndpoint.tlsCertificate()).isEqualTo(Bytes.fromHex("0102"));
        assertThat(decodedEndpoint.accountId()).isEqualTo(Bytes.fromHex("0304"));
        verifyNoInteractions(context, dispatchResult);
    }

    /** Verifies that message payloads must appear in ABI array order. */
    @Test
    void verifyBundleRejectsOutOfOrderMessageOffsets() {
        final var manifest = Tuple.of(BigInteger.ZERO, SERVICE_ADDR, new Tuple[0]);
        final var encoded = BUNDLE_RETURN.encode(Tuple.of(
                ClprVerifierAbi.absentMetadataTuple(),
                new byte[][] {new byte[0], new byte[0]},
                new byte[0],
                new byte[0],
                manifest));
        final int wordSize = 32;
        // The six-word metadata tuple precedes the message array offset.
        final int messageArray = encoded.getInt(7 * wordSize - Integer.BYTES);
        final int firstOffset = messageArray + 2 * wordSize - Integer.BYTES;
        final int secondOffset = firstOffset + wordSize;
        final int first = encoded.getInt(firstOffset);
        encoded.putInt(firstOffset, encoded.getInt(secondOffset));
        encoded.putInt(secondOffset, first);

        givenConfig();
        givenDispatchReturns(Bytes.wrap(encoded.array()));

        assertThatThrownBy(() -> subject.verifyBundle(Bytes.EMPTY, Bytes.EMPTY, Bytes.EMPTY, context))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_BUNDLE_VERIFICATION_FAILED));
    }

    /**
     * Verifies that message payload offsets cannot all point at one large payload. Plain Headlong decodes such a
     * return into a copy of that payload per offset, so decoding work grows with the number of offsets rather than
     * the return's size.
     */
    @Test
    void verifyBundleRejectsMessageOffsetsAliasingOnePayload() {
        final int aliases = 1_000;
        final int payloadBytes = 8_192;
        final var messages = new byte[aliases][];
        messages[0] = new byte[payloadBytes];
        Arrays.fill(messages, 1, aliases, new byte[0]);
        final var manifest = Tuple.of(BigInteger.ZERO, SERVICE_ADDR, new Tuple[0]);
        final var encoded = BUNDLE_RETURN.encode(
                Tuple.of(ClprVerifierAbi.absentMetadataTuple(), messages, new byte[0], new byte[0], manifest));
        final int wordSize = 32;
        // The six-word metadata tuple precedes the message array offset; each element offset follows the length word
        final int messageArray = encoded.getInt(7 * wordSize - Integer.BYTES);
        final int firstOffset = encoded.getInt(messageArray + 2 * wordSize - Integer.BYTES);
        for (int i = 1; i < aliases; i++) {
            encoded.putInt(messageArray + (i + 2) * wordSize - Integer.BYTES, firstOffset);
        }
        final byte[] aliased = encoded.array();
        // Plain Headlong turns this return of about 100 KB into about 8 MB of message payloads
        final byte[][] lenientMessages = BUNDLE_RETURN.decode(aliased).get(1);
        assertThat(aliased.length).isLessThan(128 * 1024);
        assertThat(Arrays.stream(lenientMessages)
                        .mapToLong(message -> message.length)
                        .sum())
                .isEqualTo((long) aliases * payloadBytes);

        givenConfig();
        givenDispatchReturns(Bytes.wrap(aliased));

        assertThatThrownBy(() -> subject.verifyBundle(Bytes.EMPTY, Bytes.EMPTY, Bytes.EMPTY, context))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_BUNDLE_VERIFICATION_FAILED));
    }

    @ParameterizedTest
    @MethodSource("invalidLocalEvmResults")
    void verifyBundleLocallyRejectsMissingOrMalformedResults(final Bytes result) {
        assertThatThrownBy(() -> subject.verifyBundleLocally(Bytes.EMPTY, Bytes.EMPTY, Bytes.EMPTY, ignored -> result))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_BUNDLE_VERIFICATION_FAILED));
        verifyNoInteractions(context, dispatchResult);
    }

    private static Stream<Bytes> invalidLocalEvmResults() {
        return Stream.of(null, Bytes.EMPTY, Bytes.fromHex("ffff"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void verifierGasIsPricedAndUnusedGasRefunded(final boolean configCall) {
        givenPricedConfig(true);
        givenDispatchReturns(
                configCall
                        ? configWithManifestReturn("295", SERVICE_ADDR, 1L)
                        : bundleWithManifestReturn(1L, 0L, SERVICE_ADDR));
        givenDispatchGasUsed(400L);

        if (configCall) {
            subject.verifyConfig(Bytes.EMPTY, Bytes.EMPTY, Bytes.EMPTY, context);
        } else {
            subject.verifyBundle(Bytes.EMPTY, Bytes.EMPTY, Bytes.EMPTY, context);
        }

        ClprGasAccounting.refundUnusedGas(context);
        verify(context).tryToCharge(PAYER, 21_000L);
        verify(context).refundHandlerCharge(PAYER, 12_600L);
    }

    @Test
    void revertedVerifierStillPaysForActualGas() {
        givenPricedConfig(true);
        givenDispatchReturns(Bytes.EMPTY);
        given(dispatchResult.status()).willReturn(CONTRACT_REVERT_EXECUTED);
        givenDispatchGasUsed(400L);

        assertThatThrownBy(() -> subject.verifyConfig(Bytes.EMPTY, Bytes.EMPTY, Bytes.EMPTY, context))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_VERIFIER_CONFIG_FAILED));
        verify(context).tryToCharge(PAYER, 21_000L);
        verify(context, never()).refundHandlerCharge(any(), org.mockito.ArgumentMatchers.anyLong());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void verifierOutOfGasFailsWithTheCallFailureCodeAndPaysForItsGas(final boolean configCall) {
        givenPricedConfig(true);
        givenDispatchReturns(Bytes.EMPTY);
        given(dispatchResult.status()).willReturn(INSUFFICIENT_GAS);
        givenDispatchGasUsed(1000L);
        final var failureCode = configCall ? CLPR_VERIFIER_CONFIG_FAILED : CLPR_BUNDLE_VERIFICATION_FAILED;

        assertThatThrownBy(() -> {
                    if (configCall) {
                        subject.verifyConfig(Bytes.EMPTY, Bytes.EMPTY, Bytes.EMPTY, context);
                    } else {
                        subject.verifyBundle(Bytes.EMPTY, Bytes.EMPTY, Bytes.EMPTY, context);
                    }
                })
                .isInstanceOf(HandleException.class)
                .has(responseCode(failureCode));
        verify(context).tryToCharge(PAYER, 21_000L);
        verify(context, never()).refundHandlerCharge(any(), anyLong());
    }

    @Test
    void underfundedVerifierIsNotDispatched() {
        givenPricedConfig(false);

        assertThatThrownBy(() -> subject.verifyConfig(Bytes.EMPTY, Bytes.EMPTY, Bytes.EMPTY, context))
                .isInstanceOf(HandleException.class)
                .has(responseCode(INSUFFICIENT_PAYER_BALANCE));
        verify(context, never()).dispatch(any(DispatchOptions.class));
        verify(context, never()).refundHandlerCharge(any(), org.mockito.ArgumentMatchers.anyLong());
    }

    @Test
    void verifierWithoutExecutionGasReportRefundsPrepayment() {
        givenPricedConfig(true);
        givenDispatchReturns(configWithManifestReturn("295", SERVICE_ADDR, 1L));

        subject.verifyConfig(Bytes.EMPTY, Bytes.EMPTY, Bytes.EMPTY, context);

        ClprGasAccounting.refundUnusedGas(context);
        verify(context).tryToCharge(PAYER, 21_000L);
        verify(context).refundHandlerCharge(PAYER, 21_000L);
    }

    @Test
    void verifierDispatchWithoutResultDoesNotPreserveAnyGasCharge() {
        givenPricedConfig(true);
        given(context.dispatch(any(DispatchOptions.class))).willReturn(null);

        assertThatThrownBy(() -> subject.verifyConfig(Bytes.EMPTY, Bytes.EMPTY, Bytes.EMPTY, context))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_VERIFIER_CONFIG_FAILED));
        verify(context).tryToCharge(PAYER, 21_000L);
        verify(context, never()).refundHandlerCharge(any(), org.mockito.ArgumentMatchers.anyLong());
        final var failure = new HandleException(CLPR_VERIFIER_CONFIG_FAILED);
        assertThat(ClprGasAccounting.preservingChargesOnRollback(context, failure))
                .isSameAs(failure);
    }

    @Test
    void verifierDispatchFailureBeforeExecutionDoesNotPreserveAnyGasCharge() {
        givenPricedConfig(true);
        given(context.dispatch(any(DispatchOptions.class))).willThrow(new HandleException(MAX_CHILD_RECORDS_EXCEEDED));

        assertThatThrownBy(() -> subject.verifyConfig(Bytes.EMPTY, Bytes.EMPTY, Bytes.EMPTY, context))
                .isInstanceOf(HandleException.class)
                .has(responseCode(MAX_CHILD_RECORDS_EXCEEDED));
        verify(context).tryToCharge(PAYER, 21_000L);
        verify(context, never()).refundHandlerCharge(any(), org.mockito.ArgumentMatchers.anyLong());
        final var failure = new HandleException(MAX_CHILD_RECORDS_EXCEEDED);
        assertThat(ClprGasAccounting.preservingChargesOnRollback(context, failure))
                .isSameAs(failure);
    }

    @Test
    void verifierDispatchCanCreateOnlyAStandaloneContractCallsRecords() {
        givenConfig();
        givenDispatchReturns(configWithManifestReturn("295", SERVICE_ADDR, 1L));

        subject.verifyConfig(Bytes.EMPTY, Bytes.EMPTY, Bytes.EMPTY, context);

        // Its own record and the default consensus.handle.maxFollowingRecords
        final var order = inOrder(savepointStack, context);
        order.verify(savepointStack).createSavepoint(1 + 50);
        order.verify(context).dispatch(any(DispatchOptions.class));
        order.verify(savepointStack).commit();
        verify(savepointStack, never()).rollback();
    }

    @Test
    void verifierDispatchFailureStillClosesItsSavepoint() {
        givenPricedConfig(true);
        given(context.dispatch(any(DispatchOptions.class))).willThrow(new HandleException(MAX_CHILD_RECORDS_EXCEEDED));

        assertThatThrownBy(() -> subject.verifyConfig(Bytes.EMPTY, Bytes.EMPTY, Bytes.EMPTY, context))
                .isInstanceOf(HandleException.class)
                .has(responseCode(MAX_CHILD_RECORDS_EXCEEDED));
        verify(savepointStack).createSavepoint(1 + 50);
        verify(savepointStack).commit();
    }

    @Test
    void zeroVerifierLimitReportsInsufficientGasInsteadOfBalance() {
        given(context.configuration())
                .willReturn(HederaTestConfigBuilder.create()
                        .withValue("clpr.verifierGasLimit", 0L)
                        .getOrCreateConfig());

        assertThatThrownBy(() -> subject.verifyConfig(Bytes.EMPTY, Bytes.EMPTY, Bytes.EMPTY, context))
                .isInstanceOf(HandleException.class)
                .has(responseCode(INSUFFICIENT_GAS));
        verify(context, never()).dispatch(any(DispatchOptions.class));
        verify(context, never()).tryToCharge(any(), org.mockito.ArgumentMatchers.anyLong());
    }

    @Test
    void oversizedVerifierLimitReportsGasLimitInsteadOfBalance() {
        given(context.configuration())
                .willReturn(HederaTestConfigBuilder.create()
                        .withValue("clpr.verifierGasLimit", 1001L)
                        .withValue("contracts.maxGasPerTransaction", 1000L)
                        .getOrCreateConfig());

        assertThatThrownBy(() -> subject.verifyConfig(Bytes.EMPTY, Bytes.EMPTY, Bytes.EMPTY, context))
                .isInstanceOf(HandleException.class)
                .has(responseCode(MAX_GAS_LIMIT_EXCEEDED));
        verify(context, never()).dispatch(any(DispatchOptions.class));
        verify(context, never()).tryToCharge(any(), org.mockito.ArgumentMatchers.anyLong());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void verifierLimitAboveEffectiveMaxGasPerTransactionReportsGasLimit(final boolean throttleByGas) {
        given(context.configuration())
                .willReturn(configWithGasLimits(throttleByGas, effectiveMaxGasPerTransaction(throttleByGas) + 1));

        assertThatThrownBy(() -> subject.verifyConfig(Bytes.EMPTY, Bytes.EMPTY, Bytes.EMPTY, context))
                .isInstanceOf(HandleException.class)
                .has(responseCode(MAX_GAS_LIMIT_EXCEEDED));
        verify(context, never()).dispatch(any(DispatchOptions.class));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void verifierLimitAtEffectiveMaxGasPerTransactionIsDispatched(final boolean throttleByGas) {
        final var gasLimit = effectiveMaxGasPerTransaction(throttleByGas);
        givenConfig();
        given(context.configuration()).willReturn(configWithGasLimits(throttleByGas, gasLimit));
        givenDispatchReturns(bundleWithManifestReturn(1L, 0L, SERVICE_ADDR));
        givenDispatchGasUsed(400L);

        subject.verifyBundle(Bytes.EMPTY, Bytes.EMPTY, Bytes.EMPTY, context);

        final var captor = ArgumentCaptor.forClass(DispatchOptions.class);
        verify(context).dispatch(captor.capture());
        assertThat(captor.getValue().body().contractCallOrThrow().gas()).isEqualTo(gasLimit);
    }

    @Test
    void realVerifierDispatchReservesItsAllowanceOnlyOnceFromCallbackBudget() {
        givenConfig();
        given(context.configuration())
                .willReturn(HederaTestConfigBuilder.create()
                        .withValue("clpr.verifierGasLimit", 1000L)
                        .withValue("contracts.maxGasPerTransaction", 5000L)
                        .getOrCreateConfig());
        givenDispatchReturns(bundleWithManifestReturn(1L, 0L, SERVICE_ADDR));
        givenDispatchGasUsed(400L);

        subject.verifyBundle(Bytes.EMPTY, Bytes.EMPTY, Bytes.EMPTY, context);

        assertThat(ClprGasAccounting.forContext(context).availableApplicationGas(5000L))
                .isEqualTo(4000L);
    }

    @Test
    void exhaustedParentGasReportsGasLimitInsteadOfBalance() {
        givenConfig();
        given(context.configuration())
                .willReturn(HederaTestConfigBuilder.create()
                        .withValue("clpr.verifierGasLimit", 1000L)
                        .withValue("contracts.maxGasPerTransaction", 1000L)
                        .getOrCreateConfig());
        givenDispatchReturns(bundleWithManifestReturn(1L, 0L, SERVICE_ADDR));
        subject.verifyBundle(Bytes.EMPTY, Bytes.EMPTY, Bytes.EMPTY, context);

        assertThatThrownBy(() -> subject.verifyBundle(Bytes.EMPTY, Bytes.EMPTY, Bytes.EMPTY, context))
                .isInstanceOf(HandleException.class)
                .has(responseCode(MAX_GAS_LIMIT_EXCEEDED));
        verify(context).dispatch(any(DispatchOptions.class));
    }

    private void givenPricedConfig(final boolean solvent) {
        final var cfg = HederaTestConfigBuilder.create()
                .withValue("clpr.verifierGasLimit", 1000L)
                .withValue("contracts.maxGasPerTransaction", 1000L)
                .getOrCreateConfig();
        given(context.configuration()).willReturn(cfg);
        given(context.dispatchMetadata()).willReturn(new HandleContext.DispatchMetadata(new HashMap<>()));
        givenBaseBuilder();
        given(context.payer()).willReturn(PAYER);
        given(context.getGasPriceInTinycents()).willReturn(2L);
        final var prices = mock(ResourcePriceCalculator.class);
        given(context.resourcePriceCalculator()).willReturn(prices);
        given(prices.resourcePricesFor(CONTRACT_CALL, DEFAULT))
                .willReturn(new FunctionalityResourcePrices(FeeData.DEFAULT, 3L));
        final var rates = mock(ExchangeRateInfo.class);
        given(context.exchangeRateInfo()).willReturn(rates);
        given(context.consensusNow()).willReturn(Instant.EPOCH);
        given(rates.activeRate(Instant.EPOCH))
                .willReturn(ExchangeRate.newBuilder().hbarEquiv(7).centEquiv(2).build());
        given(context.tryToCharge(PAYER, 21_000L)).willReturn(solvent);
    }

    // ---- helpers ----

    private static Configuration configWithGasLimits(final boolean throttleByGas, final long verifierGasLimit) {
        return HederaTestConfigBuilder.create()
                .withValue("clpr.verifierGasLimit", verifierGasLimit)
                .withValue("contracts.maxGasPerTransaction", MAX_GAS_PER_TRANSACTION)
                .withValue("contracts.maxGasPerSec", MAX_GAS_PER_SEC)
                .withValue("contracts.throttle.throttleByGas", throttleByGas)
                .getOrCreateConfig();
    }

    /** The gas throttle lowers the EVM's per-transaction limit to {@code contracts.maxGasPerSec}. */
    private static long effectiveMaxGasPerTransaction(final boolean throttleByGas) {
        return throttleByGas ? MAX_GAS_PER_SEC : MAX_GAS_PER_TRANSACTION;
    }

    private void givenConfig() {
        final Configuration cfg = HederaTestConfigBuilder.create().getOrCreateConfig();
        given(context.configuration()).willReturn(cfg);
        given(context.dispatchMetadata()).willReturn(new HandleContext.DispatchMetadata(new HashMap<>()));
        lenient().when(context.savepointStack()).thenReturn(savepointStack);
    }

    private void givenBaseBuilder() {
        given(context.savepointStack()).willReturn(savepointStack);
        given(savepointStack.getBaseBuilder(StreamBuilder.class)).willReturn(mock(StreamBuilder.class));
    }

    private void givenDispatchReturns(final Bytes evmResult) {
        lenient().when(context.payer()).thenReturn(PAYER);
        lenient().when(context.dispatch(any(DispatchOptions.class))).thenReturn(dispatchResult);
        lenient().when(dispatchResult.status()).thenReturn(SUCCESS);
        lenient().when(dispatchResult.getEvmCallResult()).thenReturn(evmResult);
    }

    private void givenDispatchGasUsed(final long gasUsed) {
        given(context.dispatch(any(DispatchOptions.class))).willAnswer(invocation -> {
            final DispatchOptions<?> options = invocation.getArgument(0);
            options.dispatchMetadata()
                    .getMetadata(CONTRACT_GAS_USAGE, ContractGasUsage.class)
                    .orElseThrow()
                    .recordGasUsed(gasUsed);
            return dispatchResult;
        });
    }

    /** Encodes the manifest-aware return: config fields (7-field throttles, no endpoints) + manifest struct. */
    private static Bytes configWithManifestReturn(
            final String chainId, final byte[] serviceAddr, final long manifestVersion) {
        return configWithManifestReturn(chainId, serviceAddr, manifestVersion, BigInteger.ZERO);
    }

    private static Bytes configWithManifestReturn(
            final String chainId,
            final byte[] serviceAddr,
            final long manifestVersion,
            final BigInteger timestampNanos) {
        final Tuple throttles = Tuple.from(
                Long.valueOf(0L),
                BigInteger.ZERO,
                BigInteger.ZERO,
                Long.valueOf(0L),
                BigInteger.ZERO,
                Long.valueOf(0L),
                Long.valueOf(0L));
        final Tuple manifest = Tuple.of(BigInteger.valueOf(manifestVersion), serviceAddr, new Tuple[0]);
        final byte[] encoded = CONFIG_RETURN
                .encode(Tuple.from(
                        new byte[0],
                        chainId,
                        serviceAddr,
                        timestampNanos,
                        throttles,
                        new byte[0],
                        new byte[0],
                        manifest))
                .array();
        return Bytes.wrap(encoded);
    }

    /**
     * Encodes the manifest-aware bundle return: metadata tuple + empty messages/trust-anchor + manifest struct.
     * {@code nextMessageId == 0} is the metadata-absent sentinel; {@code manifestVersion == 0} means
     * "no manifest".
     */
    private static Bytes bundleWithManifestReturn(
            final long nextMessageId, final long manifestVersion, final byte[] serviceAddr) {
        return bundleWithManifestReturn(nextMessageId, manifestVersion, serviceAddr, 0L);
    }

    private static Bytes bundleWithManifestReturn(
            final long nextMessageId,
            final long manifestVersion,
            final byte[] serviceAddr,
            final long endpointManifestVersion) {
        final Tuple meta = Tuple.of(
                BigInteger.valueOf(nextMessageId),
                new byte[32],
                BigInteger.ZERO,
                new byte[32],
                0,
                BigInteger.valueOf(endpointManifestVersion));
        final Tuple manifest =
                Tuple.of(new BigInteger(Long.toUnsignedString(manifestVersion)), serviceAddr, new Tuple[0]);
        final byte[] encoded = BUNDLE_RETURN
                .encode(Tuple.of(meta, new byte[0][], new byte[0], new byte[0], manifest))
                .array();
        return Bytes.wrap(encoded);
    }
}
