// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.hashgraph.impl.test.fixtures.event.signing;

import com.hedera.pbj.runtime.io.buffer.Bytes;
import org.hiero.base.crypto.test.fixtures.CryptoRandotron;
import org.hiero.consensus.model.event.UnsignedEvent;

/**
 * An {@link GeneratorEventSigner} that produces random (non-cryptographic) signature bytes. Useful in tests where signature
 * validity is not checked.
 */
public class RandomEventSigner implements GeneratorEventSigner {
    private final CryptoRandotron randotron;

    /**
     * Creates a new {@code RandomEventSigner} with the given seed for deterministic random output.
     *
     * @param seed the random seed
     */
    public RandomEventSigner(final long seed) {
        this.randotron = CryptoRandotron.create(seed);
    }

    @Override
    public Bytes signEvent(final UnsignedEvent unsignedEvent) {
        return randotron.nextSignatureBytes();
    }
}
