// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.contract.impl.test.exec.systemcontracts.clpr.verify;

import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_VERIFIER_CONFIG_FAILED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.hedera.hapi.block.stream.MerklePath;
import com.hedera.hapi.block.stream.SiblingNode;
import com.hedera.hapi.block.stream.StateProof;
import com.hedera.hapi.block.stream.TssSignedBlockProof;
import com.hedera.hapi.node.base.Timestamp;
import com.hedera.hapi.node.state.clpr.ClprEndpointManifest;
import com.hedera.hapi.node.state.clpr.ClprLedgerConfiguration;
import com.hedera.hapi.platform.state.StateItem;
import com.hedera.hapi.platform.state.StateValue;
import com.hedera.node.app.hapi.utils.blocks.HashUtils;
import com.hedera.node.app.hapi.utils.blocks.NativeTssVerifier;
import com.hedera.node.app.hapi.utils.blocks.StateProofVerifier;
import com.hedera.node.app.hapi.utils.blocks.TssVerifier;
import com.hedera.node.app.service.contract.impl.exec.systemcontracts.clpr.verify.VerifyConfigCall;
import com.hedera.node.app.service.contract.impl.exec.systemcontracts.common.Call;
import com.hedera.node.app.service.contract.impl.exec.utils.FrameUtils;
import com.hedera.node.app.service.contract.impl.test.exec.systemcontracts.common.CallTestBase;
import com.hedera.node.config.testfixtures.HederaTestConfigBuilder;
import com.hedera.pbj.runtime.Codec;
import com.hedera.pbj.runtime.ParseException;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.config.api.Configuration;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.hiero.base.crypto.DigestType;
import org.hyperledger.besu.evm.frame.MessageFrame;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Unit test for {@link VerifyConfigCall}.
 *
 * <p>The {@link #invokeVerifyConfig} helper accepts the path to a serialized {@code StateProof}
 * file and returns the call's {@link Call.PricedResult}. Tests use it to drive the call against
 * either a synthesized in-memory proof (written to a temp file) or an externally supplied
 * fixture. The trust anchor used to authenticate the proof is read from the proven config's
 * {@code initial_trust_anchor} field rather than passed as a separate argument.
 */
@ExtendWith(MockitoExtension.class)
class VerifyConfigCallTest extends CallTestBase {

    @BeforeEach
    void setUpFrame() {
        // Pinned to SHA-384 so the SHA-256 proofs in verifiesProofsHashedWithADifferentDigestThanConfigured differ
        final Configuration config = HederaTestConfigBuilder.create()
                .withValue("blockStream.digestType", DigestType.SHA_384.name())
                .getOrCreateConfig();
        given(frame.getMessageFrameStack()).willReturn(new ArrayDeque<>());
        given(frame.getContextVariable(FrameUtils.CONFIG_CONTEXT_VARIABLE)).willReturn(config);
    }

    /**
     * Reads {@code stateProofFile} from disk and runs a {@link VerifyConfigCall}, returning
     * the call's outcome.
     *
     * @param stateProofFile path to a file containing serialized {@code StateProof} bytes
     *                       that should decode to a {@code ClprLedgerConfiguration}
     * @param tssVerifier    plugged in to the call to check the TSS aggregate signature
     * @return the call's {@link Call.PricedResult} including response code and EVM output
     */
    @NonNull
    Call.PricedResult invokeVerifyConfig(@NonNull final Path stateProofFile, @NonNull final TssVerifier tssVerifier)
            throws IOException {
        final var stateProofBytes = Files.readAllBytes(stateProofFile);
        // The manifest-aware path uses a 32-byte channelId and an empty manifest proof (these tests
        // fail at config parsing before the manifest is reached).
        final var subject = new VerifyConfigCall(
                mockEnhancement(), gasCalculator, stateProofBytes, new byte[32], new byte[0], tssVerifier);
        return subject.execute(frame);
    }

    @Test
    @DisplayName("reverts with CLPR_VERIFIER_CONFIG_FAILED when state proof bytes are malformed")
    void revertsOnMalformedProof(@TempDir final Path tempDir) throws IOException {
        final var proofFile = tempDir.resolve("malformed.proof");
        Files.write(proofFile, new byte[] {(byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff});

        final var result = invokeVerifyConfig(proofFile, new NativeTssVerifier());

        assertThat(result.isViewCall()).isTrue();
        assertThat(result.responseCode()).isEqualTo(CLPR_VERIFIER_CONFIG_FAILED);
        assertThat(result.fullResult().result().state()).isEqualTo(MessageFrame.State.REVERT);
    }

    @Test
    @Disabled("Requires a real TSS-signed peer-proof2-v1.bin fixture that is not yet committed as a "
            + "test resource. Re-enable once the fixture is checked in under src/test/resources or is "
            + "synthesized in-test from the same machinery the sender path uses.")
    void testHappyPath(@TempDir final Path tempDir) throws IOException {
        final var proofFile = Paths.get("peer-proof2-v1.bin");

        final var result = invokeVerifyConfig(proofFile, new NativeTssVerifier());

        assertThat(result.isViewCall()).isTrue();
        assertThat(result.responseCode()).isEqualTo(SUCCESS);
        assertThat(result.fullResult().result().state()).isEqualTo(MessageFrame.State.COMPLETED_SUCCESS);
    }

    @Test
    @DisplayName("reverts with CLPR_VERIFIER_CONFIG_FAILED for an empty state proof file")
    void revertsOnEmptyProofFile(@TempDir final Path tempDir) throws IOException {
        final var proofFile = tempDir.resolve("empty.proof");
        Files.write(proofFile, new byte[0]);

        final var result = invokeVerifyConfig(proofFile, new NativeTssVerifier());

        assertThat(result.isViewCall()).isTrue();
        assertThat(result.responseCode()).isEqualTo(CLPR_VERIFIER_CONFIG_FAILED);
        assertThat(result.fullResult().result().state()).isEqualTo(MessageFrame.State.REVERT);
    }

    // ---- endpoint manifest-proof path (verifyManifest, spec §4.8) ----
    // These drive the full config + manifest verification with a stubbed TssVerifier (returns true),
    // so a synthetic single-leaf StateProof — nextPathIndex=-1 so computeRootHash accepts it — reaches
    // verifyManifest without a real TSS-signed fixture.

    private static final Bytes SERVICE_ADDR = Bytes.wrap(new byte[20]);
    private static final Bytes TRUST_ANCHOR = Bytes.wrap(new byte[] {1, 2, 3, 4});

    @Test
    void rejectsUnknownFieldsInConfigProofBeforeVerifyingSignature() {
        final var proof = Bytes.wrap(configProofBytes(testConfig()))
                .append(Bytes.fromHex("c03e01"))
                .toByteArray();
        final var tss = mock(TssVerifier.class);
        final var result = invokeWithManifest(proof, validManifestProofBytes(), tss);

        assertThat(result.responseCode()).isEqualTo(CLPR_VERIFIER_CONFIG_FAILED);
        assertThat(result.fullResult().result().state()).isEqualTo(MessageFrame.State.REVERT);
        verifyNoInteractions(tss);
    }

    @Test
    void rejectsUnknownFieldsInsideProvenConfig() throws ParseException {
        // Preserve the unknown field in the fixture so it survives serialization inside the proof's opaque leaf.
        final var configBytes =
                ClprLedgerConfiguration.PROTOBUF.toBytes(testConfig()).append(Bytes.fromHex("c03e01"));
        final var configWithUnknown = ClprLedgerConfiguration.PROTOBUF.parse(
                configBytes.toReadableSequentialData(), false, true, Codec.DEFAULT_MAX_DEPTH);
        final var tss = mock(TssVerifier.class);
        final var result = invokeWithManifest(configProofBytes(configWithUnknown), validManifestProofBytes(), tss);

        assertThat(result.responseCode()).isEqualTo(CLPR_VERIFIER_CONFIG_FAILED);
        assertThat(result.fullResult().result().state()).isEqualTo(MessageFrame.State.REVERT);
        verifyNoInteractions(tss);
    }

    @Test
    void rejectsUnknownFieldsInManifestProof() {
        final var manifest = ClprEndpointManifest.newBuilder()
                .version(2L)
                .serviceAddress(SERVICE_ADDR)
                .build();
        final var proof = Bytes.wrap(manifestProofBytes(manifest))
                .append(Bytes.fromHex("c03e01"))
                .toByteArray();

        final var result = invokeWithManifest(configProofBytes(testConfig()), proof, acceptingTss());

        assertThat(result.responseCode()).isEqualTo(CLPR_VERIFIER_CONFIG_FAILED);
        assertThat(result.fullResult().result().state()).isEqualTo(MessageFrame.State.REVERT);
    }

    @Test
    @DisplayName("manifest-aware: a valid config proof + valid manifest proof verifies and returns SUCCESS")
    void verifyManifestHappyPath() {
        // Keep the pre-existing configuration wire shape: local queue accounting is a separate state.
        assertThat(ClprLedgerConfiguration.PROTOBUF.toBytes(testConfig()))
                .isEqualTo(Bytes.fromHex("12033239351a14" + "00".repeat(20) + "3a0401020304"));
        final var manifest = ClprEndpointManifest.newBuilder()
                .version(2L)
                .serviceAddress(SERVICE_ADDR)
                .build();

        final var result =
                invokeWithManifest(configProofBytes(testConfig()), manifestProofBytes(manifest), acceptingTss());

        assertThat(result.responseCode()).isEqualTo(SUCCESS);
        assertThat(result.fullResult().result().state()).isEqualTo(MessageFrame.State.COMPLETED_SUCCESS);
    }

    @Test
    @DisplayName("manifest-aware: manifest.version == 0 violates §4.8 → CLPR_VERIFIER_CONFIG_FAILED")
    void rejectsManifestVersionZero() {
        final var manifest = ClprEndpointManifest.newBuilder()
                .version(0L)
                .serviceAddress(SERVICE_ADDR)
                .build();

        final var result =
                invokeWithManifest(configProofBytes(testConfig()), manifestProofBytes(manifest), acceptingTss());

        assertThat(result.responseCode()).isEqualTo(CLPR_VERIFIER_CONFIG_FAILED);
        assertThat(result.fullResult().result().state()).isEqualTo(MessageFrame.State.REVERT);
    }

    @Test
    @DisplayName("manifest-aware: manifest.service_address != config.service_address violates §4.8 → failed")
    void rejectsManifestServiceAddressMismatch() {
        final var manifest = ClprEndpointManifest.newBuilder()
                .version(2L)
                .serviceAddress(Bytes.wrap(new byte[] {7, 7}))
                .build();

        final var result =
                invokeWithManifest(configProofBytes(testConfig()), manifestProofBytes(manifest), acceptingTss());

        assertThat(result.responseCode()).isEqualTo(CLPR_VERIFIER_CONFIG_FAILED);
    }

    @Test
    @DisplayName("manifest-aware: malformed manifest proof bytes → CLPR_VERIFIER_CONFIG_FAILED")
    void rejectsMalformedManifestProof() {
        final var result = invokeWithManifest(
                configProofBytes(testConfig()), new byte[] {(byte) 0xff, (byte) 0xff}, acceptingTss());

        assertThat(result.responseCode()).isEqualTo(CLPR_VERIFIER_CONFIG_FAILED);
    }

    @Test
    @DisplayName(
            "manifest-aware: empty manifest proof is rejected (a non-empty proof is required) → CLPR_VERIFIER_CONFIG_FAILED")
    void emptyManifestProofRejected() {
        final var result = invokeWithManifest(configProofBytes(testConfig()), new byte[0], acceptingTss());

        assertThat(result.responseCode()).isEqualTo(CLPR_VERIFIER_CONFIG_FAILED);
        assertThat(result.fullResult().result().state()).isEqualTo(MessageFrame.State.REVERT);
    }

    @Test
    @DisplayName("verifies config + manifest proofs hashed with SHA-256 while this node is configured for SHA-384")
    void verifiesProofsHashedWithADifferentDigestThanConfigured() throws ParseException {
        final var sha256Sibling = List.of(SiblingNode.newBuilder()
                .isLeft(false)
                .hash(Bytes.wrap(new byte[32]))
                .build());
        final var configProof = proofBytes(
                StateValue.newBuilder()
                        .clprServiceILedgerConfiguration(testConfig())
                        .build(),
                sha256Sibling);
        final var manifestProof = proofBytes(
                StateValue.newBuilder()
                        .clprServiceIEndpointManifest(ClprEndpointManifest.newBuilder()
                                .version(2L)
                                .serviceAddress(SERVICE_ADDR)
                                .build())
                        .build(),
                sha256Sibling);

        final var result = invokeWithManifest(
                configProof, manifestProof, tssAcceptingRootsOf(DigestType.SHA_256, configProof, manifestProof));

        assertThat(result.responseCode()).isEqualTo(SUCCESS);
    }

    @Test
    @DisplayName("falls back to the configured digest (SHA-384) when the proofs carry no hash-length signal")
    void fallsBackToConfiguredDigestWhenProofsCarryNoHashLengthSignal() throws ParseException {
        final var configProof = configProofBytes(testConfig());
        final var manifestProof = validManifestProofBytes();

        final var result = invokeWithManifest(
                configProof, manifestProof, tssAcceptingRootsOf(DigestType.SHA_384, configProof, manifestProof));

        assertThat(result.responseCode()).isEqualTo(SUCCESS);
    }

    @Test
    @DisplayName("verifies config + manifest proofs that carry the block timestamp path")
    void verifiesProofsCarryingTheTimestampPath() {
        final var configValue = StateValue.newBuilder()
                .clprServiceILedgerConfiguration(testConfig())
                .build();
        final var manifestValue = StateValue.newBuilder()
                .clprServiceIEndpointManifest(ClprEndpointManifest.newBuilder()
                        .version(2L)
                        .serviceAddress(SERVICE_ADDR)
                        .build())
                .build();
        final var roots = List.of(blockRootUnderTimestamp(configValue), blockRootUnderTimestamp(manifestValue));
        final TssVerifier acceptingOnlyBlockRoots =
                (ledgerId, signature, root) -> roots.stream().anyMatch(r -> Arrays.equals(r, root.toByteArray()));

        final var result = invokeWithManifest(
                proofBytesWithTimestampPath(configValue),
                proofBytesWithTimestampPath(manifestValue),
                acceptingOnlyBlockRoots);

        assertThat(result.responseCode()).isEqualTo(SUCCESS);
    }

    @Test
    @DisplayName("rejects a config proof whose timestamp path reaches a different root than its leaf path")
    void rejectsTimestampPathReachingADifferentRoot() {
        final var configValue = StateValue.newBuilder()
                .clprServiceILedgerConfiguration(testConfig())
                .build();
        final var leafPath = MerklePath.newBuilder()
                .stateItemLeaf(StateItem.PROTOBUF.toBytes(
                        StateItem.newBuilder().value(configValue).build()))
                .nextPathIndex(-1)
                .build();
        final var timestampPath = MerklePath.newBuilder()
                .timestampLeaf(BLOCK_TIMESTAMP)
                .nextPathIndex(-1)
                .build();

        final var result = invokeWithManifest(
                signedProofBytes(leafPath, timestampPath),
                validManifestProofBytes(),
                (ledgerId, signature, root) -> true);

        assertThat(result.responseCode()).isEqualTo(CLPR_VERIFIER_CONFIG_FAILED);
    }

    private static final Bytes BLOCK_TIMESTAMP = Timestamp.PROTOBUF.toBytes(new Timestamp(1_700_000_000L, 0));

    /** The block root of {@link #proofBytesWithTimestampPath}: the hashed timestamp joined with the hashed leaf. */
    private static byte[] blockRootUnderTimestamp(@NonNull final StateValue stateValue) {
        final var digest = DigestType.SHA_256.buildDigest();
        final var leaf = StateItem.PROTOBUF.toBytes(
                StateItem.newBuilder().value(stateValue).build());
        return HashUtils.joinHashes(
                digest,
                HashUtils.computeRawLeafHash(digest, BLOCK_TIMESTAMP),
                HashUtils.computeVirtualMapStateLeafHash(digest, leaf));
    }

    /**
     * Wraps a {@link StateValue} in a SHA-256 {@link StateProof} of the shape the node builds: the state-item path
     * ending in the hashed-timestamp sibling, then the timestamp path.
     */
    private static byte[] proofBytesWithTimestampPath(@NonNull final StateValue stateValue) {
        final var digest = DigestType.SHA_256.buildDigest();
        final var leaf = StateItem.PROTOBUF.toBytes(
                StateItem.newBuilder().value(stateValue).build());
        final var timestampPath = MerklePath.newBuilder()
                .timestampLeaf(BLOCK_TIMESTAMP)
                .siblings(SiblingNode.newBuilder()
                        .hash(Bytes.wrap(HashUtils.computeVirtualMapStateLeafHash(digest, leaf)))
                        .build())
                .nextPathIndex(-1)
                .build();
        final var leafPath = MerklePath.newBuilder()
                .stateItemLeaf(leaf)
                .siblings(SiblingNode.newBuilder()
                        .isLeft(true)
                        .hash(Bytes.wrap(HashUtils.computeRawLeafHash(digest, BLOCK_TIMESTAMP)))
                        .build())
                .nextPathIndex(-1)
                .build();
        return signedProofBytes(leafPath, timestampPath);
    }

    /** A {@link TssVerifier} that accepts only the block roots of the given proofs computed with {@code digest}. */
    private static TssVerifier tssAcceptingRootsOf(@NonNull final DigestType digest, @NonNull final byte[]... proofs)
            throws ParseException {
        final var roots = new ArrayList<byte[]>();
        for (final var proof : proofs) {
            roots.add(StateProofVerifier.computeBlockRootHash(
                    StateProof.PROTOBUF.parse(Bytes.wrap(proof)), digest.buildDigest()));
        }
        return (ledgerId, signature, root) -> roots.stream().anyMatch(r -> Arrays.equals(r, root.toByteArray()));
    }

    @NonNull
    private Call.PricedResult invokeWithManifest(
            @NonNull final byte[] configProof, @NonNull final byte[] manifestProof, @NonNull final TssVerifier tss) {
        final var subject =
                new VerifyConfigCall(mockEnhancement(), gasCalculator, configProof, new byte[32], manifestProof, tss);
        return subject.execute(frame);
    }

    private static TssVerifier acceptingTss() {
        final var verifier = mock(TssVerifier.class);
        given(verifier.verifyTss(any(), any(), any())).willReturn(true);
        return verifier;
    }

    private static ClprLedgerConfiguration testConfig() {
        return ClprLedgerConfiguration.newBuilder()
                .chainId("295")
                .serviceAddress(SERVICE_ADDR)
                .initialTrustAnchor(TRUST_ANCHOR)
                .build();
    }

    private static byte[] configProofBytes(@NonNull final ClprLedgerConfiguration config) {
        return proofBytes(
                StateValue.newBuilder().clprServiceILedgerConfiguration(config).build());
    }

    private static byte[] validManifestProofBytes() {
        return manifestProofBytes(ClprEndpointManifest.newBuilder()
                .version(2L)
                .serviceAddress(SERVICE_ADDR)
                .build());
    }

    private static byte[] manifestProofBytes(@NonNull final ClprEndpointManifest manifest) {
        return proofBytes(
                StateValue.newBuilder().clprServiceIEndpointManifest(manifest).build());
    }

    /**
     * Wraps a {@link StateValue} in a single-leaf {@link StateProof} that {@code computeBlockRootHash}
     * accepts: one {@code state_item_leaf} path with {@code nextPathIndex = -1}, plus a signed block
     * proof carrying a non-empty (unchecked — the TssVerifier is stubbed) block signature.
     */
    private static byte[] proofBytes(@NonNull final StateValue stateValue) {
        return proofBytes(stateValue, List.of());
    }

    private static byte[] proofBytes(@NonNull final StateValue stateValue, @NonNull final List<SiblingNode> siblings) {
        final var leaf = StateItem.PROTOBUF.toBytes(
                StateItem.newBuilder().value(stateValue).build());
        final var path = MerklePath.newBuilder()
                .stateItemLeaf(leaf)
                .siblings(siblings)
                .nextPathIndex(-1)
                .build();
        return signedProofBytes(path);
    }

    private static byte[] signedProofBytes(@NonNull final MerklePath... paths) {
        final var proof = StateProof.newBuilder()
                .paths(paths)
                .signedBlockProof(TssSignedBlockProof.newBuilder()
                        .blockSignature(Bytes.wrap(new byte[] {9, 9, 9, 9}))
                        .build())
                .build();
        return StateProof.PROTOBUF.toBytes(proof).toByteArray();
    }
}
