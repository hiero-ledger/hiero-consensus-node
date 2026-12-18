// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.main.internal;

import static java.util.Objects.requireNonNull;
import static org.hiero.consensus.main.model.ConsensusLayerConstants.GENESIS_ROUND;
import static org.hiero.consensus.main.model.ConsensusLayerConstants.ROUND_FIRST;

import com.hedera.hapi.node.state.roster.Roster;
import com.hedera.hapi.platform.state.ConsensusSnapshot;
import com.hedera.hapi.platform.state.MinimumJudgeInfo;
import com.swirlds.config.api.Configuration;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import org.hiero.base.file.FileSystemManager;
import org.hiero.consensus.event.creator.EventCreatorModule;
import org.hiero.consensus.event.intake.EventIntakeModule;
import org.hiero.consensus.hashgraph.HashgraphModule;
import org.hiero.consensus.main.ConsensusLayer;
import org.hiero.consensus.main.model.NodeId;
import org.hiero.consensus.main.model.QuiescenceCommand;
import org.hiero.consensus.pces.PcesModule;
import org.hiero.consensus.status.monitor.StatusMonitorModule;
import org.hiero.consensus.status.monitor.actions.CatastrophicFailureAction;
import org.hiero.consensus.status.monitor.actions.FreezeCompleteAction;
import org.hiero.consensus.status.monitor.actions.FreezePeriodEnteredAction;
import org.hiero.consensus.status.monitor.actions.StateWrittenToDiskAction;

public class ConsensusLayerImpl implements ConsensusLayer {

    @NonNull
    private final Configuration configuration;

    @NonNull
    private final NodeId selfId;

    @NonNull
    private final FileSystemManager fileSystemManager;

    @NonNull
    private final EventIntakeModule eventIntakeModule;

    @NonNull
    private final EventCreatorModule eventCreatorModule;

    @NonNull
    private final HashgraphModule hashgraphModule;

    @NonNull
    private final PcesModule pcesModule;

    @NonNull
    private final StatusMonitorModule statusMonitorModule;

    public ConsensusLayerImpl(
            @NonNull final Configuration configuration,
            @NonNull final NodeId selfId,
            @NonNull final FileSystemManager fileSystemManager,
            @NonNull final EventIntakeModule eventIntakeModule,
            @NonNull final EventCreatorModule eventCreatorModule,
            @NonNull final HashgraphModule hashgraphModule,
            @NonNull final PcesModule pcesModule,
            @NonNull final StatusMonitorModule statusMonitorModule) {
        this.configuration = requireNonNull(configuration);
        this.selfId = requireNonNull(selfId);
        this.fileSystemManager = requireNonNull(fileSystemManager);
        this.eventIntakeModule = requireNonNull(eventIntakeModule);
        this.eventCreatorModule = requireNonNull(eventCreatorModule);
        this.hashgraphModule = requireNonNull(hashgraphModule);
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
    public void oldestRestartableSnapshot(@NonNull final ConsensusSnapshot consensusSnapshot) {
        pcesModule.minimumBirthRoundInputWire().inject(getMinimumNonAncientBirthRound(consensusSnapshot));
    }

    @Override
    public void writePcesFilesForState(
            @NonNull final Path stateDirectory, @NonNull final ConsensusSnapshot consensusSnapshot) {
        requireNonNull(stateDirectory);
        requireNonNull(consensusSnapshot);
        final long lowerBound =
                consensusSnapshot.minimumJudgeInfoList().getFirst().minimumJudgeBirthRound();
        final long round = consensusSnapshot.round();
        pcesModule.copyPcesFilesRetryOnFailure(
                configuration, selfId, fileSystemManager, stateDirectory, lowerBound, round);
    }

    @Override
    public void setReconnectPeerProtocolFactory() {}

    @Override
    public void onStatusUpdate(@NonNull final StatusUpdate status) {
        switch (status) {
            case FREEZING ->
                statusMonitorModule.platformStatusActionInputWire().inject(new FreezePeriodEnteredAction());
            case FREEZE_COMPLETE ->
                statusMonitorModule.platformStatusActionInputWire().inject(new FreezeCompleteAction());
            case CATASTROPHIC_FAILURE ->
                statusMonitorModule.platformStatusActionInputWire().inject(new CatastrophicFailureAction());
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
    public EventIntakeModule getEventIntakeModule() {
        return eventIntakeModule;
    }

    @Override
    public EventCreatorModule getEventCreatorModule() {
        return eventCreatorModule;
    }

    @Override
    public HashgraphModule getHashgraphModule() {
        return hashgraphModule;
    }

    @Override
    public PcesModule getPcesModule() {
        return pcesModule;
    }

    private static long getMinimumNonAncientBirthRound(@Nullable final ConsensusSnapshot consensusSnapshot) {
        if (consensusSnapshot == null) {
            return ROUND_FIRST;
        }
        final List<MinimumJudgeInfo> minimumJudgeInfos = consensusSnapshot.minimumJudgeInfoList();
        if (minimumJudgeInfos.isEmpty()) {
            if (consensusSnapshot.round() == GENESIS_ROUND) {
                return ROUND_FIRST;
            }
            throw new IllegalStateException(String.format(
                    "No minimum judge info found in state for round %d, list is empty", consensusSnapshot.round()));
        }
        return minimumJudgeInfos.getFirst().minimumJudgeBirthRound();
    }
}
