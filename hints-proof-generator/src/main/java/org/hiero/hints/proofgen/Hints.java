// SPDX-License-Identifier: Apache-2.0
package org.hiero.hints.proofgen;

import com.hedera.cryptography.hints.AggregationAndVerificationKeys;
import com.hedera.cryptography.hints.HintsLibraryBridge;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.stream.IntStream;

/**
 * hinTS setup, signing and verification for test rosters.
 *
 * <p>All keys are deterministic: the secret key of a node comes from its node id, and the common reference string
 * comes from the node ids and the weights. Thus the same roster always has the same verification key.
 */
final class Hints {
    private static final HintsLibraryBridge HINTS = HintsLibraryBridge.getInstance();

    static final int VERIFICATION_KEY_LENGTH = 1096;
    static final int HINTS_SIGNATURE_LENGTH = 1248;
    /** The length of {@code hintsVerificationKey || hintsSignature}. */
    static final int SIGNATURE_LENGTH = VERIFICATION_KEY_LENGTH + HINTS_SIGNATURE_LENGTH;

    private static final int MAX_DOMAIN = 64;

    /**
     * The prefix of each key derivation input. A change of this value changes every generated key, so saved
     * rosters and fixtures no longer match.
     */
    private static final String SEED_DOMAIN = "tss-fixture-cli";

    private Hints() {}

    /**
     * A signature in the layout of a block signature without the WRAPS proof.
     *
     * @param hintsVerificationKey the verification key of the roster that signed
     * @param hintsSignature the aggregate hinTS signature
     * @param composite {@code hintsVerificationKey || hintsSignature}
     */
    record Signature(byte[] hintsVerificationKey, byte[] hintsSignature, byte[] composite) {}

    private record HintsSetup(int n, byte[] crs, AggregationAndVerificationKeys keys) {}

    /**
     * @return the version of the hinTS library, or {@code unknown}
     */
    static String cryptoVersion() {
        return moduleVersion(HintsLibraryBridge.class);
    }

    /**
     * @param type a class
     * @return the version of the library of {@code type}, from its module descriptor or from the manifest of its
     *     jar, or {@code unknown}
     */
    static String moduleVersion(final Class<?> type) {
        final var descriptor = type.getModule().getDescriptor();
        if (descriptor != null && descriptor.rawVersion().isPresent()) {
            return descriptor.rawVersion().get();
        }
        final String manifestVersion = type.getPackage().getImplementationVersion();
        return manifestVersion != null ? manifestVersion : "unknown";
    }

    /**
     * @param nodeCount the number of nodes in a roster
     * @return the hinTS domain size: the smallest power of two greater than {@code nodeCount}
     */
    static int hintsDomainFor(final int nodeCount) {
        if (nodeCount < 1 || nodeCount >= MAX_DOMAIN) {
            throw new IllegalArgumentException("The number of nodes must be from 1 to " + (MAX_DOMAIN - 1));
        }
        return Integer.highestOneBit(nodeCount) << 1;
    }

    /**
     * @param nodeIds the node ids, in roster order
     * @param weights the weight of each node
     * @return the generation 0 roster
     */
    static Roster genesis(final long[] nodeIds, final long[] weights) {
        return roster(0, nodeIds, weights);
    }

    /**
     * @param previous the roster to rotate from
     * @param nextNodeIds the node ids of the next roster
     * @param nextWeights the weight of each node in the next roster
     * @return the next roster. Nothing links its key to the key of {@code previous}.
     */
    static Roster rotate(final Roster previous, final long[] nextNodeIds, final long[] nextWeights) {
        return roster(previous.generation() + 1, nextNodeIds, nextWeights);
    }

    private static Roster roster(final int generation, final long[] nodeIds, final long[] weights) {
        final HintsSetup hints = hintsSetup(nodeIds, weights);
        return new Roster(
                cryptoVersion(),
                generation,
                nodeIds,
                weights,
                hints.n(),
                hints.crs(),
                hints.keys().verificationKey(),
                hints.keys().aggregationKey());
    }

    /**
     * @param roster the roster that signs
     * @param message the bytes to sign
     * @param signerIndexes the roster positions that sign, or null for all nodes
     * @return the signature. It is not valid if the signers hold half of the weight or less.
     */
    static Signature sign(final Roster roster, final byte[] message, final int[] signerIndexes) {
        final int[] parties = signerIndexes != null
                ? signerIndexes
                : IntStream.range(0, roster.size()).toArray();
        final byte[][] partials = Arrays.stream(parties)
                .mapToObj(i -> HINTS.signBls(message, hintsSecretKey(roster.nodeIds()[i])))
                .toArray(byte[][]::new);
        final byte[] hintsSignature = HINTS.aggregateSignatures(
                roster.crs(), roster.hintsAggregationKey(), roster.hintsVerificationKey(), parties, partials);
        check(hintsSignature != null, "The hinTS library returned no aggregate signature");
        final byte[] verificationKey = roster.hintsVerificationKey();
        return new Signature(verificationKey, hintsSignature, concat(verificationKey, hintsSignature));
    }

    /**
     * @param verificationKey the trusted hinTS verification key
     * @param signature {@code hintsVerificationKey || hintsSignature}
     * @param message the signed bytes
     * @return true if the signature carries the trusted key and signers with more than half of the weight signed
     */
    static boolean verify(final byte[] verificationKey, final byte[] signature, final byte[] message) {
        check(
                verificationKey.length == VERIFICATION_KEY_LENGTH,
                "The hinTS verification key must be " + VERIFICATION_KEY_LENGTH + " bytes");
        if (signature.length != SIGNATURE_LENGTH
                || !Arrays.equals(signature, 0, VERIFICATION_KEY_LENGTH, verificationKey, 0, VERIFICATION_KEY_LENGTH)) {
            return false;
        }
        return HINTS.verifyAggregate(
                Arrays.copyOfRange(signature, VERIFICATION_KEY_LENGTH, signature.length), message, verificationKey);
    }

    private static HintsSetup hintsSetup(final long[] nodeIds, final long[] weights) {
        final int n = hintsDomainFor(nodeIds.length);
        final byte[] crs = HINTS.updateCRS(
                HINTS.initCRS((short) n),
                sha256(SEED_DOMAIN + ":crs:" + n + ":" + Arrays.toString(nodeIds) + ":" + Arrays.toString(weights)));
        final int[] parties = IntStream.range(0, nodeIds.length).toArray();
        final byte[][] hints = Arrays.stream(parties)
                .mapToObj(i -> HINTS.computeHints(crs, hintsSecretKey(nodeIds[i]), i, n))
                .toArray(byte[][]::new);
        final AggregationAndVerificationKeys keys = HINTS.preprocess(crs, parties, hints, weights, n);
        check(keys != null, "The hinTS library returned no keys");
        return new HintsSetup(n, crs, keys);
    }

    private static byte[] hintsSecretKey(final long nodeId) {
        return HINTS.generateSecretKey(sha256(SEED_DOMAIN + ":node:" + nodeId));
    }

    private static byte[] sha256(final String text) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] concat(final byte[] a, final byte[] b) {
        final byte[] out = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    /**
     * @param condition the condition that must hold
     * @param message the message of the exception
     * @throws IllegalStateException if {@code condition} is false
     */
    static void check(final boolean condition, final String message) {
        if (!condition) {
            throw new IllegalStateException(message);
        }
    }
}
