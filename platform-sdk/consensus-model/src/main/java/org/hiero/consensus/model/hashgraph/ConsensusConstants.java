// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.model.hashgraph;

/** Constants used for consensus */
public final class ConsensusConstants {
    private ConsensusConstants() {}

    /** represents a round of -infinity */
    public static final long ROUND_NEGATIVE_INFINITY = 0;
    /** value of the event mark when it is unmarked */
    public static final int EVENT_UNMARKED = 0;
    /** the consensus number of the first event ever to reach consensus */
    public static final long FIRST_CONSENSUS_NUMBER = 0;
    /** the consensus order set when an event has not reached consensus */
    public static final long NO_CONSENSUS_ORDER = -1;
}
