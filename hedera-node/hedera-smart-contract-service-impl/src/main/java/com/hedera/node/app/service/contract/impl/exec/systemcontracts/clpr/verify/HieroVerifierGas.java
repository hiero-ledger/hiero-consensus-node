// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.contract.impl.exec.systemcontracts.clpr.verify;

import com.hedera.hapi.block.stream.StateProof;
import edu.umd.cs.findbugs.annotations.NonNull;

/**
 * Gas pricing of the Hiero TSS verifier's {@code verifyBundle}. A call pays a fixed base for parsing, the one TSS
 * signature check and ABI encoding, plus a fee for each state-item path of the proof and for each sibling hash along
 * those paths. The paths and siblings are counted from the parsed {@link StateProof} before the signature is checked,
 * so the full requirement is known up front; every path counts, including ones the verifier would reject, so padding
 * a proof only raises its price.
 *
 * <p>The verifier hashes the first path twice (once to compute the block root, once to check it) and every other
 * path once, so its siblings count twice. The per-sibling fee follows the SHA-256 precompile's price for a
 * two-child internal node (60 + 12 per 32-byte word, about 108 gas), rounded up to cover SHA-384. The base is the
 * flat price this call charged before it was priced by the work. Neither value is calibrated against measured
 * verification time.
 */
final class HieroVerifierGas {
    /** The fixed part of a call's gas requirement: parsing, the TSS signature check and ABI encoding. */
    static final long BASE_GAS = 100_000L;
    /** The gas charged for each state-item path: hashing its leaf and parsing its state value. */
    static final long GAS_PER_PATH = 1_000L;
    /** The gas charged for each sibling hash along a state-item path. */
    static final long GAS_PER_SIBLING_HASH = 120L;

    private HieroVerifierGas() {
        throw new UnsupportedOperationException("Utility class");
    }

    /** The gas requirement of a call that hashes {@code paths} state-item paths with {@code siblingHashes} siblings. */
    static long gasRequirement(final long paths, final long siblingHashes) {
        return BASE_GAS + paths * GAS_PER_PATH + siblingHashes * GAS_PER_SIBLING_HASH;
    }

    /**
     * The gas requirement of verifying {@code proof}: every path with a state-item leaf, and every sibling hash the
     * verifier computes along them, the first path's twice.
     */
    static long gasRequirement(@NonNull final StateProof proof) {
        long paths = 0;
        long siblingHashes = 0;
        for (final var path : proof.paths()) {
            if (!path.hasStateItemLeaf()) {
                continue;
            }
            final int siblings = path.siblings().size();
            siblingHashes += paths == 0 ? 2L * siblings : siblings;
            paths++;
        }
        return gasRequirement(paths, siblingHashes);
    }
}
