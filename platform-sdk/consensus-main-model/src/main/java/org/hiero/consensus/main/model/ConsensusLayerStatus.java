// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.main.model;

/**
 * The status of the consensus layer. Various statuses permit different actions, such as gossip and event creation.
 */
public enum ConsensusLayerStatus {
    /**
     * The consensus layer is starting up.
     */
    STARTING_UP,
    /**
     * The consensus layer is actively trying to produce the next consensus round. Gossip and event creation are
     * permitted.
     */
    ACTIVE,
    /**
     * The consensus layer is far enough behind its peers to require a reconnect.
     */
    BEHIND,
    /**
     * A freeze timestamp has been crossed, and the consensus layer is in the process of freezing.
     */
    FREEZING,
    /**
     * The consensus node has completed the freeze.
     */
    FREEZE_COMPLETE,
    /**
     * The consensus layer is replaying events from the pre-consensus event stream. Gossip is not permitted.
     */
    REPLAYING_EVENTS,
    /**
     * The consensus layer has just started, and is observing the network. The consensus layer may gossip, but not
     * create events.
     */
    OBSERVING,
    /**
     * A self event has not reached consensus in a configurable amount of wall clock time. The node is not healthy, and
     * transactions submitted to this node are not reaching consensus. This status is only possible when a round has
     * been requested but not yet provided to the execution layer. If no round was requested, the node will transition
     * to {@link #IDLE} instead.
     * <p>
     * Events created while in this status do not contain any transactions.
     */
    CHECKING,
    /**
     * The consensus layer has no work to do. All requested rounds have been provided to the execution layer and the
     * consensus layer is waiting for the next request.
     */
    IDLE,
    /**
     * The consensus layer has encountered a failure, and is unable to continue. The consensus layer is idle.
     */
    CATASTROPHIC_FAILURE
}
