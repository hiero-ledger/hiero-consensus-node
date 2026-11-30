// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.contract.impl.exec.systemcontracts.canton.verify;

/**
 * Gas pricing of the Canton verifier system contract calls. A call pays a fixed base for parsing, the Merkle opening
 * and ABI encoding, plus a fee for each mediator-signature entry its proof carries. Entries are counted from the
 * proof's RLP shape before any signature is checked, so the full requirement is known up front; every entry counts,
 * including ones the verifier skips, so padding a proof with extra entries only raises its price.
 *
 * <p>The per-signature fee follows EIP-7951's P256VERIFY price (6,900 gas), rounded up; Canton mediator keys are
 * Ed25519 or P-256. Neither value is calibrated against measured verification time.
 */
final class CantonVerifierGas {
    /** The fixed part of a call's gas requirement. */
    static final long BASE_GAS = 50_000L;
    /** The gas charged for each mediator-signature entry in the proof. */
    static final long GAS_PER_SIGNATURE = 7_000L;

    private CantonVerifierGas() {
        throw new UnsupportedOperationException("Utility class");
    }

    /** The gas requirement of a call whose proofs carry {@code signatures} mediator-signature entries. */
    static long gasRequirement(final int signatures) {
        return BASE_GAS + signatures * GAS_PER_SIGNATURE;
    }
}
