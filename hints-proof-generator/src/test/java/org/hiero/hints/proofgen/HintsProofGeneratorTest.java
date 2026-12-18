// SPDX-License-Identifier: Apache-2.0
package org.hiero.hints.proofgen;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hedera.hapi.block.stream.MerklePath;
import com.hedera.hapi.block.stream.SiblingNode;
import com.hedera.hapi.block.stream.StateProof;
import com.hedera.node.app.hapi.utils.blocks.StateProofVerifier;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import java.io.IOException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.hiero.base.crypto.DigestType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class HintsProofGeneratorTest {
    private static final long[] NODE_IDS = {0, 1, 2, 3};
    private static final long[] EQUAL_WEIGHTS = {100, 100, 100, 100};
    private static final long BLOCK_SECONDS = 1_700_000_000L;
    private static final byte[] MESSAGE = {(byte) 0xde, (byte) 0xad, (byte) 0xbe, (byte) 0xef};

    private static final String FP_PADDING = "00".repeat(16);
    private static final String G1_GENERATOR_X =
            "17f1d3a73197d7942695638c4fa9ac0fc3688c4f9774b905a14e3a3f171bac586c55e83ff97a1aeffb3af00adb22c6bb";
    private static final String G2_GENERATOR_X_C0 =
            "024aa2b2f08f0a91260805272dc51051c6e47ad4fa403b02b4510b647ae3d1770bac0326a805bbefd48056c8c121bdb8";

    private static final Roster ROSTER = Hints.genesis(NODE_IDS, EQUAL_WEIGHTS);

    @Test
    void sameInputsGiveSameVerificationKey() {
        final Roster again = Hints.genesis(NODE_IDS, EQUAL_WEIGHTS);

        assertThat(again.hintsVerificationKey()).isEqualTo(ROSTER.hintsVerificationKey());
        assertThat(ROSTER.hintsVerificationKey()).hasSize(Hints.VERIFICATION_KEY_LENGTH);
    }

    @Test
    void differentWeightsGiveDifferentVerificationKey() {
        final Roster weighted = Hints.genesis(NODE_IDS, new long[] {10, 20, 30, 40});

        assertThat(weighted.hintsVerificationKey()).isNotEqualTo(ROSTER.hintsVerificationKey());
    }

    @Test
    void signatureOfAllNodesIsValid() {
        final Hints.Signature signature = Hints.sign(ROSTER, MESSAGE, null);

        assertThat(signature.composite()).hasSize(Hints.SIGNATURE_LENGTH);
        assertThat(Hints.verify(ROSTER.hintsVerificationKey(), signature.composite(), MESSAGE))
                .isTrue();
    }

    @Test
    void signatureOfMoreThanHalfOfWeightIsValid() {
        final Hints.Signature signature = Hints.sign(ROSTER, MESSAGE, new int[] {0, 1, 2});

        assertThat(Hints.verify(ROSTER.hintsVerificationKey(), signature.composite(), MESSAGE))
                .isTrue();
    }

    @Test
    void signatureOfExactlyHalfOfWeightIsNotValid() {
        final Hints.Signature signature = Hints.sign(ROSTER, MESSAGE, new int[] {0, 1});

        assertThat(Hints.verify(ROSTER.hintsVerificationKey(), signature.composite(), MESSAGE))
                .isFalse();
    }

    @Test
    void signatureIsNotValidForAnotherMessage() {
        final Hints.Signature signature = Hints.sign(ROSTER, MESSAGE, null);

        assertThat(Hints.verify(ROSTER.hintsVerificationKey(), signature.composite(), new byte[] {1}))
                .isFalse();
    }

    @Test
    void signatureIsNotValidForKeyOfRotatedRoster() {
        final Roster rotated = Hints.rotate(ROSTER, new long[] {0, 1, 2, 3, 4}, new long[] {100, 100, 100, 100, 100});
        final Hints.Signature signature = Hints.sign(ROSTER, MESSAGE, null);

        assertThat(rotated.generation()).isEqualTo(1);
        assertThat(Hints.verify(rotated.hintsVerificationKey(), signature.composite(), MESSAGE))
                .isFalse();
    }

    @Test
    void versionOfLibraryIsFound() {
        assertThat(Hints.moduleVersion(String.class)).isNotEqualTo("unknown");
        assertThat(Hints.cryptoVersion()).isNotEqualTo("unknown");
    }

    @Test
    void rosterWithMoreThan63NodesIsRefused() {
        assertThatThrownBy(() -> Hints.hintsDomainFor(Integer.MAX_VALUE)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Hints.hintsDomainFor(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Hints.hintsDomainFor(64)).isInstanceOf(IllegalArgumentException.class);
        assertThat(Hints.hintsDomainFor(63)).isEqualTo(64);
        assertThat(Hints.hintsDomainFor(4)).isEqualTo(8);
    }

    @Test
    void rosterFileRoundTrips(@TempDir final Path dir) throws IOException {
        ROSTER.save(dir);
        final Roster loaded = Roster.load(dir);

        assertThat(loaded.cryptoVersion()).isEqualTo(ROSTER.cryptoVersion());
        assertThat(loaded.generation()).isEqualTo(ROSTER.generation());
        assertThat(loaded.nodeIds()).isEqualTo(ROSTER.nodeIds());
        assertThat(loaded.weights()).isEqualTo(ROSTER.weights());
        assertThat(loaded.hintsN()).isEqualTo(ROSTER.hintsN());
        assertThat(loaded.crs()).isEqualTo(ROSTER.crs());
        assertThat(loaded.hintsVerificationKey()).isEqualTo(ROSTER.hintsVerificationKey());
        assertThat(loaded.hintsAggregationKey()).isEqualTo(ROSTER.hintsAggregationKey());
    }

    @Test
    void signatureWithExtraByteIsNotValid() {
        final byte[] composite = Hints.sign(ROSTER, MESSAGE, null).composite();
        final byte[] longer = Arrays.copyOf(composite, Hints.SIGNATURE_LENGTH + 1);

        assertThat(Hints.verify(ROSTER.hintsVerificationKey(), longer, MESSAGE)).isFalse();
    }

    @Test
    void signatureWithWrongLengthIsNotValid() {
        assertThat(Hints.verify(ROSTER.hintsVerificationKey(), new byte[Hints.SIGNATURE_LENGTH - 1], MESSAGE))
                .isFalse();
    }

    @Test
    void signatureWithKeyPrefixOfAnotherRosterIsNotValid() {
        final Roster other = Hints.genesis(NODE_IDS, new long[] {10, 20, 30, 40});
        final Hints.Signature signature = Hints.sign(ROSTER, MESSAGE, null);
        final byte[] swapped = signature.composite().clone();
        System.arraycopy(other.hintsVerificationKey(), 0, swapped, 0, Hints.VERIFICATION_KEY_LENGTH);

        assertThat(Hints.verify(ROSTER.hintsVerificationKey(), swapped, MESSAGE))
                .isFalse();
    }

    @Test
    void verificationKeyOfWrongLengthIsRefused() {
        final Hints.Signature signature = Hints.sign(ROSTER, MESSAGE, null);

        assertThatThrownBy(() -> Hints.verify(new byte[1], signature.composite(), MESSAGE))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("1096 bytes");
    }

    @Test
    void pointAtInfinityIsAllZeros() {
        final byte[] g1 = new byte[96];
        final byte[] g2 = new byte[192];
        g1[0] = 0x40;
        g2[0] = 0x40;

        assertThat(Eip2537.g1(g1)).isEqualTo(new byte[128]);
        assertThat(Eip2537.g2(g2)).isEqualTo(new byte[256]);
    }

    @Test
    void evmExportRefusesKeyWithExtraBytes() {
        final Hints.Signature signature = Hints.sign(ROSTER, MESSAGE, null);
        final byte[] longKey = Arrays.copyOf(signature.hintsVerificationKey(), Hints.VERIFICATION_KEY_LENGTH + 1);

        assertThatThrownBy(() -> Eip2537.export(MESSAGE, longKey, signature.hintsSignature()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("reads 1096 bytes, but the input has 1097 bytes");
    }

    @Test
    void evmExportHasPointsInEip2537Lengths() {
        final Hints.Signature signature = Hints.sign(ROSTER, MESSAGE, null);

        final var evm = Eip2537.export(MESSAGE, signature.hintsVerificationKey(), signature.hintsSignature());

        final var vk = (Map<?, ?>) evm.get("vk");
        final var sig = (Map<?, ?>) evm.get("sig");
        assertThat(vk.get("n")).isEqualTo(8L);
        assertThat((String) vk.get("g0")).hasSize(2 + 2 * 128);
        assertThat((String) vk.get("h0")).hasSize(2 + 2 * 256);
        assertThat((String) sig.get("aggSig")).hasSize(2 + 2 * 256);
        assertThat((String) sig.get("aggWeight")).hasSize(2 + 2 * 32).endsWith("0190");
        assertThat((String) vk.get("totalWeight")).hasSize(2 + 2 * 32).endsWith("0190");
        assertThat(evm.get("message")).isEqualTo("0xdeadbeef");
        assertThat(evm.get("thresholdNumerator")).isEqualTo(1);
        assertThat(evm.get("thresholdDenominator")).isEqualTo(2);
        assertThat(evm.get("hashToG2Dst")).isEqualTo("BLS_SIG_BLS12381G2_XMD:SHA-256_SSWU_RO_POP_");
        // The first two points of the key are the generators of G1 and G2.
        assertThat((String) vk.get("g0")).startsWith("0x" + FP_PADDING + G1_GENERATOR_X);
        assertThat((String) vk.get("h0")).startsWith("0x" + FP_PADDING + G2_GENERATOR_X_C0);
    }

    @ParameterizedTest
    @EnumSource(
            value = DigestType.class,
            names = {"SHA_256", "SHA_384"})
    void directStateProofReducesToBlockRoot(final DigestType digestType) {
        final BlockTree tree = new BlockTree(digestType);
        final BlockTree.StateItem item = tree.stateItem(new byte[] {0x0a, 0x0b}, 6);
        final BlockTree.Block block =
                tree.block(BlockTree.timestamp(BLOCK_SECONDS, 0), tree.randomHash(), item.stateRoot());

        final StateProof proof = tree.directStateProof(item, block, new byte[Hints.SIGNATURE_LENGTH]);

        assertThat(tree.computeRoot(proof)).isEqualTo(block.rootHash());
        assertThat(StateProofVerifier.computeBlockRootHash(proof, tree.digest()))
                .isEqualTo(block.rootHash());
    }

    @ParameterizedTest
    @EnumSource(
            value = DigestType.class,
            names = {"SHA_256", "SHA_384"})
    void indirectBlockProofReducesToSignedBlockRoot(final DigestType digestType) {
        final BlockTree tree = new BlockTree(digestType);
        final List<BlockTree.Block> chain = new ArrayList<>();
        byte[] previous = tree.randomHash();
        for (int i = 0; i < 4; i++) {
            final BlockTree.Block block =
                    tree.block(BlockTree.timestamp(BLOCK_SECONDS + 2L * i, 0), previous, tree.randomHash());
            chain.add(block);
            previous = block.rootHash();
        }

        final StateProof proof = tree.indirectBlockProof(chain, new byte[Hints.SIGNATURE_LENGTH]);

        assertThat(proof.paths()).hasSize(3);
        assertThat(tree.computeRoot(proof)).isEqualTo(chain.getLast().rootHash());
    }

    @Test
    void proofWithHashOfWrongLengthIsRefused() {
        final BlockTree sha256 = new BlockTree(DigestType.SHA_256);
        final BlockTree sha384 = new BlockTree(DigestType.SHA_384);
        final BlockTree.StateItem item = sha256.stateItem(new byte[] {0x0a, 0x0b}, 6);
        final BlockTree.Block block =
                sha256.block(BlockTree.timestamp(BLOCK_SECONDS, 0), sha256.randomHash(), item.stateRoot());
        final StateProof proof = sha256.directStateProof(item, block, new byte[Hints.SIGNATURE_LENGTH]);

        assertThatThrownBy(() -> sha384.computeRoot(proof))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("has a hash of 32 bytes");
    }

    @Test
    void hashesUseThePrefixesOfTheBlockTree() throws NoSuchAlgorithmException {
        final BlockTree tree = new BlockTree(DigestType.SHA_256);
        final byte[] left = {1, 2, 3};
        final byte[] right = {4, 5};

        assertThat(tree.leafHash(left)).isEqualTo(sha256(new byte[] {0x00, 1, 2, 3}));
        assertThat(tree.singleChild(left)).isEqualTo(sha256(new byte[] {0x01, 1, 2, 3}));
        assertThat(tree.join(left, right)).isEqualTo(sha256(new byte[] {0x02, 1, 2, 3, 4, 5}));
    }

    private static byte[] sha256(final byte[] bytes) throws NoSuchAlgorithmException {
        return MessageDigest.getInstance("SHA-256").digest(bytes);
    }

    @Test
    void rootPathWithOneChildUsesSingleChildHash() {
        final BlockTree tree = new BlockTree(DigestType.SHA_256);
        final byte[] leaf = {1, 2, 3};
        final MerklePath root = MerklePath.newBuilder().nextPathIndex(-1).build();

        assertThat(tree.computeRoot(proofOf(blockItemLeaf(leaf, 1), root)))
                .isEqualTo(tree.singleChild(tree.leafHash(leaf)));
    }

    @Test
    void emptySiblingUsesSingleChildHash() {
        final BlockTree tree = new BlockTree(DigestType.SHA_256);
        final byte[] leaf = {1, 2, 3};
        final byte[] other = tree.randomHash();
        final MerklePath path = MerklePath.newBuilder()
                .blockItemLeaf(Bytes.wrap(leaf))
                .siblings(
                        SiblingNode.newBuilder().isLeft(true).hash(Bytes.EMPTY).build(),
                        SiblingNode.newBuilder()
                                .isLeft(true)
                                .hash(Bytes.wrap(other))
                                .build())
                .nextPathIndex(-1)
                .build();

        assertThat(tree.computeRoot(proofOf(path))).isEqualTo(tree.join(other, tree.singleChild(tree.leafHash(leaf))));
    }

    @Test
    void malformedPathsAreRefused() {
        final BlockTree tree = new BlockTree(DigestType.SHA_256);
        final byte[] leaf = {1, 2, 3};
        final MerklePath root = MerklePath.newBuilder().nextPathIndex(-1).build();
        final StateProof threeChildren =
                proofOf(blockItemLeaf(leaf, 3), blockItemLeaf(leaf, 3), blockItemLeaf(leaf, 3), root);

        assertThatThrownBy(() -> tree.computeRoot(threeChildren)).hasMessageContaining("more than 2 children");
        assertThatThrownBy(() -> tree.computeRoot(proofOf(root)))
                .hasMessageContaining("no leaf, no hash and no children");
        assertThatThrownBy(() -> tree.computeRoot(proofOf(blockItemLeaf(leaf, -1), blockItemLeaf(leaf, -1))))
                .hasMessageContaining("do not reduce to a single root");
        assertThatThrownBy(() -> tree.computeRoot(proofOf(blockItemLeaf(leaf, 1))))
                .hasMessageContaining("do not reduce to a single root");
        assertThatThrownBy(() -> tree.computeRoot(StateProof.newBuilder().build()))
                .hasMessageContaining("do not reduce to a single root");
    }

    private static MerklePath blockItemLeaf(final byte[] leaf, final int nextPathIndex) {
        return MerklePath.newBuilder()
                .blockItemLeaf(Bytes.wrap(leaf))
                .nextPathIndex(nextPathIndex)
                .build();
    }

    private static StateProof proofOf(final MerklePath... paths) {
        return StateProof.newBuilder().paths(paths).build();
    }

    @Test
    void proofWithChangedLeafDoesNotReduceToBlockRoot() {
        final BlockTree tree = new BlockTree(DigestType.SHA_256);
        final BlockTree.StateItem item = tree.stateItem(new byte[] {0x0a, 0x0b}, 6);
        final BlockTree.Block block =
                tree.block(BlockTree.timestamp(BLOCK_SECONDS, 0), tree.randomHash(), item.stateRoot());
        final BlockTree.StateItem other =
                new BlockTree.StateItem(new byte[] {0x0c}, item.stateSiblings(), item.stateRoot());

        final StateProof proof = tree.directStateProof(other, block, new byte[Hints.SIGNATURE_LENGTH]);

        assertThat(tree.computeRoot(proof)).isNotEqualTo(block.rootHash());
    }
}
