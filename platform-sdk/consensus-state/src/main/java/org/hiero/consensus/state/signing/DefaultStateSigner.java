// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.state.signing;

import static java.util.Objects.requireNonNull;

import com.hedera.hapi.platform.event.StateSignatureTransaction;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.util.Objects;
import org.hiero.base.crypto.BytesSigner;
import org.hiero.base.crypto.Hash;
import org.hiero.base.crypto.SigningFactory;
import org.hiero.consensus.crypto.PlatformSigner;
import org.hiero.consensus.main.model.KeysAndCerts;
import org.hiero.consensus.state.signed.ReservedSignedState;

/**
 * A standard implementation of a {@link StateSigner}.
 */
public class DefaultStateSigner implements StateSigner {

    /**
     * An object responsible for signing states with this node's key.
     */
    private final BytesSigner signer;

    /**
     * Constructor.
     *
     * @param signer      A signer using this node's keys and certs
     */
    public DefaultStateSigner(@NonNull final BytesSigner signer) {
        this.signer = requireNonNull(signer);
    }

    /**
     * Sign the given state and produce a {@link StateSignatureTransaction} containing the signature. This method assumes
     * that the given {@link ReservedSignedState} is reserved by the caller and will release the state when done.
     *
     * @param reservedSignedState the state to sign
     * @return a {@link StateSignatureTransaction} containing the signature, or null if the state should not be signed
     */
    @Override
    @Nullable
    public StateSignatureTransaction signState(@NonNull final ReservedSignedState reservedSignedState) {
        try (reservedSignedState) {
            if (reservedSignedState.get().isPcesRound()) {
                // don't sign states produced during PCES replay
                return null;
            }

            final Hash stateHash =
                    requireNonNull(reservedSignedState.get().getState().getHash());
            final Bytes signature = signer.sign(stateHash.getBytes());
            requireNonNull(signature);

            return StateSignatureTransaction.newBuilder()
                    .round(reservedSignedState.get().getRound())
                    .signature(signature)
                    .hash(stateHash.getBytes())
                    .build();
        }
    }
}
