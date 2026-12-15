// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.main.model;

import org.hiero.base.crypto.DigestType;

/**
 * A class for Consensus Layer constants required to understand the Consensus / Execution API.
 */
public final class ConsensusLayerConstants {

    /**
     * the consensus timestamp of a transaction is guaranteed to be at least this many nanoseconds
     * later than that of the transaction immediately before it in consensus order, and to be a
     * multiple of this (must be positive and a multiple of 10)
     */
    public static final long MIN_TRANS_TIMESTAMP_INCR_NANOS = 1_000;
    /** the number used to represent that a round has not been defined */
    public static final long ROUND_UNDEFINED = -1;
    /** the first round number */
    public static final long ROUND_FIRST = 1;
    /**
     * The round of the genesis state.
     */
    public static final long GENESIS_ROUND = 0;

    /**
     * Private constructor so that this class is never instantiated
     */
    private ConsensusLayerConstants() {}

    /** The default digest type for events. */
    public static final DigestType DEFAULT_EVENT_DIGEST_TYPE = DigestType.SHA_256;
}
