// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.state.nexus;

import edu.umd.cs.findbugs.annotations.NonNull;
import org.hiero.consensus.main.model.ConsensusLayerStatus;
import org.hiero.consensus.model.status.PlatformStatus;
import org.hiero.consensus.state.signed.ReservedSignedState;
import org.hiero.consensus.wiring.framework.component.InputWireLabel;

/**
 * A nexus that holds the latest complete signed state.
 */
public interface LatestCompleteStateNexus extends SignedStateNexus {

    /**
     * Update the latest known round number. May cause the latest complete state to be thrown away if it has been a long
     * time since a state has been completely signed.
     */
    @InputWireLabel("round number")
    void updateLatestRoundNum(Long latestRoundNum);

    /**
     * Replace the current state with the given state if the given state is newer than the current state.
     *
     * @param reservedSignedState the new state
     */
    @InputWireLabel("complete state")
    void setStateIfNewer(@NonNull ReservedSignedState reservedSignedState);

    /**
     * Update the current consensus layer status. Causes the latest complete state to be released if the consensus layer is in {@link PlatformStatus#FREEZING}
     *
     * @param consensusLayerStatus the new consensus layer status
     */
    @InputWireLabel("consensus layer status")
    void updateConsensusLayerStatus(@NonNull ConsensusLayerStatus consensusLayerStatus);
}
