// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.contract.impl.exec.systemcontracts.canton.verify;

import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_BUNDLE_VERIFICATION_FAILED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.withSettings;

import com.esaulpaugh.headlong.abi.Tuple;
import com.hedera.hapi.node.state.clpr.ClprBundleContent;
import com.hedera.hapi.node.state.clpr.ClprChannelStatus;
import com.hedera.hapi.node.state.clpr.ClprEndpointManifest;
import com.hedera.hapi.node.state.clpr.ClprMessage;
import com.hedera.hapi.node.state.clpr.ClprMessagePayload;
import com.hedera.hapi.node.state.clpr.ClprMessageReply;
import com.hedera.hapi.node.state.clpr.ClprMessageReplyStatus;
import com.hedera.hapi.node.state.clpr.ClprMessageValue;
import com.hedera.hapi.node.state.clpr.ClprQueueMetadata;
import com.hedera.node.app.service.clpr.ReadableMessageQueueStore;
import com.hedera.node.app.service.clpr.impl.verifier.ClprVerifierAbi;
import com.hedera.node.app.service.clpr.impl.verifier.Rlp;
import com.hedera.node.app.service.clpr.impl.verifier.canton.CantonProofException;
import com.hedera.node.app.service.clpr.impl.verifier.canton.CantonProofVerifier;
import com.hedera.node.app.service.clpr.impl.verifier.canton.CantonProofVerifier.OutboundLookup;
import com.hedera.node.app.service.clpr.impl.verifier.canton.CantonSignatureCount;
import com.hedera.node.app.service.contract.impl.exec.systemcontracts.common.Call.PricedResult;
import com.hedera.node.app.service.contract.impl.test.exec.systemcontracts.common.CallTestBase;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.hyperledger.besu.evm.frame.MessageFrame;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.quality.Strictness;

class CantonVerifyBundleCallTest extends CallTestBase {
    private static final long BASE_GAS = 50_000L;
    private static final long GAS_PER_SIGNATURE = 7_000L;
    private static final int SIGNATURES = 3;
    private static final long GAS = BASE_GAS + SIGNATURES * GAS_PER_SIGNATURE;
    private static final byte[] BUNDLE_PAYLOAD = {1, 2, 3};
    private static final byte[] TRUST_ANCHOR = {4, 5, 6};
    private static final byte[] CHANNEL_ID = filled(32, 0x11);
    private static final byte[] CHANNEL_CONTEXT = concat(CHANNEL_ID, filled(40, 0x5a));
    private static final byte[] SENT_HASH = filled(32, 0x02);
    private static final byte[] RECEIVED_HASH = filled(32, 0x03);
    private static final byte[] NEW_ANCHOR = {9, 9, 9};
    private static final byte[] NEW_ANCHOR_ID = {0, 0, 0, 0, 0, 0, 0, 43};
    private static final Bytes APP = Bytes.wrap("app::1220cd");
    private static final long MESSAGE_ID = 5L;
    private static final int ROTATION_SIGNATURES = 2;

    @Mock
    private ReadableMessageQueueStore messageQueueStore;

    private MockedStatic<CantonSignatureCount> signatureCount;

    @BeforeEach
    void setUp() {
        lenient().when(frame.getRemainingGas()).thenReturn(GAS);
        signatureCount = mockStatic(CantonSignatureCount.class, withSettings().strictness(Strictness.LENIENT));
        signatureCount.when(() -> CantonSignatureCount.ofBundle(any())).thenReturn(SIGNATURES);
    }

    @AfterEach
    void tearDown() {
        signatureCount.close();
    }

    @Test
    void revertsWithoutVerifyingWhenTheFrameCannotPayTheGasRequirement() {
        given(frame.getRemainingGas()).willReturn(GAS - 1);
        try (final MockedStatic<CantonProofVerifier> canton = mockStatic(CantonProofVerifier.class)) {
            assertFailed(subject().execute(frame));

            canton.verify(() -> CantonProofVerifier.verifyBundle(any(), any(), any(), any()), never());
        }
    }

    @Test
    void requiresTheBaseGasPlusAFeeForEachMediatorSignatureEntry() {
        signatureCount.when(() -> CantonSignatureCount.ofBundle(any())).thenReturn(5);
        try (final MockedStatic<CantonProofVerifier> canton = mockStatic(CantonProofVerifier.class)) {
            canton.when(() -> CantonProofVerifier.verifyBundle(any(), any(), any(), any()))
                    .thenReturn(content(metadata()).build());
            given(frame.getRemainingGas()).willReturn(BASE_GAS + 5 * GAS_PER_SIGNATURE);

            final var result = subject().execute(frame);

            assertThat(result.responseCode()).isEqualTo(SUCCESS);
            assertThat(result.fullResult().gasRequirement()).isEqualTo(BASE_GAS + 5 * GAS_PER_SIGNATURE);
        }
    }

    @Test
    void requiresOnlyTheBaseGasForAProofWithoutSignatureEntries() {
        signatureCount.when(() -> CantonSignatureCount.ofBundle(any())).thenReturn(0);
        try (final MockedStatic<CantonProofVerifier> canton = mockStatic(CantonProofVerifier.class)) {
            canton.when(() -> CantonProofVerifier.verifyBundle(any(), any(), any(), any()))
                    .thenReturn(content(metadata()).build());

            assertThat(subject().execute(frame).fullResult().gasRequirement()).isEqualTo(BASE_GAS);
        }
    }

    @Test
    void aSignedRotationRaisesTheGasRequirementByTheFeeForEachOfItsTopologySignatureEntries() {
        signatureCount.when(() -> CantonSignatureCount.ofBundle(any())).thenCallRealMethod();
        given(frame.getRemainingGas()).willReturn(Long.MAX_VALUE);
        try (final MockedStatic<CantonProofVerifier> canton = mockStatic(CantonProofVerifier.class)) {
            canton.when(() -> CantonProofVerifier.verifyBundle(any(), any(), any(), any()))
                    .thenReturn(content(metadata()).build());

            final long withoutRotation = subject(bundle(Rlp.encodeBytes(new byte[0])))
                    .execute(frame)
                    .fullResult()
                    .gasRequirement();
            final long withRotation = subject(bundle(rotations(signedTopologyTx())))
                    .execute(frame)
                    .fullResult()
                    .gasRequirement();

            assertThat(withoutRotation).isEqualTo(GAS);
            assertThat(withRotation).isGreaterThan(withoutRotation);
            assertThat(withRotation - withoutRotation).isEqualTo(ROTATION_SIGNATURES * GAS_PER_SIGNATURE);
        }
    }

    @Test
    void revertsAtTheBaseGasWithoutVerifyingWhenTheSignaturesCannotBeCounted() {
        try (final MockedStatic<CantonProofVerifier> canton = mockStatic(CantonProofVerifier.class)) {
            signatureCount
                    .when(() -> CantonSignatureCount.ofBundle(any()))
                    .thenThrow(CantonProofException.invalidPayloadShape("bad"));

            final var result = subject().execute(frame);

            assertThat(result.fullResult().result().state()).isEqualTo(MessageFrame.State.REVERT);
            assertThat(result.fullResult().gasRequirement()).isEqualTo(BASE_GAS);
            canton.verify(() -> CantonProofVerifier.verifyBundle(any(), any(), any(), any()), never());
        }
    }

    @Test
    void allowsStaticFrame() {
        assertThat(subject().allowsStaticFrame()).isTrue();
    }

    @Test
    void passesTheProofAnchorAndChannelContextToTheCantonVerifier() {
        try (final MockedStatic<CantonProofVerifier> canton = mockStatic(CantonProofVerifier.class)) {
            canton.when(() -> CantonProofVerifier.verifyBundle(any(), any(), any(), any()))
                    .thenReturn(content(metadata()).build());

            subject().execute(frame);

            canton.verify(() ->
                    CantonProofVerifier.verifyBundle(eq(BUNDLE_PAYLOAD), eq(TRUST_ANCHOR), eq(CHANNEL_CONTEXT), any()));
        }
    }

    @Test
    void encodesTheVerifiedContentInTheSharedVerifierAbi() {
        final var data = dataPayload(APP);
        final var reply = replyPayload();
        final var manifest = ClprEndpointManifest.newBuilder()
                .version(4L)
                .serviceAddress(Bytes.wrap(filled(40, 0x5a)))
                .build();
        final var content = content(metadata())
                .messages(data, reply)
                .newTrustAnchor(Bytes.wrap(NEW_ANCHOR))
                .newTrustAnchorId(Bytes.wrap(NEW_ANCHOR_ID))
                .newEndpointManifest(manifest)
                .build();
        try (final MockedStatic<CantonProofVerifier> canton = mockStatic(CantonProofVerifier.class)) {
            canton.when(() -> CantonProofVerifier.verifyBundle(any(), any(), any(), any()))
                    .thenReturn(content);

            final var result = subject().execute(frame);

            assertThat(result.responseCode()).isEqualTo(SUCCESS);
            assertThat(result.fullResult().result().state()).isEqualTo(MessageFrame.State.COMPLETED_SUCCESS);
            assertThat(result.fullResult().gasRequirement()).isEqualTo(GAS);
            final Tuple out = ClprVerifierAbi.VERIFY_BUNDLE_RETURN.decode(
                    result.fullResult().output().toArray());
            assertThat((Tuple) out.get(0))
                    .isEqualTo(Tuple.of(
                            BigInteger.valueOf(7),
                            SENT_HASH,
                            BigInteger.valueOf(1),
                            RECEIVED_HASH,
                            ClprChannelStatus.ACTIVE.protoOrdinal(),
                            BigInteger.valueOf(2)));
            assertThat((byte[][]) out.get(1)).isDeepEqualTo(new byte[][] {
                ClprMessagePayload.PROTOBUF.toBytes(data).toByteArray(),
                ClprMessagePayload.PROTOBUF.toBytes(reply).toByteArray()
            });
            assertThat((byte[]) out.get(2)).isEqualTo(NEW_ANCHOR);
            assertThat((byte[]) out.get(3)).isEqualTo(NEW_ANCHOR_ID);
            assertThat((Tuple) out.get(4)).isEqualTo(ClprVerifierAbi.manifestStructTuple(manifest));
        }
    }

    @Test
    void encodesAbsentRotationAndManifestAsEmpty() {
        try (final MockedStatic<CantonProofVerifier> canton = mockStatic(CantonProofVerifier.class)) {
            canton.when(() -> CantonProofVerifier.verifyBundle(any(), any(), any(), any()))
                    .thenReturn(content(metadata()).build());

            final Tuple out = ClprVerifierAbi.VERIFY_BUNDLE_RETURN.decode(
                    subject().execute(frame).fullResult().output().toArray());

            assertThat((byte[][]) out.get(1)).isEmpty();
            assertThat((byte[]) out.get(2)).isEmpty();
            assertThat((byte[]) out.get(3)).isEmpty();
            assertThat((Tuple) out.get(4)).isEqualTo(ClprVerifierAbi.manifestStructTuple(ClprEndpointManifest.DEFAULT));
        }
    }

    @Test
    void revertsWhenTheCantonVerifierRejectsTheProof() {
        try (final MockedStatic<CantonProofVerifier> canton = mockStatic(CantonProofVerifier.class)) {
            canton.when(() -> CantonProofVerifier.verifyBundle(any(), any(), any(), any()))
                    .thenThrow(CantonProofException.replyTargetMismatch());

            assertFailed(subject().execute(frame));
        }
    }

    @Test
    void revertsOnAnUnexpectedVerifierError() {
        try (final MockedStatic<CantonProofVerifier> canton = mockStatic(CantonProofVerifier.class)) {
            canton.when(() -> CantonProofVerifier.verifyBundle(any(), any(), any(), any()))
                    .thenThrow(new IllegalStateException("boom"));

            assertFailed(subject().execute(frame));
        }
    }

    @Test
    void revertsWhenTheQueueMetadataIsNotAbiEncodable() {
        final var badMetadata = metadata()
                .copyBuilder()
                .sentRunningHash(Bytes.wrap(new byte[31]))
                .build();
        try (final MockedStatic<CantonProofVerifier> canton = mockStatic(CantonProofVerifier.class)) {
            canton.when(() -> CantonProofVerifier.verifyBundle(any(), any(), any(), any()))
                    .thenReturn(content(badMetadata).build());

            assertFailed(subject().execute(frame));
        }
    }

    @Test
    void outboundLookupReadsTheMessageQueueThroughTheTypedAccessor() {
        final var stored = dataPayload(APP);
        given(nativeOperations.readableMessageQueueStore()).willReturn(messageQueueStore);
        given(messageQueueStore.getMessage(Bytes.wrap(CHANNEL_ID), MESSAGE_ID))
                .willReturn(ClprMessageValue.newBuilder().payload(stored).build());

        assertThat(capturedLookup().find(CHANNEL_ID, MESSAGE_ID)).isEqualTo(stored);
        // storeFactory() throws in a query context, so local prevalidation could not use it
        verify(nativeOperations, never()).storeFactory();
    }

    @Test
    void outboundLookupReturnsNullWhenTheQueueHoldsNoSuchMessage() {
        given(nativeOperations.readableMessageQueueStore()).willReturn(messageQueueStore);

        assertThat(capturedLookup().find(CHANNEL_ID, MESSAGE_ID)).isNull();
    }

    @Test
    void outboundLookupTreatsAStoredMessageWithoutPayloadAsAbsent() {
        given(nativeOperations.readableMessageQueueStore()).willReturn(messageQueueStore);
        given(messageQueueStore.getMessage(Bytes.wrap(CHANNEL_ID), MESSAGE_ID))
                .willReturn(ClprMessageValue.newBuilder().build());

        assertThat(capturedLookup().find(CHANNEL_ID, MESSAGE_ID)).isNull();
    }

    @Test
    void outboundLookupFailsAsAServiceCallFailureWhenTheQueueIsUnavailable() {
        final var cause = new IllegalStateException("gone");
        given(nativeOperations.readableMessageQueueStore()).willThrow(cause);

        final var lookup = capturedLookup();

        assertThatThrownBy(() -> lookup.find(CHANNEL_ID, MESSAGE_ID))
                .isInstanceOf(CantonProofException.class)
                .hasCause(cause)
                .satisfies(e -> assertThat(((CantonProofException) e).errorName())
                        .isEqualTo(CantonProofException.serviceCallFailed().errorName()));
    }

    @Test
    void aFailingOutboundLookupRevertsTheCall() {
        given(nativeOperations.readableMessageQueueStore()).willThrow(new IllegalStateException("gone"));
        try (final MockedStatic<CantonProofVerifier> canton = mockStatic(CantonProofVerifier.class)) {
            // As checkReplyTarget does for a REPLY: consult the outbound queue during verification
            canton.when(() -> CantonProofVerifier.verifyBundle(any(), any(), any(), any()))
                    .thenAnswer(invocation -> {
                        invocation.<OutboundLookup>getArgument(3).find(CHANNEL_ID, MESSAGE_ID);
                        return content(metadata()).build();
                    });

            assertFailed(subject().execute(frame));
        }
    }

    /** Runs the call with a stubbed verifier and returns the outbound lookup the call handed it. */
    private OutboundLookup capturedLookup() {
        final AtomicReference<OutboundLookup> lookup = new AtomicReference<>();
        try (final MockedStatic<CantonProofVerifier> canton = mockStatic(CantonProofVerifier.class)) {
            canton.when(() -> CantonProofVerifier.verifyBundle(any(), any(), any(), any()))
                    .thenAnswer(invocation -> {
                        lookup.set(invocation.getArgument(3));
                        return content(metadata()).build();
                    });
            subject().execute(frame);
        }
        return lookup.get();
    }

    private CantonVerifyBundleCall subject() {
        return subject(BUNDLE_PAYLOAD);
    }

    private CantonVerifyBundleCall subject(final byte[] bundlePayload) {
        return new CantonVerifyBundleCall(
                mockEnhancement(), gasCalculator, bundlePayload, TRUST_ANCHOR, CHANNEL_CONTEXT);
    }

    /**
     * A bundle proof {@code [verdict, opening, createdIndex, mediatorSet, rotations, manifest, payloads]} whose
     * verdict carries {@link #SIGNATURES} mediator-signature entries; only the shape that the count reads is real.
     */
    private static byte[] bundle(final byte[] rotations) {
        final List<byte[]> entries = new ArrayList<>();
        for (int i = 0; i < SIGNATURES; ++i) {
            entries.add(Rlp.encodeList(List.of(
                    Rlp.encodeBytes(new byte[32]), Rlp.encodeBytes(new byte[64]), Rlp.encodeBytes(new byte[0]))));
        }
        final byte[] verdict = Rlp.encodeList(List.of(Rlp.encodeBytes(new byte[] {1}), Rlp.encodeList(entries)));
        final byte[] filler = Rlp.encodeBytes(new byte[] {1});
        return Rlp.encodeList(List.of(verdict, filler, filler, filler, rotations, filler, filler));
    }

    /** Bundle rotations {@code [ownerSet, [[signedTopologyTransaction, signerKeys, mediatorUid]]]}. */
    private static byte[] rotations(final byte[] signedTx) {
        final byte[] empty = Rlp.encodeBytes(new byte[0]);
        final byte[] rotation = Rlp.encodeList(List.of(Rlp.encodeBytes(signedTx), empty, empty));
        return Rlp.encodeList(List.of(Rlp.encodeBytes(new byte[] {1}), Rlp.encodeList(List.of(rotation))));
    }

    /**
     * A Canton signed topology transaction, {@code UntypedVersionedMessage{1: SignedTopologyTransaction, 2: 30}},
     * with {@link #ROTATION_SIGNATURES} signature entries {@code Signature{2: signature, 3: fingerprint}}.
     */
    private static byte[] signedTopologyTx() {
        final byte[] mapping = lenField(17, new byte[] {1});
        final byte[] tx = versioned(concat(concat(varintField(1, 1), varintField(2, 1)), lenField(3, mapping)));
        byte[] signed = lenField(1, tx);
        for (int i = 0; i < ROTATION_SIGNATURES; ++i) {
            final byte[] fingerprint = ("1220" + String.format("%064x", i + 1)).getBytes();
            signed = concat(signed, lenField(2, concat(lenField(2, new byte[64]), lenField(3, fingerprint))));
        }
        return versioned(signed);
    }

    /** {@code UntypedVersionedMessage{1: data, 2: 30}}. */
    private static byte[] versioned(final byte[] data) {
        return concat(lenField(1, data), varintField(2, 30));
    }

    private static byte[] lenField(final int number, final byte[] value) {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeVarint(out, ((long) number << 3) | 2);
        writeVarint(out, value.length);
        out.writeBytes(value);
        return out.toByteArray();
    }

    private static byte[] varintField(final int number, final long value) {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeVarint(out, (long) number << 3);
        writeVarint(out, value);
        return out.toByteArray();
    }

    private static void writeVarint(final ByteArrayOutputStream out, final long value) {
        long v = value;
        while ((v & ~0x7fL) != 0) {
            out.write((int) ((v & 0x7f) | 0x80));
            v >>>= 7;
        }
        out.write((int) v);
    }

    private static ClprQueueMetadata metadata() {
        return ClprQueueMetadata.newBuilder()
                .nextMessageId(7)
                .sentRunningHash(Bytes.wrap(SENT_HASH))
                .receivedMessageId(1)
                .receivedRunningHash(Bytes.wrap(RECEIVED_HASH))
                .status(ClprChannelStatus.ACTIVE)
                .endpointManifestVersion(2)
                .build();
    }

    private static ClprBundleContent.Builder content(final ClprQueueMetadata metadata) {
        return ClprBundleContent.newBuilder().metadata(metadata);
    }

    private static ClprMessagePayload dataPayload(final Bytes target) {
        return ClprMessagePayload.newBuilder()
                .message(ClprMessage.newBuilder()
                        .connectorId(Bytes.wrap(new byte[32]))
                        .targetApplication(target)
                        .sender(Bytes.wrap(new byte[20]))
                        .messageData(Bytes.wrap(new byte[] {1})))
                .build();
    }

    private static ClprMessagePayload replyPayload() {
        return ClprMessagePayload.newBuilder()
                .messageReply(ClprMessageReply.newBuilder()
                        .messageId(MESSAGE_ID)
                        .status(ClprMessageReplyStatus.SUCCESS)
                        .messageReplyData(Bytes.wrap(new byte[] {2})))
                .build();
    }

    private static void assertFailed(final PricedResult result) {
        assertThat(result.responseCode()).isEqualTo(CLPR_BUNDLE_VERIFICATION_FAILED);
        assertThat(result.fullResult().result().state()).isEqualTo(MessageFrame.State.REVERT);
        assertThat(result.fullResult().gasRequirement()).isEqualTo(GAS);
    }

    private static byte[] concat(final byte[] a, final byte[] b) {
        final byte[] out = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    private static byte[] filled(final int length, final int value) {
        final byte[] bytes = new byte[length];
        Arrays.fill(bytes, (byte) value);
        return bytes;
    }
}
