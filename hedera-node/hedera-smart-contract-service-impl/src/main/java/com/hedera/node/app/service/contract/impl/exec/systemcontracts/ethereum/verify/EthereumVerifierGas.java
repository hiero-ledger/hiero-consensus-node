// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.contract.impl.exec.systemcontracts.ethereum.verify;

import com.hedera.node.app.service.clpr.impl.verifier.ethereum.EthereumSyncCommitteeProofVerifier;
import edu.umd.cs.findbugs.annotations.NonNull;

/**
 * Gas pricing of the Ethereum verifier's {@code verifyBundle}. A call pays a fixed base for decoding, the execution
 * and storage proofs and ABI encoding, plus a fee for each BLS aggregate signature it checks (one per rotation and one
 * for the delivery), a fee for each rotation's committee key check, and a fee for each non-signer proof. Rotations and
 * non-signer proofs are counted by {@link EthereumSyncCommitteeProofVerifier#bundleWork} before any signature is
 * checked, so the full requirement is known up front; every non-signer proof counts, including ones the verifier
 * would reject, so padding a bundle only raises its price.
 *
 * <p>The fees follow the EIP-2537 precompile prices. An aggregate signature check is a two-pair pairing check
 * (37,700 + 2 × 32,600 gas) plus hashing the signing root to G2 (23,800 gas), rounded up. A committee key check is a
 * single-point G1 MSM, whose price includes the subgroup check (12,000 gas), rounded up. A non-signer proof is a
 * single-point G1 MSM for its key check, a G1 addition (375 gas) and a nine-level SHA-256 membership branch, rounded
 * up. The base is the flat price this call charged before it was priced by the work. None of the values is
 * calibrated against measured verification time.
 */
final class EthereumVerifierGas {
    /** The fixed part of a call's gas requirement. */
    static final long BASE_GAS = 100_000L;
    /** The gas charged for each BLS aggregate signature: one per rotation and one for the delivery. */
    static final long GAS_PER_AGGREGATE_SIGNATURE = 130_000L;
    /** The gas charged for each rotation's committee key check and branches, beyond its aggregate signature. */
    static final long GAS_PER_ROTATION = 15_000L;
    /** The gas charged for each non-signer proof. */
    static final long GAS_PER_NON_SIGNER = 13_000L;

    private EthereumVerifierGas() {
        throw new UnsupportedOperationException("Utility class");
    }

    /** The gas requirement of a bundle whose rotations and non-signer proofs are {@code work}. */
    static long gasRequirement(@NonNull final EthereumSyncCommitteeProofVerifier.BundleWork work) {
        final long aggregateSignatures = work.rotations() + 1L;
        return BASE_GAS
                + aggregateSignatures * GAS_PER_AGGREGATE_SIGNATURE
                + work.rotations() * GAS_PER_ROTATION
                + work.nonSigners() * GAS_PER_NON_SIGNER;
    }
}
