// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.contract.impl.exec.systemcontracts.besuqbft.verify;

import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_BUNDLE_VERIFICATION_FAILED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.SUCCESS;
import static com.hedera.node.app.service.contract.impl.exec.systemcontracts.besuqbft.verify.BesuQBFTVerifierGas.BASE_GAS;
import static com.hedera.node.app.service.contract.impl.exec.systemcontracts.besuqbft.verify.BesuQBFTVerifierGas.GAS_PER_HEADER;
import static com.hedera.node.app.service.contract.impl.exec.systemcontracts.besuqbft.verify.BesuQBFTVerifierGas.GAS_PER_SEAL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.AdditionalMatchers.aryEq;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.esaulpaugh.headlong.abi.Tuple;
import com.hedera.hapi.node.state.clpr.ClprBundleContent;
import com.hedera.hapi.node.state.clpr.ClprChannelStatus;
import com.hedera.hapi.node.state.clpr.ClprEndpointManifest;
import com.hedera.hapi.node.state.clpr.ClprMessagePayload;
import com.hedera.hapi.node.state.clpr.ClprQueueMetadata;
import com.hedera.node.app.hapi.utils.MiscCryptoUtils;
import com.hedera.node.app.service.clpr.impl.verifier.BesuQbftVerifier;
import com.hedera.node.app.service.clpr.impl.verifier.ClprVerifierAbi;
import com.hedera.node.app.service.clpr.impl.verifier.ProofException;
import com.hedera.node.app.service.contract.impl.exec.systemcontracts.common.Call;
import com.hedera.node.app.service.contract.impl.test.exec.systemcontracts.common.CallTestBase;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.function.UnaryOperator;
import org.hyperledger.besu.evm.frame.MessageFrame;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedConstruction;

class BesuQBFTVerifyBundleCallTest extends CallTestBase {

    // A realistic multi-node trust anchor: RLP([encodedValidatorSet, serviceAddr20, codeHash32])
    // encodedValidatorSet = BesuQbftVerifier.encodeValidatorSet([addr20])
    private static final byte[] VALIDATOR_ADDR = new byte[20];
    private static final byte[] NEW_VALIDATOR_ADDR = new byte[20];
    private static final byte[] SERVICE_ADDR = new byte[20];
    private static final byte[] CODE_HASH = new byte[32];
    private static final byte[] CHANNEL_ID = new byte[32];

    static {
        VALIDATOR_ADDR[0] = 0x11;
        NEW_VALIDATOR_ADDR[0] = 0x12;
        SERVICE_ADDR[0] = 0x22;
        CODE_HASH[0] = 0x33;
        CHANNEL_ID[0] = 0x44;
    }

    private static final long ANCHOR_BLOCK = 100L;
    private static final long PROVEN_BLOCK = 200L;

    /** The work of a bundle with no hops whose current block carries one seal, unless a test sets another. */
    private static final BesuQbftVerifier.BundleWork ONE_SEAL = new BesuQbftVerifier.BundleWork(1, 1);

    @BeforeEach
    void setUp() {
        lenient().when(frame.getRemainingGas()).thenReturn(Long.MAX_VALUE);
    }

    private static byte[] buildTrustAnchorRlp() {
        return fullTrustAnchor(VALIDATOR_ADDR, ANCHOR_BLOCK);
    }

    private static byte[] fullTrustAnchor(final byte[] validator, final long anchorBlockNumber) {
        return new BesuQbftVerifier.TrustAnchor(
                        BesuQbftVerifier.encodeValidatorSet(List.of(validator)),
                        SERVICE_ADDR,
                        CODE_HASH,
                        anchorBlockNumber)
                .encode();
    }

    private static byte[] blockNumberId(final long blockNumber) {
        return ByteBuffer.allocate(Long.BYTES).putLong(blockNumber).array();
    }

    /** {@code channelId(32) || serviceAddress(20)}, as returned by {@code verifyConfig}. */
    private static byte[] channelContext(final byte[] channelId, final byte[] serviceAddress) {
        return Bytes.wrap(channelId).append(Bytes.wrap(serviceAddress)).toByteArray();
    }

    @Test
    void returnsProvenManifestVersionIgnoringRelayedContent() {
        // The relayed content claims an inflated endpoint-manifest version (999); the proven queue metadata says 7.
        // The returned metaTuple must carry the PROVEN value — a relay cannot inflate it to make the peer look
        // up-to-date and suppress our manifest re-pushes (spec §4.5, liveness).
        final var relayed = relayedMetadata(filled(32, 0x02))
                .copyBuilder()
                .endpointManifestVersion(999L)
                .build();

        final var result = executeWith(verifiedBundle(contentBytes(relayed), new byte[0]));

        assertThat(result.responseCode()).isEqualTo(SUCCESS);
        final Tuple metaTuple = ClprVerifierAbi.VERIFY_BUNDLE_RETURN
                .decode(result.fullResult().output().toArray())
                .get(0);
        assertThat(((BigInteger) metaTuple.get(0)).longValueExact()).isEqualTo(42L);
        assertThat(((BigInteger) metaTuple.get(5)).longValueExact()).isEqualTo(7L); // from PROVEN metadata
    }

    @Test
    void acceptsRelayedMetadataThatMatchesTheProvenState() {
        final var result = executeWith(verifiedBundle(contentBytes(relayedMetadata(filled(32, 0x02))), new byte[0]));

        assertThat(result.responseCode()).isEqualTo(SUCCESS);
        final Tuple metaTuple = ClprVerifierAbi.VERIFY_BUNDLE_RETURN
                .decode(result.fullResult().output().toArray())
                .get(0);
        assertThat(((BigInteger) metaTuple.get(0)).longValueExact()).isEqualTo(42L);
        assertThat(((BigInteger) metaTuple.get(2)).longValueExact()).isEqualTo(17L);
    }

    @Test
    void rejectsRelayedMetadataThatDiffersFromTheProvenState() {
        final ClprQueueMetadata honest = relayedMetadata(filled(32, 0x02));
        final List<UnaryOperator<ClprQueueMetadata>> tamperings = List.of(
                m -> m.copyBuilder().nextMessageId(43).build(),
                m -> m.copyBuilder().receivedMessageId(18).build(),
                m -> m.copyBuilder().status(ClprChannelStatus.CLOSING).build(),
                m -> m.copyBuilder()
                        .sentRunningHash(Bytes.wrap(filled(32, 0x09)))
                        .build(),
                m -> m.copyBuilder()
                        .receivedRunningHash(Bytes.wrap(filled(32, 0x09)))
                        .build());

        for (final var tamper : tamperings) {
            final var result = executeWith(verifiedBundle(contentBytes(tamper.apply(honest)), new byte[0]));
            assertThat(result.responseCode()).isEqualTo(CLPR_BUNDLE_VERIFICATION_FAILED);
        }
    }

    @Test
    void partialBundleReturnsMetadataAsOfItsLastMessage() {
        // The peer has queued up to message 41 and acknowledged up to 25; the bundle carries 3 messages ending at 30.
        final var result =
                executeWith(partialBundle(threeMessages(), messageRunningHashSlot(CHANNEL_ID, 30L), filled(32, 0x05)));

        assertThat(result.responseCode()).isEqualTo(SUCCESS);
        final Tuple metaTuple = ClprVerifierAbi.VERIFY_BUNDLE_RETURN
                .decode(result.fullResult().output().toArray())
                .get(0);
        assertThat(((BigInteger) metaTuple.get(0)).longValueExact()).isEqualTo(31L);
        assertThat((byte[]) metaTuple.get(1)).isEqualTo(filled(32, 0x05));
        assertThat(((BigInteger) metaTuple.get(2)).longValueExact()).isEqualTo(17L);
        assertThat((byte[]) metaTuple.get(3)).isEqualTo(filled(32, 0x03));
    }

    @Test
    void rejectsPartialBundleWhoseLastMessageSlotMatchesNoMessage() {
        final List<byte[]> unmatched = List.of(
                messageRunningHashSlot(CHANNEL_ID, 27L), // below acked + messageCount
                messageRunningHashSlot(CHANNEL_ID, 42L), // not yet queued
                messageRunningHashSlot(filled(32, 0x45), 30L)); // another channel

        for (final byte[] slotKey : unmatched) {
            final var result = executeWith(partialBundle(threeMessages(), slotKey, filled(32, 0x05)));
            assertThat(result.responseCode()).isEqualTo(CLPR_BUNDLE_VERIFICATION_FAILED);
        }
    }

    @Test
    void ignoresLastMessageSlotOfABundleWithoutMessages() {
        final var result =
                executeWith(partialBundle(List.of(), messageRunningHashSlot(CHANNEL_ID, 30L), filled(32, 0x05)));

        assertThat(result.responseCode()).isEqualTo(SUCCESS);
        final Tuple metaTuple = ClprVerifierAbi.VERIFY_BUNDLE_RETURN
                .decode(result.fullResult().output().toArray())
                .get(0);
        assertThat(((BigInteger) metaTuple.get(0)).longValueExact()).isEqualTo(42L);
        assertThat((byte[]) metaTuple.get(1)).isEqualTo(filled(32, 0x02));
    }

    @Test
    void bundleEndingAtThePeersLastMessageKeepsTheProvenMetadata() {
        final var content = ClprBundleContent.newBuilder()
                .metadata(relayedMetadata(filled(32, 0x02)))
                .messages(threeMessages())
                .build();

        final var result = executeWith(verifiedBundle(contentBytes(content), new byte[0]));

        assertThat(result.responseCode()).isEqualTo(SUCCESS);
        final Tuple metaTuple = ClprVerifierAbi.VERIFY_BUNDLE_RETURN
                .decode(result.fullResult().output().toArray())
                .get(0);
        assertThat(((BigInteger) metaTuple.get(0)).longValueExact()).isEqualTo(42L);
        assertThat((byte[]) metaTuple.get(1)).isEqualTo(filled(32, 0x02));
    }

    @Test
    void rejectsContentWithoutMetadata() {
        // Non-empty content (it carries another field) without the metadata it must be checked against.
        final byte[] content = contentBytes(ClprBundleContent.newBuilder()
                .newTrustAnchorId(Bytes.wrap(new byte[] {1}))
                .build());

        final var result = executeWith(verifiedBundle(content, new byte[0]));

        assertThat(result.responseCode()).isEqualTo(CLPR_BUNDLE_VERIFICATION_FAILED);
    }

    @Test
    void rejectsRelayClaimedTrustAnchorWithoutProvenRotation() {
        final var content = ClprBundleContent.newBuilder()
                .metadata(relayedMetadata(filled(32, 0x02)))
                .newTrustAnchor(Bytes.wrap(fullTrustAnchor(NEW_VALIDATOR_ADDR, PROVEN_BLOCK)))
                .newTrustAnchorId(Bytes.wrap(new byte[] {9}))
                .build();

        final var result = executeWith(verifiedBundle(contentBytes(content), new byte[0]));

        assertThat(result.responseCode()).isEqualTo(CLPR_BUNDLE_VERIFICATION_FAILED);
    }

    @Test
    void rejectsRelayClaimedTrustAnchorIdWithoutProvenRotation() {
        final var content = ClprBundleContent.newBuilder()
                .metadata(relayedMetadata(filled(32, 0x02)))
                .newTrustAnchorId(Bytes.wrap(new byte[] {9}))
                .build();

        final var result = executeWith(verifiedBundle(contentBytes(content), new byte[0]));

        assertThat(result.responseCode()).isEqualTo(CLPR_BUNDLE_VERIFICATION_FAILED);
    }

    @Test
    void returnsProvenTrustAnchorRotation() {
        final byte[] provenSet = BesuQbftVerifier.encodeValidatorSet(List.of(NEW_VALIDATOR_ADDR));
        final var verified = verifiedBundle(
                contentBytes(relayedMetadata(filled(32, 0x02))), new byte[0], provenSet, blockNumberId(PROVEN_BLOCK));

        final var result = executeWith(verified);

        assertThat(result.responseCode()).isEqualTo(SUCCESS);
        final var decoded = ClprVerifierAbi.VERIFY_BUNDLE_RETURN.decode(
                result.fullResult().output().toArray());
        // The proven validator set, with the service address and code hash carried over from the current anchor.
        assertThat((byte[]) decoded.get(2)).isEqualTo(fullTrustAnchor(NEW_VALIDATOR_ADDR, PROVEN_BLOCK));
        assertThat((byte[]) decoded.get(3)).isEqualTo(blockNumberId(PROVEN_BLOCK));
    }

    @Test
    void returnsProvenContractModeAdvanceWithTheValidatorContractCarriedOver() {
        final var contract = new BesuQbftVerifier.ValidatorContract(
                filled(20, 0x55), filled(32, 0x56), filled(32, 0x57), filled(32, 0x58));
        final var currentAnchor = new BesuQbftVerifier.TrustAnchor(
                BesuQbftVerifier.encodeValidatorSet(List.of(VALIDATOR_ADDR)),
                SERVICE_ADDR,
                CODE_HASH,
                ANCHOR_BLOCK,
                contract);
        final byte[] provenSet = BesuQbftVerifier.encodeValidatorSet(List.of(NEW_VALIDATOR_ADDR));
        final byte[] provenStorageRoot = filled(32, 0x59);
        final var verified = new BesuQbftVerifier.VerifiedBundle(
                filled(32, 0x01),
                contentBytes(relayedMetadata(filled(32, 0x02))),
                provenMetadata(),
                provenSet,
                blockNumberId(PROVEN_BLOCK),
                new byte[0],
                provenStorageRoot);

        final var result = executeWith(verified, channelContext(CHANNEL_ID, SERVICE_ADDR), currentAnchor.encode());

        assertThat(result.responseCode()).isEqualTo(SUCCESS);
        final var decoded = ClprVerifierAbi.VERIFY_BUNDLE_RETURN.decode(
                result.fullResult().output().toArray());
        final var returned = BesuQbftVerifier.TrustAnchor.decode((byte[]) decoded.get(2));
        assertThat(returned.encode())
                .isEqualTo(currentAnchor
                        .advance(provenSet, PROVEN_BLOCK, provenStorageRoot)
                        .encode());
        assertThat(returned.mode()).isEqualTo(BesuQbftVerifier.TrustAnchor.CONTRACT_MODE);
        assertThat(returned.validatorContract().storageRoot32()).isEqualTo(provenStorageRoot);
        assertThat(returned.validatorContract().address20()).isEqualTo(contract.address20());
        assertThat((byte[]) decoded.get(3)).isEqualTo(blockNumberId(PROVEN_BLOCK));
    }

    @Test
    void contentLessBundleReturnsAContractModeAdvance() {
        // A content-less contract-mode bundle (e.g. only the validator contract's storage root moved) keeps the full
        // contract-mode successor: validator contract carried over, new storage root.
        final var currentAnchor = new BesuQbftVerifier.TrustAnchor(
                BesuQbftVerifier.encodeValidatorSet(List.of(VALIDATOR_ADDR)),
                SERVICE_ADDR,
                CODE_HASH,
                ANCHOR_BLOCK,
                new BesuQbftVerifier.ValidatorContract(
                        filled(20, 0x55), filled(32, 0x56), filled(32, 0x57), filled(32, 0x58)));
        final byte[] provenSet = BesuQbftVerifier.encodeValidatorSet(List.of(VALIDATOR_ADDR));
        final byte[] provenStorageRoot = filled(32, 0x59);
        final var verified = new BesuQbftVerifier.VerifiedBundle(
                filled(32, 0x01),
                new byte[0],
                provenMetadata(),
                provenSet,
                blockNumberId(PROVEN_BLOCK),
                new byte[0],
                provenStorageRoot);

        final var result = executeWith(verified, channelContext(CHANNEL_ID, SERVICE_ADDR), currentAnchor.encode());

        assertThat(result.responseCode()).isEqualTo(SUCCESS);
        final var decoded = ClprVerifierAbi.VERIFY_BUNDLE_RETURN.decode(
                result.fullResult().output().toArray());
        assertThat((byte[]) decoded.get(2))
                .isEqualTo(currentAnchor
                        .advance(provenSet, PROVEN_BLOCK, provenStorageRoot)
                        .encode());
        assertThat((byte[]) decoded.get(3)).isEqualTo(blockNumberId(PROVEN_BLOCK));
    }

    @Test
    void rejectsContractModeAdvanceWithoutAProvenStorageRoot() {
        // A contract-mode successor needs the validator contract's storage root; an advance that lacks one fails
        // the call cleanly instead of storing a malformed anchor.
        final var currentAnchor = new BesuQbftVerifier.TrustAnchor(
                BesuQbftVerifier.encodeValidatorSet(List.of(VALIDATOR_ADDR)),
                SERVICE_ADDR,
                CODE_HASH,
                ANCHOR_BLOCK,
                new BesuQbftVerifier.ValidatorContract(
                        filled(20, 0x55), filled(32, 0x56), filled(32, 0x57), filled(32, 0x58)));
        final var verified = new BesuQbftVerifier.VerifiedBundle(
                filled(32, 0x01),
                contentBytes(relayedMetadata(filled(32, 0x02))),
                provenMetadata(),
                BesuQbftVerifier.encodeValidatorSet(List.of(NEW_VALIDATOR_ADDR)),
                blockNumberId(PROVEN_BLOCK),
                new byte[0],
                new byte[0]);

        final var result = executeWith(verified, channelContext(CHANNEL_ID, SERVICE_ADDR), currentAnchor.encode());

        assertThat(result.responseCode()).isEqualTo(CLPR_BUNDLE_VERIFICATION_FAILED);
    }

    @Test
    void acceptsRelayClaimedTrustAnchorEqualToTheProvenRotation() {
        final byte[] provenSet = BesuQbftVerifier.encodeValidatorSet(List.of(NEW_VALIDATOR_ADDR));
        final var content = ClprBundleContent.newBuilder()
                .metadata(relayedMetadata(filled(32, 0x02)))
                .newTrustAnchor(Bytes.wrap(fullTrustAnchor(NEW_VALIDATOR_ADDR, PROVEN_BLOCK)))
                .build();

        final var result =
                executeWith(verifiedBundle(contentBytes(content), new byte[0], provenSet, blockNumberId(PROVEN_BLOCK)));

        assertThat(result.responseCode()).isEqualTo(SUCCESS);
    }

    @Test
    void rejectsRelayClaimedTrustAnchorThatDiffersFromTheProvenRotation() {
        final byte[] provenSet = BesuQbftVerifier.encodeValidatorSet(List.of(NEW_VALIDATOR_ADDR));
        final var content = ClprBundleContent.newBuilder()
                .metadata(relayedMetadata(filled(32, 0x02)))
                .newTrustAnchor(Bytes.wrap(fullTrustAnchor(VALIDATOR_ADDR, PROVEN_BLOCK)))
                .build();

        final var result =
                executeWith(verifiedBundle(contentBytes(content), new byte[0], provenSet, blockNumberId(PROVEN_BLOCK)));

        assertThat(result.responseCode()).isEqualTo(CLPR_BUNDLE_VERIFICATION_FAILED);
    }

    @Test
    void rejectsChannelContextOfWrongLength() {
        final var verified = verifiedBundle(contentBytes(relayedMetadata(filled(32, 0x02))), new byte[0]);

        for (final byte[] badContext : List.of(new byte[0], CHANNEL_ID, new byte[53])) {
            assertThat(executeWith(verified, badContext).responseCode()).isEqualTo(CLPR_BUNDLE_VERIFICATION_FAILED);
        }
    }

    @Test
    void rejectsChannelContextForAnotherServiceAddress() {
        final byte[] otherService = SERVICE_ADDR.clone();
        otherService[19] = 0x01;
        final var verified = verifiedBundle(contentBytes(relayedMetadata(filled(32, 0x02))), new byte[0]);

        final var result = executeWith(verified, channelContext(CHANNEL_ID, otherService));

        assertThat(result.responseCode()).isEqualTo(CLPR_BUNDLE_VERIFICATION_FAILED);
    }

    @Test
    void returnsProvenEndpointManifestStruct() {
        final var result =
                executeWith(verifiedBundle(contentBytes(relayedMetadata(filled(32, 0x02))), manifestBytes(3L)));

        assertThat(result.responseCode()).isEqualTo(SUCCESS);
        final Tuple manifestStruct = ClprVerifierAbi.VERIFY_BUNDLE_RETURN
                .decode(result.fullResult().output().toArray())
                .get(4);
        assertThat(((BigInteger) manifestStruct.get(0)).longValueExact()).isEqualTo(3L);
    }

    @Test
    void rejectsMalformedEndpointManifestBytes() {
        final byte[] malformedManifest =
                Bytes.wrap(manifestBytes(3L)).append(Bytes.fromHex("c03e01")).toByteArray();

        final var result =
                executeWith(verifiedBundle(contentBytes(relayedMetadata(filled(32, 0x02))), malformedManifest));

        assertThat(result.responseCode()).isEqualTo(CLPR_BUNDLE_VERIFICATION_FAILED);
    }

    @Test
    void rejectsQueueMetadataThatIsNotAbiEncodable() {
        // A 5-byte sentRunningHash cannot be ABI-encoded as bytes32, so the call must fail instead of throwing.
        final var result = executeWith(verifiedBundle(contentBytes(relayedMetadata(filled(5, 0x02))), new byte[0]));

        assertThat(result.responseCode()).isEqualTo(CLPR_BUNDLE_VERIFICATION_FAILED);
    }

    @Test
    void manifestOnlyRecoveryBundleReturnsAbsentMetadataWithManifest() {
        final var result = executeWith(verifiedBundle(new byte[0], manifestBytes(4L)));

        assertThat(result.responseCode()).isEqualTo(SUCCESS);
        final var decoded = ClprVerifierAbi.VERIFY_BUNDLE_RETURN.decode(
                result.fullResult().output().toArray());
        final Tuple metaTuple = decoded.get(0);
        final Tuple manifestStruct = decoded.get(4);
        assertThat(((BigInteger) metaTuple.get(0)).longValueExact()).isZero();
        assertThat(((BigInteger) manifestStruct.get(0)).longValueExact()).isEqualTo(4L);
    }

    @Test
    void manifestOnlyBundleReturnsAProvenRotation() {
        // A content-less bundle that crossed a rotation: the proven anchor must not be dropped.
        final byte[] provenSet = BesuQbftVerifier.encodeValidatorSet(List.of(NEW_VALIDATOR_ADDR));
        final var result =
                executeWith(verifiedBundle(new byte[0], manifestBytes(4L), provenSet, blockNumberId(PROVEN_BLOCK)));

        assertThat(result.responseCode()).isEqualTo(SUCCESS);
        final var decoded = ClprVerifierAbi.VERIFY_BUNDLE_RETURN.decode(
                result.fullResult().output().toArray());
        assertThat(((BigInteger) ((Tuple) decoded.get(0)).get(0)).longValueExact())
                .isZero();
        assertThat((byte[]) decoded.get(2)).isEqualTo(fullTrustAnchor(NEW_VALIDATOR_ADDR, PROVEN_BLOCK));
        assertThat((byte[]) decoded.get(3)).isEqualTo(blockNumberId(PROVEN_BLOCK));
        assertThat(((BigInteger) ((Tuple) decoded.get(4)).get(0)).longValueExact())
                .isEqualTo(4L);
    }

    @Test
    void rotationOnlyBundleWithoutContentReturnsTheProvenAnchor() {
        final byte[] provenSet = BesuQbftVerifier.encodeValidatorSet(List.of(NEW_VALIDATOR_ADDR));
        final var result =
                executeWith(verifiedBundle(new byte[0], new byte[0], provenSet, blockNumberId(PROVEN_BLOCK)));

        assertThat(result.responseCode()).isEqualTo(SUCCESS);
        final var decoded = ClprVerifierAbi.VERIFY_BUNDLE_RETURN.decode(
                result.fullResult().output().toArray());
        assertThat(((BigInteger) ((Tuple) decoded.get(0)).get(0)).longValueExact())
                .isZero();
        assertThat((byte[]) decoded.get(2)).isEqualTo(fullTrustAnchor(NEW_VALIDATOR_ADDR, PROVEN_BLOCK));
        assertThat((byte[]) decoded.get(3)).isEqualTo(blockNumberId(PROVEN_BLOCK));
        assertThat(((BigInteger) ((Tuple) decoded.get(4)).get(0)).longValueExact())
                .isZero();
    }

    @Test
    void revertsWithoutRecoveringAnySealWhenTheFrameCannotPayTheGasRequirement() {
        final var work = new BesuQbftVerifier.BundleWork(3, 7);
        final long required = BASE_GAS + 3 * GAS_PER_HEADER + 7 * GAS_PER_SEAL;
        given(frame.getRemainingGas()).willReturn(required - 1);

        try (final MockedConstruction<BesuQbftVerifier> verifiers = mockVerifierPricedAt(work)) {
            final var result = new BesuQBFTVerifyBundleCall(
                            mockEnhancement(),
                            gasCalculator,
                            new byte[] {1, 2, 3},
                            buildTrustAnchorRlp(),
                            channelContext(CHANNEL_ID, SERVICE_ADDR))
                    .execute(frame);

            assertThat(result.responseCode()).isEqualTo(CLPR_BUNDLE_VERIFICATION_FAILED);
            assertThat(result.fullResult().result().state()).isEqualTo(MessageFrame.State.REVERT);
            assertThat(result.fullResult().gasRequirement()).isEqualTo(required);
            verify(verifiers.constructed().getFirst(), never()).verifyBundle(any(), any(), any());
        }
    }

    @Test
    void theGasRequirementGrowsWithTheHeadersAndSeals() {
        final var content = contentBytes(relayedMetadata(filled(32, 0x02)));

        final long oneSeal =
                executeWith(verifiedBundle(content, new byte[0])).fullResult().gasRequirement();
        final long manySeals;
        try (final MockedConstruction<BesuQbftVerifier> ignored =
                mockConstruction(BesuQbftVerifier.class, (mock, ctx) -> {
                    given(mock.bundleWork(any(), any(BesuQbftVerifier.TrustAnchor.class)))
                            .willReturn(new BesuQbftVerifier.BundleWork(3, 9));
                    given(mock.verifyBundle(any(), any(BesuQbftVerifier.TrustAnchor.class), aryEq(CHANNEL_ID)))
                            .willReturn(verifiedBundle(content, new byte[0]));
                })) {
            final var result = new BesuQBFTVerifyBundleCall(
                            mockEnhancement(),
                            gasCalculator,
                            new byte[] {1, 2, 3},
                            buildTrustAnchorRlp(),
                            channelContext(CHANNEL_ID, SERVICE_ADDR))
                    .execute(frame);
            assertThat(result.responseCode()).isEqualTo(SUCCESS);
            manySeals = result.fullResult().gasRequirement();
        }

        assertThat(oneSeal).isEqualTo(BASE_GAS + GAS_PER_HEADER + GAS_PER_SEAL);
        assertThat(manySeals).isEqualTo(BASE_GAS + 3 * GAS_PER_HEADER + 9 * GAS_PER_SEAL);
    }

    @Test
    void revertsAtTheBaseGasWithoutVerifyingWhenTheBundleCannotBePriced() {
        try (final MockedConstruction<BesuQbftVerifier> verifiers = mockConstruction(
                BesuQbftVerifier.class,
                (mock, ctx) -> given(mock.bundleWork(any(), any(BesuQbftVerifier.TrustAnchor.class)))
                        .willThrow(ProofException.besuQbft("bundle crosses 33 hops; at most 32 are accepted")))) {
            final var result = new BesuQBFTVerifyBundleCall(
                            mockEnhancement(),
                            gasCalculator,
                            new byte[] {1, 2, 3},
                            buildTrustAnchorRlp(),
                            channelContext(CHANNEL_ID, SERVICE_ADDR))
                    .execute(frame);

            assertThat(result.responseCode()).isEqualTo(CLPR_BUNDLE_VERIFICATION_FAILED);
            assertThat(result.fullResult().gasRequirement()).isEqualTo(BASE_GAS);
            verify(verifiers.constructed().getFirst(), never()).verifyBundle(any(), any(), any());
        }
    }

    private static MockedConstruction<BesuQbftVerifier> mockVerifierPricedAt(final BesuQbftVerifier.BundleWork work) {
        return mockConstruction(
                BesuQbftVerifier.class,
                (mock, ctx) -> given(mock.bundleWork(any(), any(BesuQbftVerifier.TrustAnchor.class)))
                        .willReturn(work));
    }

    @Test
    void rejectsEmptyBundleWithoutEndpointManifestOrRotation() {
        final var result = executeWith(verifiedBundle(new byte[0], new byte[0]));

        assertThat(result.responseCode()).isEqualTo(CLPR_BUNDLE_VERIFICATION_FAILED);
    }

    private Call.PricedResult executeWith(final BesuQbftVerifier.VerifiedBundle verified) {
        return executeWith(verified, channelContext(CHANNEL_ID, SERVICE_ADDR));
    }

    /**
     * Runs the call with the verifier mocked to return {@code verified} only when it is asked to verify
     * {@link #CHANNEL_ID}; any other channel id makes the mock return {@code null}, which fails the call.
     */
    private Call.PricedResult executeWith(final BesuQbftVerifier.VerifiedBundle verified, final byte[] channelContext) {
        return executeWith(verified, channelContext, buildTrustAnchorRlp());
    }

    private Call.PricedResult executeWith(
            final BesuQbftVerifier.VerifiedBundle verified, final byte[] channelContext, final byte[] trustAnchor) {
        try (final MockedConstruction<BesuQbftVerifier> ignored =
                mockConstruction(BesuQbftVerifier.class, (mock, ctx) -> {
                    lenient()
                            .when(mock.bundleWork(any(), any(BesuQbftVerifier.TrustAnchor.class)))
                            .thenReturn(ONE_SEAL);
                    given(mock.verifyBundle(any(), any(BesuQbftVerifier.TrustAnchor.class), aryEq(CHANNEL_ID)))
                            .willReturn(verified);
                })) {
            return new BesuQBFTVerifyBundleCall(
                            mockEnhancement(), gasCalculator, new byte[] {1, 2, 3}, trustAnchor, channelContext)
                    .execute(frame);
        }
    }

    private static BesuQbftVerifier.VerifiedBundle verifiedBundle(
            final byte[] contentBytes, final byte[] newEndpointManifestBytes) {
        return verifiedBundle(contentBytes, newEndpointManifestBytes, new byte[0], new byte[0]);
    }

    private static BesuQbftVerifier.VerifiedBundle verifiedBundle(
            final byte[] contentBytes,
            final byte[] newEndpointManifestBytes,
            final byte[] newTrustAnchor,
            final byte[] newTrustAnchorId) {
        return new BesuQbftVerifier.VerifiedBundle(
                filled(32, 0x01),
                contentBytes,
                provenMetadata(),
                newTrustAnchor,
                newTrustAnchorId,
                newEndpointManifestBytes);
    }

    /** The proven queue state the relayed metadata of {@link #relayedMetadata} matches. */
    private static BesuQbftVerifier.QueueMetadata provenMetadata() {
        return new BesuQbftVerifier.QueueMetadata(
                42,
                filled(32, 0x02),
                17,
                filled(32, 0x03),
                ClprChannelStatus.ACTIVE.protoOrdinal(),
                filled(32, 0x04),
                7L);
    }

    /**
     * A bundle of {@code messages} whose proof carries a 6th slot {@code lastMessageSlotKey} holding
     * {@code lastMessageRunningHash}, against a peer that queued up to message 41 and acknowledged up to 25.
     */
    private static BesuQbftVerifier.VerifiedBundle partialBundle(
            final List<ClprMessagePayload> messages,
            final byte[] lastMessageSlotKey,
            final byte[] lastMessageRunningHash) {
        final var content = ClprBundleContent.newBuilder()
                .metadata(relayedMetadata(filled(32, 0x02)))
                .messages(messages)
                .build();
        final var proven = new BesuQbftVerifier.QueueMetadata(
                42,
                filled(32, 0x02),
                17,
                filled(32, 0x03),
                ClprChannelStatus.ACTIVE.protoOrdinal(),
                lastMessageRunningHash,
                7L,
                25L,
                lastMessageSlotKey);
        return new BesuQbftVerifier.VerifiedBundle(
                filled(32, 0x01), contentBytes(content), proven, new byte[0], new byte[0], new byte[0]);
    }

    private static List<ClprMessagePayload> threeMessages() {
        return List.of(ClprMessagePayload.DEFAULT, ClprMessagePayload.DEFAULT, ClprMessagePayload.DEFAULT);
    }

    /** The running-hash slot of message {@code id}: {@code keccak256(id ‖ keccak256(channelId ‖ 1)) + 1}. */
    private static byte[] messageRunningHashSlot(final byte[] channelId, final long id) {
        final byte[] queueBase = keccak256(Bytes.wrap(channelId).append(Bytes.wrap(uint256(1))));
        final byte[] slot = keccak256(Bytes.wrap(uint256(id)).append(Bytes.wrap(queueBase)));
        for (int i = 31; i >= 0 && ++slot[i] == 0; i--) {
            // carry into the next byte
        }
        return slot;
    }

    private static byte[] uint256(final long value) {
        final byte[] out = new byte[32];
        ByteBuffer.wrap(out, 24, Long.BYTES).putLong(value);
        return out;
    }

    private static byte[] keccak256(final Bytes input) {
        return MiscCryptoUtils.keccak256DigestOf(input.toByteArray());
    }

    private static ClprQueueMetadata relayedMetadata(final byte[] sentRunningHash) {
        return ClprQueueMetadata.newBuilder()
                .nextMessageId(42)
                .sentRunningHash(Bytes.wrap(sentRunningHash))
                .receivedMessageId(17)
                .receivedRunningHash(Bytes.wrap(filled(32, 0x03)))
                .status(ClprChannelStatus.ACTIVE)
                .build();
    }

    private static byte[] contentBytes(final ClprQueueMetadata metadata) {
        return contentBytes(ClprBundleContent.newBuilder().metadata(metadata).build());
    }

    private static byte[] contentBytes(final ClprBundleContent content) {
        return ClprBundleContent.PROTOBUF.toBytes(content).toByteArray();
    }

    private static byte[] manifestBytes(final long version) {
        return ClprEndpointManifest.PROTOBUF
                .toBytes(ClprEndpointManifest.newBuilder()
                        .version(version)
                        .serviceAddress(Bytes.wrap(new byte[20]))
                        .build())
                .toByteArray();
    }

    private static byte[] filled(final int length, final int value) {
        final byte[] bytes = new byte[length];
        Arrays.fill(bytes, (byte) value);
        return bytes;
    }
}
