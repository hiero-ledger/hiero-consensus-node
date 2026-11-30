// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.state.nexus;

import edu.umd.cs.findbugs.annotations.NonNull;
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
    void updateLatestRoundNum(long latestRoundNum);

    /**
     * Replace the current state with the given state if the given state is newer than the current state.
     *
     * @param reservedSignedState the new state
     */
    @InputWireLabel("complete state")
    void setStateIfNewer(@NonNull ReservedSignedState reservedSignedState);

    /**
     * Update the current platform status. Causes the latest complete state to be released if the platform is in {@link PlatformStatus#FREEZING}
     *
     * @param platformStatus the new platform status
     */
    @InputWireLabel("platform status")
    void updatePlatformStatus(@NonNull PlatformStatus platformStatus);
}
