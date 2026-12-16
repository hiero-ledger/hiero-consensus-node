// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.status.monitor.logic;

import edu.umd.cs.findbugs.annotations.NonNull;
import org.hiero.consensus.model.status.PlatformStatus;
import org.hiero.consensus.status.monitor.actions.FallenBehindAction;

/**
 * Class containing the state machine logic for the {@link PlatformStatus#FREEZING} status.
 */
public class FreezingStatusLogic extends AbstractStatusLogic {

    /**
     * Constructor
     */
    public FreezingStatusLogic() {
        super(PlatformStatus.FREEZING);
    }

    /**
     * Receiving a {@link FallenBehindAction} while in {@link PlatformStatus#FREEZING} has no effect on the state
     * machine.
     */
    @NonNull
    @Override
    protected PlatformStatusLogic onFallenBehind(@NonNull final FallenBehindAction action) {
        return this;
    }
}
