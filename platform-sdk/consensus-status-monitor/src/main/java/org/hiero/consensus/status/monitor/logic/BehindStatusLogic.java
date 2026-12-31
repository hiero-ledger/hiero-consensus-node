// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.status.monitor.logic;

import edu.umd.cs.findbugs.annotations.NonNull;
import org.hiero.consensus.model.status.PlatformStatus;
import org.hiero.consensus.status.monitor.actions.FreezePeriodEnteredAction;
import org.hiero.consensus.status.monitor.actions.ReconnectCompleteAction;
import org.hiero.consensus.status.monitor.config.PlatformStatusConfig;

/**
 * Class containing the state machine logic for the {@link PlatformStatus#BEHIND} status.
 */
public class BehindStatusLogic extends AbstractStatusLogic {
    /**
     * The platform status config
     */
    private final PlatformStatusConfig config;

    /**
     * Flips to true when the freeze status is entered
     */
    private boolean freezeRoundReceived = false;

    /**
     * Constructor
     *
     * @param config the platform status config object
     */
    public BehindStatusLogic(@NonNull final PlatformStatusConfig config) {
        super(PlatformStatus.BEHIND);
        this.config = config;
    }

    /**
     * Receiving a {@link FreezePeriodEnteredAction} while in {@link PlatformStatus#BEHIND} doesn't ever result in a
     * status transition, but this logic method does record the freeze round, to be able to pass that information on to
     * the {@link ReconnectCompleteStatusLogic} once reconnect is complete.
     */
    @NonNull
    @Override
    protected PlatformStatusLogic onFreezePeriodEntered(@NonNull final FreezePeriodEnteredAction action) {
        validateFreezeRound(freezeRoundReceived);
        freezeRoundReceived = true;
        return this;
    }

    /**
     * {@link PlatformStatus#BEHIND} status unconditionally transitions to {@link PlatformStatus#RECONNECT_COMPLETE} when
     * a {@link ReconnectCompleteAction} is processed.
     */
    @NonNull
    @Override
    protected PlatformStatusLogic onReconnectComplete(@NonNull final ReconnectCompleteAction action) {
        return new ReconnectCompleteStatusLogic(action.reconnectStateRound(), freezeRoundReceived, config);
    }
}
