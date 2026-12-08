// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.hints;

import com.hedera.cryptography.hints.AggregationAndVerificationKeys;
import com.hedera.cryptography.hints.HintsLibraryBridge;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.util.Map;
import java.util.SortedMap;

/**
 * The cryptographic operations required by the {@link HintsService}.
 * <p>
 * The relationship between the hinTS algorithms and these operations are as follows:
 * <ul>
 *   <li><b>CRS creation</b> ({@code Setup}) - Implemented by using {@link HintsLibrary#newCrs(short)},
 *   {@link HintsLibrary#updateCrs(Bytes, Bytes)}, and {@link HintsLibrary#verifyCrsUpdate(Bytes, Bytes, Bytes)}.</li>
 *   <li><b>Key generation</b> ({@code KGen}) - Implemented by {@link HintsLibrary#newBlsPrivateKey()}.</li>
 *   <li><b>Hint generation</b> ({@code HintGen}) - Implemented by {@link HintsLibrary#computeHints(Bytes, Bytes, int, int)}.</li>
 *   <li><b>Preprocessing</b> ({@code Preprocess}) - Implemented by using {@link HintsLibrary#preprocess(Bytes, SortedMap, SortedMap, int)}
 *   to select the hinTS keys to use as input to {@link HintsLibrary#preprocess(Bytes, SortedMap, SortedMap, int)}.</li>
 *   <li><b>Partial signatures</b> ({@code Sign}) - Implemented by {@link HintsLibrary#signBls(Bytes, Bytes)}.</li>
 *   <li><b>Verifying partial signatures</b> ({@code PartialVerify}) - Implemented by using
 *   {@link HintsLibrary#verifyBls(Bytes, Bytes, Bytes, Bytes, int)}.</li>
 *   <li><b>Signature aggregation</b> ({@code SignAggr}) - Implemented by {@link HintsLibrary#aggregateSignatures(Bytes, Bytes, Bytes, Map)}
 *   with partial signatures verified as above with weights extracted from the current roster.</li>
 *   <li><b>Verifying aggregate signatures</b> ({@code Verify}) - Implemented by
 *   {@link HintsLibrary#verifyAggregate(Bytes, Bytes, Bytes, long, long)}.</li>
 * </ul>
 */
public interface HintsLibrary {
    /** Maximum power-of-two domain supported by hiero-cryptography 3.23.0. */
    int MAX_PARTIES = HintsLibraryBridge.MAX_SIGNERS_NUM + 1;

    /** Whether the domain can be used by the pinned native hinTS library. */
    static boolean isSupportedPartySize(final int n) {
        return n > 0 && n <= MAX_PARTIES && Integer.bitCount(n) == 1;
    }

    /** The final domain slot is reserved by hinTS and cannot hold a signer's key. */
    static boolean isValidPartyId(final int partyId, final int n) {
        return isSupportedPartySize(n) && partyId >= 0 && partyId < n - 1;
    }

    /**
     * The length of the leading bytes of an aggregate signature that hold its aggregate public key and weight; these
     * are the uncompressed G1 point and field element that start the native {@code ThresholdSignature} encoding.
     */
    int SIGNER_SET_IDENTITY_LENGTH = 96 + 32;

    /**
     * Returns the bytes of an aggregate signature that identify its signer set under its verification key: the
     * aggregate public key and weight, which, like the rest of the proof, do not depend on the signed message.
     * Two signatures under one verification key share these bytes exactly when they were aggregated from the same
     * set of signers, so a verifier that authenticated them once can reuse that work. Only meaningful as a
     * diagnostic; never a substitute for verifying a signature.
     *
     * @param aggregateSignature the aggregate signature
     * @return the identifying bytes, or null if the signature is too short to have them
     */
    static @Nullable Bytes signerSetIdentity(@NonNull final Bytes aggregateSignature) {
        return aggregateSignature.length() < SIGNER_SET_IDENTITY_LENGTH
                ? null
                : aggregateSignature.slice(0, SIGNER_SET_IDENTITY_LENGTH);
    }

    /**
     * Returns an initial CRS for the given number of parties.
     * @param n the number of parties
     * @return the CRS
     */
    Bytes newCrs(short n);

    /**
     * Reads the exact supported capacity of a serialized TSS 3.23.0 CRS. This validates its size,
     * not its curve points or ceremony transcript; those are verified by the native library.
     */
    default int crsPartySize(@NonNull final Bytes crs) {
        return crsPartySizeFrom(crs);
    }

    /** Reads the capacity without initializing the native library, for startup metadata validation. */
    static int crsPartySizeFrom(@NonNull final Bytes crs) {
        java.util.Objects.requireNonNull(crs);
        // HintsLibraryBridge 3.23.0 serializes a 304-byte header and 288 bytes per party.
        final long payloadLength = crs.length() - 304L;
        final long n = payloadLength / 288L;
        if (payloadLength <= 0 || payloadLength % 288L != 0 || n > MAX_PARTIES || !isSupportedPartySize((int) n)) {
            throw new IllegalArgumentException("Unsupported or malformed CRS capacity");
        }
        return (int) n;
    }

    /**
     * Updates the given CRS with the given 256 bits of entropy and returns the concatenation of the
     * updated CRS and a proof of the contribution.
     * @param crs the CRS
     * @param entropy the 256-bit entropy
     * @return the updated CRS and proof
     */
    Bytes updateCrs(@NonNull Bytes crs, @NonNull Bytes entropy);

    /**
     * Verifies the given proof of a CRS update.
     * @param oldCrs the old CRS
     * @param newCrs the new CRS
     * @param proof the proof
     * @return true if the proof is valid; false otherwise
     */
    boolean verifyCrsUpdate(@NonNull Bytes oldCrs, @NonNull Bytes newCrs, @NonNull Bytes proof);

    /**
     * Generates a new BLS key pair.
     * @return the key pair
     */
    Bytes newBlsPrivateKey();

    /**
     * Computes the hints for the given public key and number of parties.
     *
     * @param crs the final CRS used by the network
     * @param blsPrivateKey the private key
     * @param partyId the party id
     * @param n the number of parties
     * @return the hints
     */
    Bytes computeHints(@NonNull Bytes crs, @NonNull Bytes blsPrivateKey, int partyId, int n);

    /**
     * Validates the hinTS public key for the given number of parties.
     *
     * @param crs the final CRS used by the network
     * @param hintsKey the hinTS key
     * @param partyId the party id
     * @param n the number of parties
     * @return true if the hints are valid; false otherwise
     */
    boolean validateHintsKey(@NonNull Bytes crs, @NonNull Bytes hintsKey, int partyId, int n);

    /**
     * Runs the hinTS preprocessing algorithm on the given validated hint keys and party weights for the given number
     * of parties. The output includes,
     * <ol>
     *     <li>The linear size aggregation key to use in combining partial signatures on a message with a provably
     *     well-formed aggregate public key.</li>
     *     <li>The succinct verification key to use when verifying an aggregate signature.</li>
     * </ol>
     * Every party with a hint must have a weight. A party with only a weight contributes to the
     * verification key's total weight and cannot sign. All party IDs must be in {@code [0, n-1)}.
     *
     * @param crs the final CRS used by the network
     * @param hintsKeys the valid hinTS keys by party id
     * @param weights the weights by party id
     * @param n the number of parties
     * @return the preprocessed keys
     */
    AggregationAndVerificationKeys preprocess(
            @NonNull Bytes crs,
            @NonNull SortedMap<Integer, Bytes> hintsKeys,
            @NonNull SortedMap<Integer, Long> weights,
            int n);

    /**
     * Signs a message with a BLS private key.
     *
     * @param message the message
     * @param privateKey the private key
     * @return the signature
     */
    Bytes signBls(@NonNull Bytes message, @NonNull Bytes privateKey);

    /**
     * Checks that a signature on a message verifies under a BLS public key.
     *
     * @param crs the final CRS used by the network
     * @param signature the signature
     * @param message the message
     * @param aggregationKey the aggregation public key
     * @param partyId                      the party id of the signer
     * @return true if the signature is valid; false otherwise
     */
    boolean verifyBls(
            @NonNull Bytes crs,
            @NonNull Bytes signature,
            @NonNull Bytes message,
            @NonNull Bytes aggregationKey,
            int partyId);

    /**
     * Aggregates the signatures for party ids using hinTS aggregation and verification keys.
     *
     * @param crs the final CRS used by the network
     * @param aggregationKey the aggregation key
     * @param verificationKey the verification key
     * @param partialSignatures the partial signatures by party id
     * @return the aggregated signature
     */
    Bytes aggregateSignatures(
            @NonNull Bytes crs,
            @NonNull Bytes aggregationKey,
            @NonNull Bytes verificationKey,
            @NonNull Map<Integer, Bytes> partialSignatures);

    /**
     * Clears any native hinTS library caches.
     */
    default void resetCache() {}

    /**
     * Checks an aggregate signature on a message verifies under a hinTS verification key, where
     * this is only true if the aggregate signature has weight exceeding the specified threshold
     * of total weight stipulated in the verification key.
     *
     * @param signature            the aggregate signature
     * @param message              the message
     * @param verificationKey      the verification key
     * @param thresholdNumerator   the numerator of a fraction of total weight the signature must have
     * @param thresholdDenominator the denominator of a fraction of total weight the signature must have
     * @return true if the signature is valid; false otherwise
     */
    boolean verifyAggregate(
            @NonNull Bytes signature,
            @NonNull Bytes message,
            @NonNull Bytes verificationKey,
            long thresholdNumerator,
            long thresholdDenominator);
}
