// SPDX-License-Identifier: Apache-2.0
package org.hiero.base.crypto.test.fixtures;

import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.Random;
import org.hiero.base.crypto.DigestType;
import org.hiero.base.crypto.Hash;
import org.hiero.base.crypto.SignatureType;
import org.hiero.base.utility.test.fixtures.Randotron;

/**
 * An extension of the Randotron class that provides additional utility methods for generating random data for
 * cryptographic structures.
 */
public class CryptoRandotron extends Randotron {

    /**
     * Create a new instance of CryptoRandotron
     *
     * @return a new instance of CryptoRandotron
     */
    public static CryptoRandotron create() {
        final long seed = new Random().nextLong();
        System.out.println("Random seed: " + seed + "L");
        return new CryptoRandotron(seed);
    }

    /**
     * Create a new instance of CryptoRandotron with the given seed
     *
     * @param seed the seed to use
     * @return a new instance of CryptoRandotron
     */
    public static CryptoRandotron create(final long seed) {
        return new CryptoRandotron(seed);
    }

    private CryptoRandotron(final long seed) {
        super(seed);
    }

    /**
     * Generates a random hash
     *
     * @return a random hash
     */
    @NonNull
    public Hash nextHash() {
        return nextHash(DigestType.SHA_384);
    }
    /**
     *
     * Generates a random hash
     *
     * @return a random hash
     */
    @NonNull
    public Hash nextHash(@NonNull final DigestType digestType) {
        return new Hash(nextByteArray(digestType.digestLength()), digestType);
    }

    /**
     * Generates Bytes with random data that is the same length as a SHA-384 hash
     *
     * @return random Bytes
     */
    @NonNull
    public Bytes nextHashBytes() {
        return Bytes.wrap(nextByteArray(DigestType.SHA_384.digestLength()));
    }

    /**
     * Get random signature bytes that is the same length as a RSA signature
     *
     * @return random signature bytes
     */
    @NonNull
    public Bytes nextSignatureBytes() {
        return randomBytes(SignatureType.RSA.signatureLength());
    }
}
