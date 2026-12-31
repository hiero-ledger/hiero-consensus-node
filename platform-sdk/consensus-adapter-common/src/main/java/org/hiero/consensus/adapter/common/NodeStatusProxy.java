// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.adapter.common;

import static java.util.Objects.requireNonNull;

import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.EnumSet;
import java.util.Set;
import org.hiero.consensus.adapter.common.IssNotification.IssType;
import org.hiero.consensus.main.ConsensusLayer;
import org.hiero.consensus.main.ConsensusLayer.StatusUpdate;

/**
 * This class is a stand-in for the future consensus node status state machine. See #28766 for details.
 */
public class NodeStatusProxy {

    /** The types of ISSs that should trigger a catastrophic failure */
    private static final Set<IssType> CATASTROPHIC_ISS_TYPES = EnumSet.of(IssType.SELF_ISS, IssType.CATASTROPHIC_ISS);

    @NonNull
    private final ConsensusLayer consensusLayer;

    public NodeStatusProxy(@NonNull final ConsensusLayer consensusLayer) {
        this.consensusLayer = requireNonNull(consensusLayer);
    }

    public void transitionToFreezing() {
        consensusLayer.onStatusUpdate(StatusUpdate.FREEZING);
    }

    public void issDetected(@NonNull final IssNotification notification) {
        if (CATASTROPHIC_ISS_TYPES.contains(notification.getIssType())) {
            consensusLayer.onStatusUpdate(StatusUpdate.CATASTROPHIC_FAILURE);
        }
    }
}
