// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.main.internal;

import static java.util.Objects.requireNonNull;

import com.hedera.hapi.node.state.roster.Roster;
import com.hedera.hapi.platform.state.ConsensusSnapshot;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.time.Instant;
import org.hiero.consensus.main.ConsensusLayer;
import org.hiero.consensus.main.model.QuiescenceCommand;
import org.hiero.consensus.pces.PcesModule;
import org.hiero.consensus.status.monitor.StatusMonitorModule;
import org.hiero.consensus.status.monitor.actions.CatastrophicFailureAction;
import org.hiero.consensus.status.monitor.actions.FreezeCompleteAction;
import org.hiero.consensus.status.monitor.actions.StateWrittenToDiskAction;

public class ConsensusLayerImpl implements ConsensusLayer {

    @NonNull
    private final PcesModule pcesModule;

    @NonNull
    private final StatusMonitorModule statusMonitorModule;

    public ConsensusLayerImpl(@NonNull final PcesModule pcesModule, @NonNull final StatusMonitorModule statusMonitorModule) {
        this.pcesModule = requireNonNull(pcesModule);
        this.statusMonitorModule = requireNonNull(statusMonitorModule);
    }

    @Override
    public void start() {}

    @Override
    public void destroy() {}

    @Override
    public void requestNextRound(@Nullable final Roster newRoster, @Nullable final Instant freezeTime) {}

    @Override
    public void sendQuiescenceCommand(@NonNull final QuiescenceCommand command) {}

    @Override
    public void oldestRestartableSnapshot(@NonNull final ConsensusSnapshot consensusSnapshot) {}

    @Override
    public void setReconnectPeerProtocolFactory() {}

    @Override
    public void onStatusUpdate(@NonNull final StatusUpdate status) {
        switch (status) {
            case FREEZE_COMPLETE ->
                statusMonitorModule.platformStatusActionInputWire().inject(new FreezeCompleteAction());
            case CATASTROPHIC_FAILURE ->
                statusMonitorModule.platformStatusActionInputWire().inject(new CatastrophicFailureAction());
            default -> throw new IllegalArgumentException("Unknown status: " + status);
        }
    }

    @Override
    public void stateWrittenToDisk(long roundNum, boolean isFreezeState) {
        statusMonitorModule
                .platformStatusActionInputWire()
                .inject(new StateWrittenToDiskAction(roundNum, isFreezeState));
    }

    @Override
    public StatusMonitorModule getStatusMonitorModule() {
        return statusMonitorModule;
    }

    @Override
    public PcesModule getPcesModule() {
        return pcesModule;
    }
}
