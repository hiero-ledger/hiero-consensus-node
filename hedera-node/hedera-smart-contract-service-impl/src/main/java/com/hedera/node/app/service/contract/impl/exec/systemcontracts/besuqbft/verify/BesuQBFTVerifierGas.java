// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.contract.impl.exec.systemcontracts.besuqbft.verify;

import com.hedera.node.app.service.clpr.impl.verifier.BesuQbftVerifier;
import edu.umd.cs.findbugs.annotations.NonNull;

/**
 * Gas pricing of the Besu QBFT verifier's {@code verifyBundle}. A call pays a fixed base for parsing, the account and
 * storage proofs, the last-message probes and ABI encoding, plus a fee for each block header it authenticates (every
 * rotation hop and the current block) and for each committed seal those headers carry. Headers and seals are counted
 * by {@link BesuQbftVerifier#bundleWork} before any seal is recovered, so the full requirement is known up front;
 * every seal counts, including ones the verifier would reject, so padding a bundle only raises its price.
 *
 * <p>The per-seal fee is the EVM's {@code ecrecover} price (3,000 gas). The per-header fee covers decoding the header
 * and its extra-data, re-encoding it without seals and hashing it, and, in contract mode, walking the validator
 * contract proof. The base is the flat price this call charged before it was priced by the work. Neither value is
 * calibrated against measured verification time.
 */
final class BesuQBFTVerifierGas {
    /** The fixed part of a call's gas requirement. */
    static final long BASE_GAS = 100_000L;
    /** The gas charged for each block header the bundle carries: every hop and the current block. */
    static final long GAS_PER_HEADER = 5_000L;
    /** The gas charged for each committed seal, one signature recovery. */
    static final long GAS_PER_SEAL = 3_000L;

    private BesuQBFTVerifierGas() {
        throw new UnsupportedOperationException("Utility class");
    }

    /** The gas requirement of a bundle whose headers and seals are {@code work}. */
    static long gasRequirement(@NonNull final BesuQbftVerifier.BundleWork work) {
        return BASE_GAS + work.headers() * GAS_PER_HEADER + work.seals() * GAS_PER_SEAL;
    }
}
