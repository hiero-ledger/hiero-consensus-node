// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.contract.impl.exec.systemcontracts.sei.verify;

import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_BUNDLE_VERIFICATION_FAILED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mockStatic;

import com.esaulpaugh.headlong.abi.Tuple;
import com.hedera.hapi.node.state.clpr.ClprBundleContent;
import com.hedera.hapi.node.state.clpr.ClprChannelStatus;
import com.hedera.hapi.node.state.clpr.ClprEndpointManifest;
import com.hedera.hapi.node.state.clpr.ClprMessagePayload;
import com.hedera.hapi.node.state.clpr.ClprQueueMetadata;
import com.hedera.node.app.service.clpr.impl.verifier.ClprVerifierAbi;
import com.hedera.node.app.service.clpr.impl.verifier.ProofException;
import com.hedera.node.app.service.clpr.impl.verifier.ProvenQueueMetadata;
import com.hedera.node.app.service.clpr.impl.verifier.sei.SeiCometBftProofVerifier;
import com.hedera.node.app.service.contract.impl.test.exec.systemcontracts.common.CallTestBase;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import java.math.BigInteger;
import java.util.List;
import org.hyperledger.besu.evm.frame.MessageFrame;
import org.junit.jupiter.api.Test;

class SeiVerifyBundleCallTest extends CallTestBase {
    /** Opaque here: the verifier is mocked, so these tests only check that the context is passed through. */
    private static final byte[] CHANNEL_CONTEXT = new byte[52];

    private static final byte[] BUNDLE_PAYLOAD = {1, 2, 3};
    private static final byte[] TRUST_ANCHOR = {4, 5, 6};
    private static final byte[] BLOCK_HASH = filled(32, 0x01);
    private static final byte[] SENT_HASH = filled(32, 0x02);
    private static final byte[] RECEIVED_HASH = filled(32, 0x03);
    private static final byte[] LAST_HASH = filled(32, 0x04);
    private static final long PROVEN_MANIFEST_VERSION = 5L;
    /** The highest message the peer has seen acknowledged, unless a test sets another one. */
    private static final long ACKED_MESSAGE_ID = 16L;

    @Test
    void allowsStaticFrame() {
        assertThat(subject().allowsStaticFrame()).isTrue();
    }

    @Test
    void returnsVerifiedBundleContentWithoutRotation() {
        final var content = content(metadata(), Bytes.EMPTY, Bytes.EMPTY);
        final var verified = verified(content, null, null);

        try (final var verifier = mockStatic(SeiCometBftProofVerifier.class)) {
            verifier.when(() -> SeiCometBftProofVerifier.verifyBundle(BUNDLE_PAYLOAD, TRUST_ANCHOR, CHANNEL_CONTEXT))
                    .thenReturn(verified);

            final var result = subject().execute(frame);

            assertThat(result.responseCode()).isEqualTo(SUCCESS);
            assertThat(result.fullResult().result().state()).isEqualTo(MessageFrame.State.COMPLETED_SUCCESS);
            final var out = decodedTuple(result.fullResult().output().toArray());
            assertThat((Tuple) out.get(0))
                    .isEqualTo(Tuple.of(
                            BigInteger.valueOf(42),
                            SENT_HASH,
                            BigInteger.valueOf(17),
                            RECEIVED_HASH,
                            ClprChannelStatus.ACTIVE.protoOrdinal(),
                            // endpointManifestVersion comes from the PROVEN queue metadata, not relayed content
                            BigInteger.valueOf(PROVEN_MANIFEST_VERSION)));
            assertThat((byte[][]) out.get(1)).isEmpty();
            assertThat((byte[]) out.get(2)).isEmpty();
            assertThat((byte[]) out.get(3)).isEmpty();
        }
    }

    @Test
    void returnsProvenManifestVersionIgnoringRelayedContent() {
        // The relayed content claims an inflated endpoint-manifest version; the proven queue metadata says
        // PROVEN_MANIFEST_VERSION. The returned metaTuple must carry the PROVEN value — a relay cannot inflate
        // it to make the peer look up-to-date and suppress our manifest re-pushes (spec §4.5).
        final var inflatedMetadata =
                metadata().copyBuilder().endpointManifestVersion(999L).build();
        final var content = content(inflatedMetadata, Bytes.EMPTY, Bytes.EMPTY);
        final var verified = verified(content, null, null);

        try (final var verifier = mockStatic(SeiCometBftProofVerifier.class)) {
            verifier.when(() -> SeiCometBftProofVerifier.verifyBundle(BUNDLE_PAYLOAD, TRUST_ANCHOR, CHANNEL_CONTEXT))
                    .thenReturn(verified);

            final var out =
                    decodedTuple(subject().execute(frame).fullResult().output().toArray());
            final Tuple metaTuple = out.get(0);
            assertThat(((BigInteger) metaTuple.get(5)).longValue()).isEqualTo(PROVEN_MANIFEST_VERSION);
        }
    }

    @Test
    void acceptsFourProofBundleWhenContentHasNoMessages() {
        final var content = content(metadata(), Bytes.EMPTY, Bytes.EMPTY);
        final var verified = verifiedBundle()
                .blockHash(BLOCK_HASH)
                .content(content)
                .metadata(proven())
                .build();

        try (final var verifier = mockStatic(SeiCometBftProofVerifier.class)) {
            verifier.when(() -> SeiCometBftProofVerifier.verifyBundle(BUNDLE_PAYLOAD, TRUST_ANCHOR, CHANNEL_CONTEXT))
                    .thenReturn(verified);

            assertThat(subject().execute(frame).responseCode()).isEqualTo(SUCCESS);
        }
    }

    @Test
    void rejectsFourProofBundleWhenContentHasMessages() {
        final var content = ClprBundleContent.newBuilder()
                .metadata(metadata())
                .messages(List.of(ClprMessagePayload.DEFAULT))
                .build();
        final var verified = verifiedBundle()
                .blockHash(BLOCK_HASH)
                .content(content)
                .metadata(proven())
                .build();

        try (final var verifier = mockStatic(SeiCometBftProofVerifier.class)) {
            verifier.when(() -> SeiCometBftProofVerifier.verifyBundle(BUNDLE_PAYLOAD, TRUST_ANCHOR, CHANNEL_CONTEXT))
                    .thenReturn(verified);

            assertFailed(subject().execute(frame));
        }
    }

    @Test
    void scopesQueueMetadataToTheLastMessageOfAPartialBundle() {
        // The bundle carries messages up to 30, before the peer's last queued message.
        final long lastMessageId = 30L;
        final var content = ClprBundleContent.newBuilder()
                .metadata(metadata())
                .messages(List.of(ClprMessagePayload.DEFAULT, ClprMessagePayload.DEFAULT))
                .build();
        final var verified = verifiedBundle()
                .blockHash(BLOCK_HASH)
                .content(content)
                .metadata(proven(lastMessageId, LAST_HASH))
                .build();

        try (final var verifier = mockStatic(SeiCometBftProofVerifier.class)) {
            verifier.when(() -> SeiCometBftProofVerifier.verifyBundle(BUNDLE_PAYLOAD, TRUST_ANCHOR, CHANNEL_CONTEXT))
                    .thenReturn(verified);

            final var out =
                    decodedTuple(subject().execute(frame).fullResult().output().toArray());
            assertThat((Tuple) out.get(0))
                    .isEqualTo(Tuple.of(
                            BigInteger.valueOf(lastMessageId + 1),
                            LAST_HASH,
                            BigInteger.valueOf(17),
                            RECEIVED_HASH,
                            ClprChannelStatus.ACTIVE.protoOrdinal(),
                            BigInteger.valueOf(PROVEN_MANIFEST_VERSION)));
            assertThat((byte[][]) out.get(1)).hasNumberOfRows(content.messages().size());
        }
    }

    @Test
    void acceptsBundleStartingRightAfterTheAckedMessage() {
        // Messages 29 and 30; the peer has seen up to message 28 acknowledged.
        final var verified = verifiedBundle()
                .blockHash(BLOCK_HASH)
                .content(twoMessageContent())
                .metadata(proven(28L, 30L, LAST_HASH))
                .build();

        try (final var verifier = mockStatic(SeiCometBftProofVerifier.class)) {
            verifier.when(() -> SeiCometBftProofVerifier.verifyBundle(BUNDLE_PAYLOAD, TRUST_ANCHOR, CHANNEL_CONTEXT))
                    .thenReturn(verified);

            assertThat(subject().execute(frame).responseCode()).isEqualTo(SUCCESS);
        }
    }

    @Test
    void rejectsBundleStartingAtTheAckedMessage() {
        // Messages 29 and 30; the peer has seen message 29 acknowledged, so no valid bundle carries it again.
        final var verified = verifiedBundle()
                .blockHash(BLOCK_HASH)
                .content(twoMessageContent())
                .metadata(proven(29L, 30L, LAST_HASH))
                .build();

        try (final var verifier = mockStatic(SeiCometBftProofVerifier.class)) {
            verifier.when(() -> SeiCometBftProofVerifier.verifyBundle(BUNDLE_PAYLOAD, TRUST_ANCHOR, CHANNEL_CONTEXT))
                    .thenReturn(verified);

            assertFailed(subject().execute(frame));
        }
    }

    @Test
    void keepsProvenQueueMetadataOfABundleEndingAtTheLastQueuedMessage() {
        final var content = ClprBundleContent.newBuilder()
                .metadata(metadata())
                .messages(List.of(ClprMessagePayload.DEFAULT, ClprMessagePayload.DEFAULT))
                .build();
        // LAST_HASH differs from SENT_HASH only to show that the proven Channel value is kept.
        final var verified = verifiedBundle()
                .blockHash(BLOCK_HASH)
                .content(content)
                .metadata(proven(41L, LAST_HASH))
                .build();

        try (final var verifier = mockStatic(SeiCometBftProofVerifier.class)) {
            verifier.when(() -> SeiCometBftProofVerifier.verifyBundle(BUNDLE_PAYLOAD, TRUST_ANCHOR, CHANNEL_CONTEXT))
                    .thenReturn(verified);

            final Tuple metaTuple = decodedTuple(
                            subject().execute(frame).fullResult().output().toArray())
                    .get(0);
            assertThat(((BigInteger) metaTuple.get(0)).longValueExact()).isEqualTo(42L);
            assertThat((byte[]) metaTuple.get(1)).isEqualTo(SENT_HASH);
        }
    }

    @Test
    void keepsProvenQueueMetadataOfABundleWithoutMessagesThatProvesALastMessageSlot() {
        // An ACK-only bundle may prove the running-hash slot of a message before the last queued one; with no
        // messages there is nothing to scope, so the proven Channel values are returned.
        final var verified = verifiedBundle()
                .blockHash(BLOCK_HASH)
                .content(content(metadata(), Bytes.EMPTY, Bytes.EMPTY))
                .metadata(proven(30L, LAST_HASH))
                .build();

        try (final var verifier = mockStatic(SeiCometBftProofVerifier.class)) {
            verifier.when(() -> SeiCometBftProofVerifier.verifyBundle(BUNDLE_PAYLOAD, TRUST_ANCHOR, CHANNEL_CONTEXT))
                    .thenReturn(verified);

            final var result = subject().execute(frame);

            assertThat(result.responseCode()).isEqualTo(SUCCESS);
            final Tuple metaTuple =
                    decodedTuple(result.fullResult().output().toArray()).get(0);
            assertThat(((BigInteger) metaTuple.get(0)).longValueExact()).isEqualTo(42L);
            assertThat((byte[]) metaTuple.get(1)).isEqualTo(SENT_HASH);
        }
    }

    @Test
    void scopesQueueMetadataOfAPartialBundleThatAlsoRotatesTheTrustAnchor() {
        final byte[] newAnchor = {9, 9, 9};
        final byte[] newAnchorId = {8, 8, 8};
        final long lastMessageId = 30L;
        final var verified = verifiedBundle()
                .blockHash(BLOCK_HASH)
                .content(twoMessageContent())
                .metadata(proven(lastMessageId, LAST_HASH))
                .trustAnchor(newAnchor, newAnchorId)
                .build();

        try (final var verifier = mockStatic(SeiCometBftProofVerifier.class)) {
            verifier.when(() -> SeiCometBftProofVerifier.verifyBundle(BUNDLE_PAYLOAD, TRUST_ANCHOR, CHANNEL_CONTEXT))
                    .thenReturn(verified);

            final var result = subject().execute(frame);

            assertThat(result.responseCode()).isEqualTo(SUCCESS);
            final var out = decodedTuple(result.fullResult().output().toArray());
            final Tuple metaTuple = out.get(0);
            assertThat(((BigInteger) metaTuple.get(0)).longValueExact()).isEqualTo(lastMessageId + 1);
            assertThat((byte[]) metaTuple.get(1)).isEqualTo(LAST_HASH);
            assertThat((byte[]) out.get(2)).isEqualTo(newAnchor);
            assertThat((byte[]) out.get(3)).isEqualTo(newAnchorId);
        }
    }

    @Test
    void injectsVerifiedRotationWhenContentOmitsIt() {
        final byte[] newAnchor = {9, 9, 9};
        final byte[] newAnchorId = {8, 8, 8};
        final var content = content(metadata(), Bytes.EMPTY, Bytes.EMPTY);
        final var verified = verified(content, newAnchor, newAnchorId);

        try (final var verifier = mockStatic(SeiCometBftProofVerifier.class)) {
            verifier.when(() -> SeiCometBftProofVerifier.verifyBundle(BUNDLE_PAYLOAD, TRUST_ANCHOR, CHANNEL_CONTEXT))
                    .thenReturn(verified);

            final var out =
                    decodedTuple(subject().execute(frame).fullResult().output().toArray());

            assertThat((byte[]) out.get(2)).isEqualTo(newAnchor);
            assertThat((byte[]) out.get(3)).isEqualTo(newAnchorId);
        }
    }

    @Test
    void acceptsMatchingClaimedRotationAndRewritesId() {
        final byte[] newAnchor = {9, 9, 9};
        final byte[] newAnchorId = {8, 8, 8};
        final var content = content(metadata(), Bytes.wrap(newAnchor), Bytes.wrap(new byte[] {7}));
        final var verified = verified(content, newAnchor, newAnchorId);

        try (final var verifier = mockStatic(SeiCometBftProofVerifier.class)) {
            verifier.when(() -> SeiCometBftProofVerifier.verifyBundle(BUNDLE_PAYLOAD, TRUST_ANCHOR, CHANNEL_CONTEXT))
                    .thenReturn(verified);

            final var out =
                    decodedTuple(subject().execute(frame).fullResult().output().toArray());

            assertThat((byte[]) out.get(2)).isEqualTo(newAnchor);
            assertThat((byte[]) out.get(3)).isEqualTo(newAnchorId);
        }
    }

    @Test
    void trustUpdateOnlyReturnsTupleWithAbsentManifest() {
        // A trust-anchor rotation via the shared bundle selector: the 5-member manifest-aware
        // shape, absent metadata sentinel, and a version-0 (absent) manifest member — identical to a
        // normal bundle.
        final byte[] newAnchor = {9, 9, 9};
        final byte[] newAnchorId = {8, 8, 8};
        final var verified =
                verifiedBundle().trustAnchor(newAnchor, newAnchorId).build();

        try (final var verifier = mockStatic(SeiCometBftProofVerifier.class)) {
            verifier.when(() -> SeiCometBftProofVerifier.verifyBundle(BUNDLE_PAYLOAD, TRUST_ANCHOR, CHANNEL_CONTEXT))
                    .thenReturn(verified);

            final var result = subject().execute(frame);

            assertThat(result.responseCode()).isEqualTo(SUCCESS);
            final var decoded = ClprVerifierAbi.VERIFY_BUNDLE_RETURN.decode(
                    result.fullResult().output().toArray());
            assertThat(decoded.size()).isEqualTo(5);
            final Tuple metaTuple = decoded.get(0);
            assertThat(((java.math.BigInteger) metaTuple.get(0)).longValue()).isZero();
            assertThat((byte[]) decoded.get(2)).isEqualTo(newAnchor);
            assertThat((byte[]) decoded.get(3)).isEqualTo(newAnchorId);
            final Tuple manifestStruct = decoded.get(4);
            // version 0 = absent manifest
            assertThat(((java.math.BigInteger) manifestStruct.get(0)).longValue())
                    .isZero();
        }
    }

    @Test
    void rejectsTrustUpdateOnlyBundleWithoutAnchor() {
        final var verified = verifiedBundle().build();

        try (final var verifier = mockStatic(SeiCometBftProofVerifier.class)) {
            verifier.when(() -> SeiCometBftProofVerifier.verifyBundle(BUNDLE_PAYLOAD, TRUST_ANCHOR, CHANNEL_CONTEXT))
                    .thenReturn(verified);

            assertFailed(subject().execute(frame));
        }
    }

    @Test
    void rejectsVerifierProofException() {
        try (final var verifier = mockStatic(SeiCometBftProofVerifier.class)) {
            verifier.when(() -> SeiCometBftProofVerifier.verifyBundle(BUNDLE_PAYLOAD, TRUST_ANCHOR, CHANNEL_CONTEXT))
                    .thenThrow(ProofException.sei("bad proof"));

            assertFailed(subject().execute(frame));
        }
    }

    @Test
    void rejectsUnexpectedVerifierException() {
        try (final var verifier = mockStatic(SeiCometBftProofVerifier.class)) {
            verifier.when(() -> SeiCometBftProofVerifier.verifyBundle(BUNDLE_PAYLOAD, TRUST_ANCHOR, CHANNEL_CONTEXT))
                    .thenThrow(new IllegalStateException("boom"));

            assertFailed(subject().execute(frame));
        }
    }

    @Test
    void rejectsInvalidInnerBundleContentBytes() {
        final var verified = verifiedBundle()
                .blockHash(BLOCK_HASH)
                .contentBytes(new byte[] {(byte) 0xff})
                .metadata(proven())
                .build();

        try (final var verifier = mockStatic(SeiCometBftProofVerifier.class)) {
            verifier.when(() -> SeiCometBftProofVerifier.verifyBundle(BUNDLE_PAYLOAD, TRUST_ANCHOR, CHANNEL_CONTEXT))
                    .thenReturn(verified);

            assertFailed(subject().execute(frame));
        }
    }

    @Test
    void rejectsMissingMetadata() {
        final var content = ClprBundleContent.newBuilder().build();

        try (final var verifier = mockStatic(SeiCometBftProofVerifier.class)) {
            verifier.when(() -> SeiCometBftProofVerifier.verifyBundle(BUNDLE_PAYLOAD, TRUST_ANCHOR, CHANNEL_CONTEXT))
                    .thenReturn(verified(content, null, null));

            assertFailed(subject().execute(frame));
        }
    }

    @Test
    void rejectsMetadataMismatch() {
        final var mismatched = metadata().copyBuilder().nextMessageId(43).build();

        try (final var verifier = mockStatic(SeiCometBftProofVerifier.class)) {
            verifier.when(() -> SeiCometBftProofVerifier.verifyBundle(BUNDLE_PAYLOAD, TRUST_ANCHOR, CHANNEL_CONTEXT))
                    .thenReturn(verified(content(mismatched, Bytes.EMPTY, Bytes.EMPTY), null, null));

            assertFailed(subject().execute(frame));
        }
    }

    @Test
    void rejectsClaimedRotationWithoutProof() {
        final var content = content(metadata(), Bytes.wrap(new byte[] {1}), Bytes.wrap(new byte[] {2}));

        try (final var verifier = mockStatic(SeiCometBftProofVerifier.class)) {
            verifier.when(() -> SeiCometBftProofVerifier.verifyBundle(BUNDLE_PAYLOAD, TRUST_ANCHOR, CHANNEL_CONTEXT))
                    .thenReturn(verified(content, null, null));

            assertFailed(subject().execute(frame));
        }
    }

    @Test
    void rejectsClaimedRotationThatDiffersFromProof() {
        final var content = content(metadata(), Bytes.wrap(new byte[] {1}), Bytes.wrap(new byte[] {2}));

        try (final var verifier = mockStatic(SeiCometBftProofVerifier.class)) {
            verifier.when(() -> SeiCometBftProofVerifier.verifyBundle(BUNDLE_PAYLOAD, TRUST_ANCHOR, CHANNEL_CONTEXT))
                    .thenReturn(verified(content, new byte[] {3}, new byte[] {4}));

            assertFailed(subject().execute(frame));
        }
    }

    @Test
    void returnsBundleTupleOnSuccess() {
        final byte[] channelContext = {7, 8, 9};
        final var content = content(metadata(), Bytes.EMPTY, Bytes.EMPTY);
        final var verified = verified(content, null, null);

        try (final var verifier = mockStatic(SeiCometBftProofVerifier.class)) {
            verifier.when(() -> SeiCometBftProofVerifier.verifyBundle(BUNDLE_PAYLOAD, TRUST_ANCHOR, CHANNEL_CONTEXT))
                    .thenReturn(verified);

            final var result = new SeiVerifyBundleCall(
                            mockEnhancement(), gasCalculator, BUNDLE_PAYLOAD, TRUST_ANCHOR, CHANNEL_CONTEXT)
                    .execute(frame);

            assertThat(result.responseCode()).isEqualTo(SUCCESS);
            final var decoded = ClprVerifierAbi.VERIFY_BUNDLE_RETURN.decode(
                    result.fullResult().output().toArray());
            assertThat(decoded.size()).isEqualTo(5);
        }
    }

    @Test
    void returnsTupleWithManifest() {
        final byte[] channelContext = {7, 8, 9};
        final var content = content(metadata(), Bytes.EMPTY, Bytes.EMPTY);
        // The verifier proved a manifest advance (version 3); with the feature flag on the bundle return
        // grows to the 5-member manifest-aware shape carrying the manifest struct (mirrors Hiero/Besu).
        final var manifest = ClprEndpointManifest.newBuilder()
                .version(3L)
                .serviceAddress(Bytes.wrap(new byte[20]))
                .build();
        final byte[] manifestBytes =
                ClprEndpointManifest.PROTOBUF.toBytes(manifest).toByteArray();
        final var verified = verifiedBundle()
                .blockHash(BLOCK_HASH)
                .content(content)
                .metadata(proven())
                .manifestBytes(manifestBytes)
                .build();

        try (final var verifier = mockStatic(SeiCometBftProofVerifier.class)) {
            verifier.when(() -> SeiCometBftProofVerifier.verifyBundle(BUNDLE_PAYLOAD, TRUST_ANCHOR, CHANNEL_CONTEXT))
                    .thenReturn(verified);

            final var result = new SeiVerifyBundleCall(
                            mockEnhancement(), gasCalculator, BUNDLE_PAYLOAD, TRUST_ANCHOR, CHANNEL_CONTEXT)
                    .execute(frame);

            assertThat(result.responseCode()).isEqualTo(SUCCESS);
            final var decoded = ClprVerifierAbi.VERIFY_BUNDLE_RETURN.decode(
                    result.fullResult().output().toArray());
            assertThat(decoded.size()).isEqualTo(5);
            final Tuple manifestStruct = decoded.get(4);
            // manifest struct: (uint64 version, bytes serviceAddress, endpoints[])
            assertThat(((java.math.BigInteger) manifestStruct.get(0)).longValue())
                    .isEqualTo(3L);
            assertThat(((byte[]) manifestStruct.get(1)).length).isEqualTo(20);
        }
    }

    @Test
    void manifestOnlyBundleSucceeds() {
        // Manifest-only recovery bundle (spec §8.1.4): the verifier surfaced null content and null queue
        // metadata but a proven manifest. Via the shared bundle selector (channel context present) with the feature
        // flag on the Call emits the 5-member manifest-aware return whose metaTuple carries the zero nextMessageId
        // sentinel (metadata absent) plus the manifest — identical to a normal bundle return with a manifest.
        final var manifest = ClprEndpointManifest.newBuilder()
                .version(9L)
                .serviceAddress(Bytes.wrap(new byte[20]))
                .build();
        final byte[] manifestBytes =
                ClprEndpointManifest.PROTOBUF.toBytes(manifest).toByteArray();
        final var verified = verifiedBundle()
                .blockHash(BLOCK_HASH)
                .manifestBytes(manifestBytes)
                .build();

        try (final var verifier = mockStatic(SeiCometBftProofVerifier.class)) {
            verifier.when(() -> SeiCometBftProofVerifier.verifyBundle(BUNDLE_PAYLOAD, TRUST_ANCHOR, CHANNEL_CONTEXT))
                    .thenReturn(verified);

            final var result = subject().execute(frame);

            assertThat(result.responseCode()).isEqualTo(SUCCESS);
            final var decoded = ClprVerifierAbi.VERIFY_BUNDLE_RETURN.decode(
                    result.fullResult().output().toArray());
            assertThat(decoded.size()).isEqualTo(5);
            final Tuple metaTuple = decoded.get(0);
            // metadata-absent sentinel: nextMessageId == 0
            assertThat(((java.math.BigInteger) metaTuple.get(0)).longValue()).isZero();
            // no messages, no rotation
            assertThat((Object[]) decoded.get(1)).isEmpty();
            assertThat(((byte[]) decoded.get(2)).length).isZero();
            assertThat(((byte[]) decoded.get(3)).length).isZero();
            final Tuple manifestStruct = decoded.get(4);
            assertThat(((java.math.BigInteger) manifestStruct.get(0)).longValue())
                    .isEqualTo(9L);
            assertThat(((byte[]) manifestStruct.get(1)).length).isEqualTo(20);
        }
    }

    @Test
    void rejectsMalformedProvenManifestBytes() {
        final var content = content(metadata(), Bytes.EMPTY, Bytes.EMPTY);
        final byte[] malformedManifest = ClprEndpointManifest.PROTOBUF
                .toBytes(ClprEndpointManifest.newBuilder()
                        .version(3L)
                        .serviceAddress(Bytes.wrap(new byte[20]))
                        .build())
                .append(Bytes.fromHex("c03e01"))
                .toByteArray();
        final var verified = verifiedBundle()
                .blockHash(BLOCK_HASH)
                .content(content)
                .metadata(proven())
                .manifestBytes(malformedManifest)
                .build();

        try (final var verifier = mockStatic(SeiCometBftProofVerifier.class)) {
            verifier.when(() -> SeiCometBftProofVerifier.verifyBundle(BUNDLE_PAYLOAD, TRUST_ANCHOR, CHANNEL_CONTEXT))
                    .thenReturn(verified);

            assertFailed(subject().execute(frame));
        }
    }

    @Test
    void rejectsProvenManifestVersionThatIsNotAbiEncodable() {
        // PBJ reads a uint64 >= 2^63 as a negative long; it cannot be ABI-encoded as uint64, so the call must fail.
        final var content = content(metadata(), Bytes.EMPTY, Bytes.EMPTY);
        final var provenWithNegativeVersion = new ProvenQueueMetadata(
                42,
                SENT_HASH,
                17,
                RECEIVED_HASH,
                ClprChannelStatus.ACTIVE.protoOrdinal(),
                ACKED_MESSAGE_ID,
                0L,
                new byte[32],
                -1L);
        final var verified = verifiedBundle()
                .blockHash(BLOCK_HASH)
                .content(content)
                .metadata(provenWithNegativeVersion)
                .build();

        try (final var verifier = mockStatic(SeiCometBftProofVerifier.class)) {
            verifier.when(() -> SeiCometBftProofVerifier.verifyBundle(BUNDLE_PAYLOAD, TRUST_ANCHOR, CHANNEL_CONTEXT))
                    .thenReturn(verified);

            assertFailed(subject().execute(frame));
        }
    }

    private SeiVerifyBundleCall subject() {
        return new SeiVerifyBundleCall(mockEnhancement(), gasCalculator, BUNDLE_PAYLOAD, TRUST_ANCHOR, CHANNEL_CONTEXT);
    }

    private static SeiCometBftProofVerifier.VerifiedBundle verified(
            final ClprBundleContent content, final byte[] newTrustAnchor, final byte[] newTrustAnchorId) {
        return verifiedBundle()
                .blockHash(BLOCK_HASH)
                .content(content)
                .metadata(proven())
                .trustAnchor(newTrustAnchor, newTrustAnchorId)
                .build();
    }

    private static VerifiedBundleBuilder verifiedBundle() {
        return new VerifiedBundleBuilder();
    }

    /**
     * Fluent builder for the 6-field {@link SeiCometBftProofVerifier.VerifiedBundle} used across these tests.
     */
    private static final class VerifiedBundleBuilder {
        private byte[] blockHash;
        private byte[] contentBytes;
        private ProvenQueueMetadata queueMetadata;
        private byte[] newTrustAnchor;
        private byte[] newTrustAnchorId;
        private byte[] newManifestBytes = new byte[0];

        VerifiedBundleBuilder blockHash(final byte[] value) {
            this.blockHash = value;
            return this;
        }

        VerifiedBundleBuilder content(final ClprBundleContent content) {
            this.contentBytes = ClprBundleContent.PROTOBUF.toBytes(content).toByteArray();
            return this;
        }

        VerifiedBundleBuilder contentBytes(final byte[] value) {
            this.contentBytes = value;
            return this;
        }

        VerifiedBundleBuilder metadata(final ProvenQueueMetadata value) {
            this.queueMetadata = value;
            return this;
        }

        VerifiedBundleBuilder trustAnchor(final byte[] anchor, final byte[] anchorId) {
            this.newTrustAnchor = anchor;
            this.newTrustAnchorId = anchorId;
            return this;
        }

        VerifiedBundleBuilder manifestBytes(final byte[] value) {
            this.newManifestBytes = value;
            return this;
        }

        SeiCometBftProofVerifier.VerifiedBundle build() {
            return new SeiCometBftProofVerifier.VerifiedBundle(
                    blockHash, contentBytes, queueMetadata, newTrustAnchor, newTrustAnchorId, newManifestBytes);
        }
    }

    /** The proven queue state of {@link #metadata()}, for a bundle that proves no last-message slot. */
    private static ProvenQueueMetadata proven() {
        return proven(0L, new byte[32]);
    }

    /** The proven queue state of {@link #metadata()}, for a bundle whose last message is {@code lastMessageId}. */
    private static ProvenQueueMetadata proven(final long lastMessageId, final byte[] lastMessageRunningHash) {
        return proven(ACKED_MESSAGE_ID, lastMessageId, lastMessageRunningHash);
    }

    /**
     * The proven queue state of {@link #metadata()}, from a peer that has seen up to {@code ackedMessageId}
     * acknowledged, for a bundle whose last message is {@code lastMessageId}.
     */
    private static ProvenQueueMetadata proven(
            final long ackedMessageId, final long lastMessageId, final byte[] lastMessageRunningHash) {
        return new ProvenQueueMetadata(
                42,
                SENT_HASH,
                17,
                RECEIVED_HASH,
                ClprChannelStatus.ACTIVE.protoOrdinal(),
                ackedMessageId,
                lastMessageId,
                lastMessageRunningHash,
                PROVEN_MANIFEST_VERSION);
    }

    /** Content with {@link #metadata()} and two messages. */
    private static ClprBundleContent twoMessageContent() {
        return ClprBundleContent.newBuilder()
                .metadata(metadata())
                .messages(List.of(ClprMessagePayload.DEFAULT, ClprMessagePayload.DEFAULT))
                .build();
    }

    private static ClprQueueMetadata metadata() {
        return ClprQueueMetadata.newBuilder()
                .nextMessageId(42)
                .sentRunningHash(Bytes.wrap(SENT_HASH))
                .receivedMessageId(17)
                .receivedRunningHash(Bytes.wrap(RECEIVED_HASH))
                .status(ClprChannelStatus.ACTIVE)
                .trustAnchorId(Bytes.wrap(new byte[] {7}))
                .build();
    }

    private static ClprBundleContent content(
            final ClprQueueMetadata metadata, final Bytes newTrustAnchor, final Bytes newTrustAnchorId) {
        return ClprBundleContent.newBuilder()
                .metadata(metadata)
                .newTrustAnchor(newTrustAnchor)
                .newTrustAnchorId(newTrustAnchorId)
                .build();
    }

    private static Tuple decodedTuple(final byte[] output) {
        return ClprVerifierAbi.VERIFY_BUNDLE_RETURN.decode(output);
    }

    private static void assertFailed(
            final com.hedera.node.app.service.contract.impl.exec.systemcontracts.common.Call.PricedResult result) {
        assertThat(result.responseCode()).isEqualTo(CLPR_BUNDLE_VERIFICATION_FAILED);
        assertThat(result.fullResult().result().state()).isEqualTo(MessageFrame.State.REVERT);
    }

    private static byte[] filled(final int length, final int value) {
        final byte[] bytes = new byte[length];
        java.util.Arrays.fill(bytes, (byte) value);
        return bytes;
    }
}
