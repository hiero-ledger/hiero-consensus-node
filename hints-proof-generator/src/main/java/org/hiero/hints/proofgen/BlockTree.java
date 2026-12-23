// SPDX-License-Identifier: Apache-2.0
package org.hiero.hints.proofgen;

import com.hedera.hapi.block.stream.MerklePath;
import com.hedera.hapi.block.stream.SiblingNode;
import com.hedera.hapi.block.stream.StateProof;
import com.hedera.hapi.block.stream.TssSignedBlockProof;
import com.hedera.hapi.node.base.Timestamp;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import org.hiero.base.crypto.DigestType;

/**
 * Builds synthetic blocks with the Merkle layout of the consensus node, builds state proofs over them, and
 * recomputes the block root from a proof.
 *
 * <p>A block root is {@code join(leafHash(timestamp), R)}, where {@code R} is the root of a perfect tree over
 * {@value #SLOT_COUNT} subtree roots. The first 7 subtrees have contents: the proven ones, and random hashes for
 * the others. The other subtrees are empty.
 */
final class BlockTree {
    static final int SLOT_COUNT = 16;
    static final int ASSIGNED_SLOT_COUNT = 8;
    static final int PREVIOUS_BLOCK_SLOT = 0;
    static final int STATE_ROOT_SLOT = 2;

    private static final byte LEAF_PREFIX = 0x00;
    private static final byte SINGLE_CHILD_PREFIX = 0x01;
    private static final byte TWO_CHILDREN_PREFIX = 0x02;

    private static final int MAX_CHILDREN = 2;

    /** The {@code next_path_index} of the path that ends at the block root. */
    private static final int FINAL_PATH = -1;

    private static final SecureRandom RANDOM = new SecureRandom();

    private final DigestType digestType;

    /**
     * A synthetic block.
     *
     * @param timestamp the block timestamp
     * @param slots the {@value #SLOT_COUNT} subtree roots
     * @param rootHash the block root
     */
    record Block(Timestamp timestamp, byte[][] slots, byte[] rootHash) {}

    /**
     * A state item in a synthetic state tree.
     *
     * @param leaf the bytes of the state item
     * @param stateSiblings the siblings from the leaf up to the state root
     * @param stateRoot the state root
     */
    record StateItem(byte[] leaf, List<SiblingNode> stateSiblings, byte[] stateRoot) {}

    /**
     * @param digestType the hash of the block tree
     */
    BlockTree(final DigestType digestType) {
        this.digestType = digestType;
    }

    MessageDigest digest() {
        return digestType.buildDigest();
    }

    byte[] leafHash(final byte[] data) {
        final MessageDigest digest = digest();
        digest.update(LEAF_PREFIX);
        return digest.digest(data);
    }

    byte[] join(final byte[] left, final byte[] right) {
        final MessageDigest digest = digest();
        digest.update(TWO_CHILDREN_PREFIX);
        digest.update(left);
        return digest.digest(right);
    }

    byte[] singleChild(final byte[] child) {
        final MessageDigest digest = digest();
        digest.update(SINGLE_CHILD_PREFIX);
        return digest.digest(child);
    }

    byte[] randomHash() {
        final byte[] bytes = new byte[digestType.digestLength()];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    static Timestamp timestamp(final long seconds, final int nanos) {
        return Timestamp.newBuilder().seconds(seconds).nanos(nanos).build();
    }

    /**
     * @param timestamp the block timestamp
     * @param previousRoot the root of the previous block
     * @param stateRoot the state root at the start of the block
     * @return a block with those two subtree roots and random contents in the other assigned slots
     */
    Block block(final Timestamp timestamp, final byte[] previousRoot, final byte[] stateRoot) {
        final byte[][] slots = new byte[SLOT_COUNT][];
        for (int i = 0; i < SLOT_COUNT; i++) {
            slots[i] = i < ASSIGNED_SLOT_COUNT ? randomHash() : emptySubtree();
        }
        slots[PREVIOUS_BLOCK_SLOT] = previousRoot;
        slots[STATE_ROOT_SLOT] = stateRoot;
        slots[ASSIGNED_SLOT_COUNT - 1] = emptySubtree();
        return new Block(timestamp, slots, join(timestampLeafHash(timestamp), subtreesRoot(slots)));
    }

    /**
     * @param stateItemBytes the bytes of the state item
     * @param depth the number of levels between the leaf and the state root
     * @return the item at a random position in a state tree of random siblings
     */
    StateItem stateItem(final byte[] stateItemBytes, final int depth) {
        final List<SiblingNode> siblings = new ArrayList<>();
        byte[] hash = leafHash(stateItemBytes);
        for (int i = 0; i < depth; i++) {
            final boolean isLeft = RANDOM.nextBoolean();
            final byte[] other = randomHash();
            siblings.add(sibling(isLeft, other));
            hash = isLeft ? join(other, hash) : join(hash, other);
        }
        return new StateItem(stateItemBytes, siblings, hash);
    }

    /**
     * @param item a state item whose state root is in {@code block}
     * @param block the signed block
     * @param tssSignature the signature on the root of {@code block}
     * @return a one-path proof: state leaf, state siblings, block siblings, then the timestamp as a left sibling
     */
    StateProof directStateProof(final StateItem item, final Block block, final byte[] tssSignature) {
        final List<SiblingNode> siblings = new ArrayList<>(item.stateSiblings());
        siblings.addAll(branchSiblings(block.slots(), STATE_ROOT_SLOT));
        siblings.add(sibling(true, timestampLeafHash(block.timestamp())));
        final MerklePath path = MerklePath.newBuilder()
                .stateItemLeaf(Bytes.wrap(item.leaf()))
                .siblings(siblings)
                .nextPathIndex(FINAL_PATH)
                .build();
        return StateProof.newBuilder()
                .paths(path)
                .signedBlockProof(signed(tssSignature))
                .build();
    }

    /**
     * @param chain consecutive blocks. The first is the proven block and the last is the signed block.
     * @param tssSignature the signature on the root of the last block
     * @return a three-path proof of the root of the first block: the timestamp of the signed block, the path from
     *     the proven root through each later block, and the root path that joins the two
     */
    StateProof indirectBlockProof(final List<Block> chain, final byte[] tssSignature) {
        final Block signedBlock = chain.getLast();
        final List<SiblingNode> siblings = new ArrayList<>();
        for (int i = 1; i < chain.size(); i++) {
            final Block block = chain.get(i);
            siblings.addAll(branchSiblings(block.slots(), PREVIOUS_BLOCK_SLOT));
            if (block != signedBlock) {
                siblings.add(sibling(true, timestampLeafHash(block.timestamp())));
            }
        }
        final int rootPathIndex = 2;
        final MerklePath timestampPath = MerklePath.newBuilder()
                .timestampLeaf(Timestamp.PROTOBUF.toBytes(signedBlock.timestamp()))
                .nextPathIndex(rootPathIndex)
                .build();
        final MerklePath blockPath = MerklePath.newBuilder()
                .hash(Bytes.wrap(chain.getFirst().rootHash()))
                .siblings(siblings)
                .nextPathIndex(rootPathIndex)
                .build();
        final MerklePath rootPath =
                MerklePath.newBuilder().nextPathIndex(FINAL_PATH).build();
        return StateProof.newBuilder()
                .paths(timestampPath, blockPath, rootPath)
                .signedBlockProof(signed(tssSignature))
                .build();
    }

    /**
     * Recomputes the block root from the paths of a proof. Unlike {@code StateProofVerifier}, this method also
     * accepts {@code timestamp_leaf} paths, which an indirect proof has.
     *
     * @param proof the proof
     * @return the block root
     * @throws IllegalStateException if the paths do not reduce to one root
     */
    byte[] computeRoot(final StateProof proof) {
        record Pending(byte[] hash, int parent) {}

        final List<MerklePath> paths = proof.paths();
        final Deque<Pending> stack = new ArrayDeque<>();
        for (int i = 0; i < paths.size(); i++) {
            final MerklePath path = paths.get(i);
            byte[] hash;
            if (path.hasHash()) {
                hash = path.hashOrThrow().toByteArray();
                requireDigestLength(hash, i);
            } else if (path.hasStateItemLeaf()) {
                hash = leafHash(path.stateItemLeafOrThrow().toByteArray());
            } else if (path.hasTimestampLeaf()) {
                hash = leafHash(path.timestampLeafOrThrow().toByteArray());
            } else if (path.hasBlockItemLeaf()) {
                hash = leafHash(path.blockItemLeafOrThrow().toByteArray());
            } else {
                final List<byte[]> children = new ArrayList<>();
                while (!stack.isEmpty() && stack.peek().parent() == i) {
                    if (children.size() == MAX_CHILDREN) {
                        throw new IllegalStateException("Path " + i + " has more than " + MAX_CHILDREN + " children");
                    }
                    children.addFirst(stack.pop().hash());
                }
                hash = switch (children.size()) {
                    case 1 -> singleChild(children.getFirst());
                    case 2 -> join(children.get(0), children.get(1));
                    default -> throw new IllegalStateException("Path " + i + " has no leaf, no hash and no children");
                };
            }
            for (final SiblingNode sibling : path.siblings()) {
                final byte[] other = sibling.hash().toByteArray();
                if (other.length == 0) {
                    // An empty sibling marks a level with one child.
                    hash = singleChild(hash);
                } else {
                    requireDigestLength(other, i);
                    hash = sibling.isLeft() ? join(other, hash) : join(hash, other);
                }
            }
            stack.push(new Pending(hash, path.nextPathIndex()));
        }
        if (stack.size() != 1 || stack.peek().parent() != FINAL_PATH) {
            throw new IllegalStateException("Proof paths do not reduce to a single root");
        }
        return stack.pop().hash();
    }

    private void requireDigestLength(final byte[] hash, final int pathIndex) {
        if (hash.length != digestType.digestLength()) {
            throw new IllegalStateException("Path " + pathIndex + " has a hash of " + hash.length + " bytes, but the "
                    + digestType.algorithmName() + " digest has " + digestType.digestLength() + ". Check --digest.");
        }
    }

    private byte[] emptySubtree() {
        return leafHash(new byte[0]);
    }

    private byte[] timestampLeafHash(final Timestamp timestamp) {
        return leafHash(Timestamp.PROTOBUF.toBytes(timestamp).toByteArray());
    }

    private byte[] subtreesRoot(final byte[][] slots) {
        byte[][] level = slots;
        while (level.length > 1) {
            level = parents(level);
        }
        return level[0];
    }

    /** The siblings from one slot up to the root of the subtrees, lowest level first. */
    private List<SiblingNode> branchSiblings(final byte[][] slots, final int slot) {
        final List<SiblingNode> siblings = new ArrayList<>();
        byte[][] level = slots;
        for (int index = slot; level.length > 1; index /= 2) {
            final int siblingIndex = index ^ 1;
            siblings.add(sibling(siblingIndex < index, level[siblingIndex]));
            level = parents(level);
        }
        return siblings;
    }

    private byte[][] parents(final byte[][] level) {
        final byte[][] next = new byte[level.length / 2][];
        for (int i = 0; i < next.length; i++) {
            next[i] = join(level[2 * i], level[2 * i + 1]);
        }
        return next;
    }

    private static SiblingNode sibling(final boolean isLeft, final byte[] hash) {
        return SiblingNode.newBuilder().isLeft(isLeft).hash(Bytes.wrap(hash)).build();
    }

    private static TssSignedBlockProof signed(final byte[] tssSignature) {
        return TssSignedBlockProof.newBuilder()
                .blockSignature(Bytes.wrap(tssSignature))
                .build();
    }
}
