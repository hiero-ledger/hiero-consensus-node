// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.clpr;

import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;

/**
 * Identifies a Channel's verifier contract when the Channel is created: the address its Channel id binds to, the
 * fingerprint the Channel records and a readable name. A {@link BuiltinVerifierIdentity} identifies a built-in system
 * contract; any other identity is of a contract deployed on this ledger.
 */
public interface VerifierIdentity {
    /**
     * Returns the 20-byte EVM address that the Channel id binds the verifier to. Every way of naming the same contract
     * (its number, its long-zero address or its EVM alias) gives the same address, so one contract cannot lead to
     * different Channel ids depending on how the transaction names it.
     *
     * @return the verifier's EVM address
     */
    @NonNull
    Bytes evmAddress();

    /**
     * Returns the informational 32-byte fingerprint that the Channel records: a fixed identity hash for a built-in, or
     * keccak256 of a deployed contract's bytecode.
     *
     * @return the verifier's fingerprint
     */
    @NonNull
    Bytes fingerprint();

    /**
     * Returns a readable name of the verifier, for diagnostics.
     *
     * @return the verifier's name
     */
    @NonNull
    String displayName();
}
