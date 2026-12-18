// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.hapi.utils.blocks;

import static java.util.Objects.requireNonNull;

import com.hedera.hapi.block.stream.MerklePath;
import com.hedera.hapi.block.stream.SiblingNode;
import com.hedera.hapi.block.stream.StateProof;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hiero.base.crypto.DigestType;

/**
 * Utility class for validating {@link StateProof} messages.
 *
 * <p>Provides Merkle-path reconstruction helpers — {@link #computeBlockRootHash(StateProof, MessageDigest)},
 * {@link #computeBlockRootHashFromPath(MerklePath, MessageDigest)}, and
 * {@link #verifyPath(MerklePath, byte[], MessageDigest)} — that callers combine with a {@link TssVerifier}
 * (e.g. {@link NativeTssVerifier}) to perform the BLS aggregate signature check against the peer ledger's
 * verification key.
 *
 * <p>{@link #verifyPath(MerklePath, byte[], MessageDigest)} performs Merkle reconstruction only. It accepts
 * the leaf types CLPR produces: {@code stateItemLeaf} paths, and the {@code timestampLeaf} path that carries
 * the block's consensus timestamp.
 */
public final class StateProofVerifier {

    private static final Logger log = LogManager.getLogger(StateProofVerifier.class);

    /**
     * Private constructor to prevent instantiation of this utility class.
     */
    private StateProofVerifier() {
        throw new UnsupportedOperationException("Utility class - do not instantiate");
    }

    /**
     * Infers the digest the proof was built with by reading the byte-length of the first explicit hash it
     * carries (an explicit base hash or a non-empty sibling hash). A cross-ledger proof is built with the
     * proving ledger's own genesis-pinned digest, which is independent of the verifying node's configured
     * digest; the bundle carries no explicit algorithm field, so the hash length (32 → SHA-256, 48 → SHA-384)
     * is the authoritative signal. Callers verify with the inferred digest in preference to their own
     * configuration, falling back to configuration only when the proof carries no usable length signal.
     *
     * @param stateProof the state proof to infer the digest of
     * @return the inferred digest type, or {@code null} when the proof carries no explicit hash of a
     *         recognized length (32 or 48 bytes) to read a digest from
     * @throws NullPointerException if {@code stateProof} is null
     */
    @Nullable
    public static DigestType inferDigestType(@NonNull final StateProof stateProof) {
        requireNonNull(stateProof, "stateProof must not be null");
        for (final var path : stateProof.paths()) {
            // hash() lives in the content oneof and is null unless it is the set member.
            if (path.hasHash() && path.hash().length() > 0) {
                final var fromBase = digestTypeForLength((int) path.hash().length());
                if (fromBase != null) {
                    return fromBase;
                }
            }
            for (final var sibling : path.siblings()) {
                final var siblingHash = sibling.hash();
                if (siblingHash != null && siblingHash.length() > 0) {
                    final var fromSibling = digestTypeForLength((int) siblingHash.length());
                    if (fromSibling != null) {
                        return fromSibling;
                    }
                }
            }
        }
        return null;
    }

    @Nullable
    private static DigestType digestTypeForLength(final int length) {
        if (length == DigestType.SHA_256.digestLength()) {
            return DigestType.SHA_256;
        }
        if (length == DigestType.SHA_384.digestLength()) {
            return DigestType.SHA_384;
        }
        return null;
    }

    /**
     * Computes the block root hash from the proof's Merkle paths without performing any
     * signature check. Used by callers (e.g. CLPR system-contract verifiers) that need the
     * hash to hand off to an external TSS verifier.
     *
     * <p>The paths form either one connected proof tree, or several independent trees that each end with
     * {@code nextPathIndex = -1} and reach the same root — the shape of a CLPR singleton proof, whose
     * {@code timestampLeaf} path and state-item path each climb to the block root on their own.
     *
     * @param stateProof the state proof to compute the root hash of
     * @param digest the digest instance to hash with
     * @return the computed block root hash
     * @throws NullPointerException  if {@code stateProof} or {@code digest} is null
     * @throws IllegalStateException if the paths are structurally invalid, or independent trees reach
     *                               different roots
     */
    @NonNull
    public static byte[] computeBlockRootHash(
            @NonNull final StateProof stateProof, @NonNull final MessageDigest digest) {
        requireNonNull(stateProof, "stateProof must not be null");
        requireNonNull(digest, "digest must not be null");
        final var rootHash = computeRootHash(stateProof.paths(), digest);
        log.info(
                "StateProofVerifier.computeBlockRootHash PASS paths={} rootHash={}",
                stateProof.paths().size(),
                shortHex(rootHash));
        return rootHash;
    }

    /**
     * Computes the block root hash from a single self-contained leaf-to-block-root
     * {@link MerklePath} — the form used by CLPR bundle paths, where each path independently
     * authenticates to the block root and has {@code nextPathIndex = -1}.
     *
     * <p>Unlike {@link #computeBlockRootHash(StateProof, MessageDigest)} (which reconstructs the whole
     * proof), this works on one independent path; callers should subsequently verify the
     * remaining bundle paths against the returned hash via
     * {@link #verifyPath(MerklePath, byte[], MessageDigest)}.
     *
     * @param path the merkle path to compute the block root hash from
     * @param digest the digest instance to hash with
     * @return the computed block root hash
     * @throws NullPointerException  if {@code path} or {@code digest} is null
     * @throws IllegalStateException if the path has no leaf or explicit hash
     */
    @NonNull
    public static byte[] computeBlockRootHashFromPath(
            @NonNull final MerklePath path, @NonNull final MessageDigest digest) {
        requireNonNull(path, "path must not be null");
        requireNonNull(digest, "digest must not be null");
        if (!hasBaseHash(path)) {
            throw new IllegalStateException("MerklePath has no leaf or explicit hash");
        }
        final var rootHash = computeBasePathHash(path, digest);
        log.debug(
                "StateProofVerifier.computeBlockRootHashFromPath PASS siblings={} nextPathIndex={} rootHash={}",
                path.siblings().size(),
                path.nextPathIndex(),
                shortHex(rootHash));
        return rootHash;
    }

    /**
     * Verifies a single independent {@link MerklePath} against an expected block-root hash.
     *
     * <p>Use this for CLPR bundle paths, which are each fully self-contained leaf-to-block-root
     * paths with {@code nextPathIndex = -1}, when the caller chooses which paths to verify.
     *
     * <p>A {@code stateItemLeaf} is hashed via {@link HashUtils#computeVirtualMapStateLeafHash} and a
     * {@code timestampLeaf} via {@link HashUtils#computeRawLeafHash}; both use the {@code 0x00} leaf prefix.
     *
     * @param path the merkle path to verify (must have a leaf or explicit hash)
     * @param expectedBlockRootHash the expected block root hash to compare against
     * @param digest the digest instance to hash with
     * @return {@code true} if the path correctly authenticates to {@code expectedBlockRootHash}
     */
    public static boolean verifyPath(
            @NonNull final MerklePath path,
            @NonNull final byte[] expectedBlockRootHash,
            @NonNull final MessageDigest digest) {
        requireNonNull(path, "path must not be null");
        requireNonNull(expectedBlockRootHash, "expectedBlockRootHash must not be null");
        requireNonNull(digest, "digest must not be null");
        if (!hasBaseHash(path)) {
            log.debug("verifyPath: path has no base hash (no leaf and no explicit hash)");
            return false;
        }
        final byte[] computed;
        try {
            computed = computeBasePathHash(path, digest);
        } catch (final IllegalStateException e) {
            // Defensive: hasBaseHash admits a leaf type that computeLeafHash does not support
            // (blockItemLeaf), which would otherwise propagate as an unstructured runtime error
            // to the caller. Treat as a verification failure instead so
            // the CLPR precompile can revert with CLPR_BUNDLE_VERIFICATION_FAILED rather than
            // consuming all gas via a precompile-internal error.
            log.debug("verifyPath: could not compute base hash for path: {}", e.getMessage());
            return false;
        }
        if (!Arrays.equals(computed, expectedBlockRootHash)) {
            log.debug(
                    "verifyPath: hash mismatch; computed={} expected={} siblings={}",
                    bytesToHex(computed),
                    bytesToHex(expectedBlockRootHash),
                    path.siblings().size());
            return false;
        }
        return true;
    }

    /**
     * Computes the root hash from a list of {@link MerklePath} objects.
     *
     * <p>This method reconstructs the Merkle tree using a stack-based algorithm:
     * <ul>
     *   <li>Leaf paths: Compute their hash and push to stack with parent index</li>
     *   <li>Internal paths: Pop child hashes from stack, combine them, push result</li>
     *   <li>Final result: every hash left on the stack has {@code nextPathIndex = -1}, and all are equal</li>
     * </ul>
     *
     * <p><b>Data Structure Invariants:</b>
     * <ol>
     *   <li>All child paths have lower index than parent paths in the list</li>
     *   <li>All left child paths have lower index than their right siblings</li>
     * </ol>
     *
     * <p><b>Algorithm Steps:</b>
     * <ol>
     *   <li>Initialize empty stack for hash-index pairs</li>
     *   <li>For each path in order:
     *     <ul>
     *       <li>If leaf path: compute hash from leaf + siblings, push to stack</li>
     *       <li>If internal path: collect all children from stack, combine based on count (1 or 2), push result</li>
     *     </ul>
     *   </li>
     *   <li>Verify every remaining hash has {@code nextPathIndex = -1} and that they are all the same root;
     *       more than one remains when the paths are independent trees under one root</li>
     * </ol>
     *
     * <p>This ensures efficient reconstruction with O(total nodes) time complexity.
     *
     * @param paths the list of merkle paths ordered such that children appear before parents
     * @return the computed root hash
     * @throws IllegalStateException if the path structure violates invariants
     */
    @NonNull
    private static byte[] computeRootHash(@NonNull final List<MerklePath> paths, @NonNull final MessageDigest digest) {
        requireNonNull(paths, "paths must not be null");

        if (paths.isEmpty()) {
            throw new IllegalStateException("Cannot compute root hash from empty path list");
        }

        final Deque<HashIndexPair> stack = new ArrayDeque<>();

        for (int i = 0; i < paths.size(); i++) {
            final var path = paths.get(i);

            if (hasBaseHash(path)) {
                // Base path: compute hash and push to stack
                final byte[] basePathHash = computeBasePathHash(path, digest);
                stack.push(new HashIndexPair(basePathHash, path.nextPathIndex()));
            } else {
                // Internal path: must have child hashes on stack
                if (stack.isEmpty() || stack.peek().nextPathIndex() != i) {
                    throw new IllegalStateException("Expected child path hashes for non-base path at index " + i);
                }

                // Collect all children pointing to this path
                final var childHashes = new ArrayList<byte[]>();
                while (!stack.isEmpty() && stack.peek().nextPathIndex() == i) {
                    childHashes.add(stack.pop().hash());
                }

                // Reverse to get left-to-right order (children were collected right-to-left)
                Collections.reverse(childHashes);

                // Compute this path's hash and push to stack
                final byte[] pathHash = computeInternalPathHash(path, childHashes, digest);
                stack.push(new HashIndexPair(pathHash, path.nextPathIndex()));
            }
        }

        // Each remaining entry is the root of an independent tree; all of them must be the same root
        final byte[] rootHash = stack.peek().hash();
        for (final var entry : stack) {
            if (entry.nextPathIndex() != -1) {
                throw new IllegalStateException(
                        "Expected only root hashes with nextPathIndex=-1, but found " + stack.size() + " hashes");
            }
            if (!Arrays.equals(entry.hash(), rootHash)) {
                throw new IllegalStateException("Independent paths reach different root hashes");
            }
        }

        return rootHash;
    }

    /**
     * Computes the hash for a base {@link MerklePath} (i.e. a path that starts from leaf bytes or an explicit hash).
     *
     * <p>The computation proceeds from base to root:
     * <ol>
     *   <li>Hash the leaf with 0x00 prefix (if present), or use the explicit base hash</li>
     *   <li>Combine with siblings walking toward the root</li>
     * </ol>
     *
     * @param path the base merkle path
     * @return the computed hash reaching the path's endpoint
     */
    @NonNull
    private static byte[] computeBasePathHash(@NonNull final MerklePath path, @NonNull final MessageDigest digest) {
        final byte[] baseHash = path.hasHash() ? path.hash().toByteArray() : computeLeafHash(path, digest);
        return computeRootOfSiblings(path.siblings(), baseHash, digest);
    }

    /**
     * Computes the hash for an internal (non-leaf) {@link MerklePath}.
     *
     * <p>Internal paths represent shared segments in aggregated proofs. The computation:
     * <ul>
     *   <li>If 1 child: wrap with single-child hash (0x01 prefix), then combine with siblings</li>
     *   <li>If 2 children: join with internal node hash (0x02 prefix), then combine with siblings</li>
     * </ul>
     *
     * @param path the internal merkle path
     * @param childHashes the list of child hashes (1 or 2 elements)
     * @return the computed hash reaching the path's endpoint
     * @throws IllegalStateException if number of child hashes is invalid
     */
    @NonNull
    private static byte[] computeInternalPathHash(
            @NonNull final MerklePath path,
            @NonNull final List<byte[]> childHashes,
            @NonNull final MessageDigest digest) {
        final byte[] baseHash = switch (childHashes.size()) {
            case 1 -> computeSingleChildHash(childHashes.get(0), digest);
            case 2 -> joinHashes(childHashes.get(0), childHashes.get(1), digest);
            default ->
                throw new IllegalStateException(
                        "Internal path must have 1 or 2 children, but found " + childHashes.size());
        };

        return computeRootOfSiblings(path.siblings(), baseHash, digest);
    }

    /**
     * Computes the final hash by combining a starting hash with a list of sibling nodes.
     *
     * <p>This walks up the tree from the starting hash, combining with each sibling:
     * <ul>
     *   <li>Empty sibling (0-length hash): single-child promotion (0x01 prefix)</li>
     *   <li>{@code isLeft = true}: sibling is left, compute hash(sibling, current)</li>
     *   <li>{@code isLeft = false}: sibling is right, compute hash(current, sibling)</li>
     * </ul>
     *
     * @param siblings the list of sibling nodes from near-to-far
     * @param startHash the starting hash (leaf or combined child hash)
     * @return the computed hash after combining with all siblings
     */
    @NonNull
    private static byte[] computeRootOfSiblings(
            @NonNull final List<SiblingNode> siblings,
            @NonNull final byte[] startHash,
            @NonNull final MessageDigest digest) {
        byte[] computedHash = startHash;

        for (final SiblingNode sibling : siblings) {
            final byte[] siblingBytes = sibling.hash().toByteArray();

            if (siblingBytes.length == 0) {
                // Empty sibling = single-child level, promote current hash
                computedHash = computeSingleChildHash(computedHash, digest);
            } else {
                if (sibling.isLeft()) {
                    // Sibling is on the left
                    computedHash = joinHashes(siblingBytes, computedHash, digest);
                } else {
                    // Sibling is on the right
                    computedHash = joinHashes(computedHash, siblingBytes, digest);
                }
            }
        }

        return computedHash;
    }

    /**
     * Computes the leaf hash {@code hash(0x00 || leafBytes)} of a VirtualMap state-item leaf or a
     * timestamp leaf.
     *
     * @param path a merkle path containing a {@code stateItemLeaf} or a {@code timestampLeaf}
     * @return the computed leaf hash
     * @throws IllegalStateException if neither leaf is set
     */
    @NonNull
    private static byte[] computeLeafHash(@NonNull final MerklePath path, @NonNull final MessageDigest digest) {
        if (path.hasStateItemLeaf()) {
            return HashUtils.computeVirtualMapStateLeafHash(digest, path.stateItemLeaf());
        }
        if (path.hasTimestampLeaf()) {
            return HashUtils.computeRawLeafHash(digest, path.timestampLeaf());
        }
        throw new IllegalStateException("MerklePath does not contain a stateItemLeaf or a timestampLeaf");
    }

    /**
     * Computes the hash for a single-child node with the single-child prefix (0x01).
     *
     * <p>Format: SHA-256(0x01 || childHash)
     *
     * @param childHash the hash of the single child
     * @return the computed single-child hash
     */
    @NonNull
    private static byte[] computeSingleChildHash(@NonNull final byte[] childHash, @NonNull final MessageDigest digest) {
        return HashUtils.computeSingleChildHash(digest, childHash);
    }

    /**
     * Joins two child hashes to create an internal node hash with the internal prefix (0x02).
     *
     * <p>Format: SHA-256(0x02 || leftHash || rightHash)
     *
     * @param leftHash the hash of the left child
     * @param rightHash the hash of the right child
     * @return the computed internal node hash
     */
    @NonNull
    private static byte[] joinHashes(
            @NonNull final byte[] leftHash, @NonNull final byte[] rightHash, @NonNull final MessageDigest digest) {
        return HashUtils.joinHashes(digest, leftHash, rightHash);
    }

    private static boolean hasBaseHash(@NonNull final MerklePath path) {
        return path.hasHash() || path.hasStateItemLeaf() || path.hasBlockItemLeaf() || path.hasTimestampLeaf();
    }

    /**
     * Converts a byte array to a hexadecimal string.
     *
     * @param bytes the byte array to convert
     * @return the hexadecimal string representation
     */
    private static String bytesToHex(final byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return "";
        }

        final StringBuilder hex = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            hex.append(String.format("%02x", b));
        }
        return hex.toString();
    }

    private static String shortHex(final byte[] bytes) {
        final var hex = bytesToHex(bytes);
        if (hex.length() <= 64) {
            return hex;
        }
        return hex.substring(0, 64) + "...";
    }

    /**
     * Internal record for tracking hash values and their parent path indices during
     * root hash computation.
     */
    private record HashIndexPair(@NonNull byte[] hash, int nextPathIndex) {}
}
