// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.state.persistence;

import static com.swirlds.logging.legacy.LogMarker.EXCEPTION;
import static com.swirlds.logging.legacy.LogMarker.SIGNED_STATE;
import static com.swirlds.logging.legacy.LogMarker.STATE_TO_DISK;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.util.Objects.requireNonNull;
import static org.hiero.base.file.FileUtils.deleteDirectory;
import static org.hiero.consensus.state.SignedStateFileUtils.CONSENSUS_SNAPSHOT_FILE_NAME;
import static org.hiero.consensus.state.SignedStateFileUtils.getConsensusSnapshot;
import static org.hiero.consensus.state.snapshot.StateToDiskReason.UNKNOWN;

import com.hedera.hapi.platform.state.ConsensusSnapshot;
import com.hedera.pbj.runtime.ParseException;
import com.swirlds.base.time.Time;
import com.swirlds.config.api.Configuration;
import com.swirlds.logging.legacy.payload.InsufficientSignaturesPayload;
import com.swirlds.metrics.api.Metrics;
import com.swirlds.state.StateLifecycleManager;
import com.swirlds.state.merkle.VirtualMapState;
import com.swirlds.virtualmap.VirtualMap;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hiero.base.file.FileSystemManager;
import org.hiero.base.utility.Threshold;
import org.hiero.consensus.main.model.NodeId;
import org.hiero.consensus.roster.RosterUtils;
import org.hiero.consensus.state.SignedStateFileWriter;
import org.hiero.consensus.state.SignedStateFileWriter.StateWrite;
import org.hiero.consensus.state.config.StateConfig;
import org.hiero.consensus.state.saved.SavedStateInfo;
import org.hiero.consensus.state.saved.StateDumpRequest;
import org.hiero.consensus.state.saved.StateSavingResult;
import org.hiero.consensus.state.signed.ReservedSignedState;
import org.hiero.consensus.state.signed.SignedState;
import org.hiero.consensus.state.snapshot.StateToDiskReason;

/**
 * This class is responsible for managing the state writing pipeline.
 */
public class DefaultStateSnapshotManager implements StateSnapshotManager {

    private static final Logger logger = LogManager.getLogger(DefaultStateSnapshotManager.class);

    /**
     * The ID of this node.
     */
    private final NodeId selfId;

    /**
     * The file system manager for writing signed state data
     */
    private final FileSystemManager fileSystemManager;

    /**
     * Metrics provider
     */
    private final StateSnapshotManagerMetrics stateSnapshotManagerMetrics;

    /**
     * the configuration
     */
    private final Configuration configuration;

    /**
     * Provides system time
     */
    private final Time time;

    /**
     * Used to determine the path of a signed state
     */
    private final SignedStateFilePath signedStateFilePath;

    /**
     * Provides access to the state
     */
    private final StateLifecycleManager<VirtualMapState, VirtualMap> stateLifecycleManager;

    /**
     * Creates a new instance.
     *
     * @param configuration the configuration
     * @param metrics the metrics system
     * @param time the time provider
     * @param fileSystemManager the file system manager
     * @param mainClassName the main class name of this node
     * @param selfId the ID of this node
     * @param swirldName the name of the swirld
     * @param stateLifecycleManager the state lifecycle manager
     */
    public DefaultStateSnapshotManager(
            @NonNull final Configuration configuration,
            @NonNull final Metrics metrics,
            @NonNull final Time time,
            @NonNull final FileSystemManager fileSystemManager,
            @NonNull final String mainClassName,
            @NonNull final NodeId selfId,
            @NonNull final String swirldName,
            @NonNull final StateLifecycleManager<VirtualMapState, VirtualMap> stateLifecycleManager) {

        this.fileSystemManager = requireNonNull(fileSystemManager);
        this.time = requireNonNull(time);
        this.selfId = requireNonNull(selfId);
        this.configuration = requireNonNull(configuration);
        this.stateLifecycleManager = stateLifecycleManager;
        this.signedStateFilePath = new SignedStateFilePath(fileSystemManager, mainClassName, selfId, swirldName);
        this.stateSnapshotManagerMetrics = new StateSnapshotManagerMetrics(metrics);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    @Nullable
    public StateSavingResult saveStateTask(@NonNull final ReservedSignedState reservedSignedState) {
        final long start = time.nanoTime();

        // This method owns the reservation, and this block is the only place that releases it. The state is only
        // used inside the block: an asynchronous snapshot can only complete once the state is released, and the
        // state's data source may be closed after that, so everything needed later is read here.
        final long round;
        final Instant consensusTimestamp;
        final boolean freezeState;
        final Path directory;
        final StateWrite stateWrite;
        try (reservedSignedState) {
            final SignedState signedState = reservedSignedState.get();
            round = signedState.getRound();
            if (signedState.hasStateBeenSavedToDisk()) {
                logger.info(
                        EXCEPTION.getMarker(),
                        "Not saving signed state for round {} to disk because it has already been saved.",
                        round);
                return null;
            }
            checkSignatures(signedState);
            consensusTimestamp = signedState.getConsensusTimestamp();
            freezeState = signedState.isFreezeState();
            directory = getSignedStateDir(round);
            stateWrite = startWrite(reservedSignedState, round, directory);
            if (stateWrite == null) {
                return null;
            }
            // Marked before the release, since an asynchronous snapshot only completes after it. If the write then
            // fails, this state isn't saved again
            signedState.stateSavedToDisk();
        }

        if (!completeWrite(stateWrite, round, directory)) {
            return null;
        }
        final ConsensusSnapshot oldestConsensusSnapshot = deleteOldStates();

        stateSnapshotManagerMetrics
                .getStateToDiskTimeMetric()
                .update(TimeUnit.NANOSECONDS.toMillis(time.nanoTime() - start));
        stateSnapshotManagerMetrics
                .getWriteStateToDiskTimeMetric()
                .update(TimeUnit.NANOSECONDS.toMillis(time.nanoTime() - start));

        return new StateSavingResult(round, freezeState, consensusTimestamp, oldestConsensusSnapshot);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void dumpStateTask(@NonNull final StateDumpRequest request) {
        final ReservedSignedState reservedSignedState = request.reservedSignedState();

        // This method owns the reservation, and this block is the only place that releases it
        final long round;
        final Path directory;
        final StateWrite stateWrite;
        try (reservedSignedState) {
            final SignedState signedState = reservedSignedState.get();
            round = signedState.getRound();
            directory = fileSystemManager
                    .resolve(getReason(signedState).getDescription())
                    .resolve(String.format("node%d_round%d", selfId.id(), round));
            stateWrite = startWrite(reservedSignedState, round, directory);
        }
        if (stateWrite != null) {
            completeWrite(stateWrite, round, directory);
        }

        request.finishedCallback().run();
    }

    @NonNull
    private static StateToDiskReason getReason(@NonNull final SignedState state) {
        return Optional.ofNullable(state.getStateToDiskReason()).orElse(UNKNOWN);
    }

    /**
     * Starts writing the signed state to the specified directory via {@link SignedStateFileWriter}. The caller keeps
     * the reservation, and must release it before completing the write with {@link #completeWrite}.
     *
     * @param reservedSignedState the reserved state to write
     * @param round               the round of the state
     * @param directory           the target directory for the state files
     * @return the started write, or {@code null} if it couldn't be started
     */
    @Nullable
    private StateWrite startWrite(
            @NonNull final ReservedSignedState reservedSignedState, final long round, @NonNull final Path directory) {
        try {
            return SignedStateFileWriter.startWritingSignedStateToDisk(
                    configuration,
                    fileSystemManager,
                    selfId,
                    directory,
                    getReason(reservedSignedState.get()),
                    reservedSignedState,
                    stateLifecycleManager);
        } catch (final Throwable e) {
            logWriteFailure(round, directory, e);
            return null;
        }
    }

    /**
     * Completes a write started by {@link #startWrite}, after the state is released.
     *
     * @param stateWrite the started write
     * @param round      the round of the state
     * @param directory  the target directory for the state files
     * @return {@code true} if the state was written successfully, {@code false} otherwise
     */
    private boolean completeWrite(
            @NonNull final StateWrite stateWrite, final long round, @NonNull final Path directory) {
        try (stateWrite) {
            stateWrite.complete();
            return true;
        } catch (final Throwable e) {
            logWriteFailure(round, directory, e);
            return false;
        }
    }

    private static void logWriteFailure(final long round, @NonNull final Path directory, @NonNull final Throwable e) {
        logger.error(
                EXCEPTION.getMarker(), "Unable to write signed state to disk for round {} to {}.", round, directory, e);
    }

    /**
     * Checks if the state has enough signatures to be written to disk. If it does not, it logs an error and increments
     * the appropriate metric.
     *
     * @param reservedState the state being written to disk
     */
    private void checkSignatures(@NonNull final SignedState reservedState) {
        // this is debug information for ticket #11422
        final long signingWeight1 = reservedState.getSigningWeight();
        final long totalWeight1 = RosterUtils.computeTotalWeight(reservedState.getRoster());
        if (reservedState.isComplete() || reservedState.isPcesRound()) {
            // state is complete, nothing to do
            // no signatures are generated for PCES rounds: https://github.com/hashgraph/hedera-services/issues/15229
            return;
        }
        stateSnapshotManagerMetrics.getTotalUnsignedDiskStatesMetric().increment();

        final long signingWeight2 = reservedState.getSigningWeight();
        final long totalWeight2 = RosterUtils.computeTotalWeight(reservedState.getRoster());

        // don't log an error if this is a freeze state. they are expected to lack signatures
        if (reservedState.isFreezeState()) {
            final double signingWeightPercent = (((double) reservedState.getSigningWeight())
                            / ((double) RosterUtils.computeTotalWeight(reservedState.getRoster())))
                    * 100.0;

            logger.info(
                    STATE_TO_DISK.getMarker(),
                    """
                            Freeze state written to disk for round {} was not fully signed. This is expected.
                            Collected signatures representing {}/{} ({}%) weight.
                            """,
                    reservedState.getRound(),
                    reservedState.getSigningWeight(),
                    RosterUtils.computeTotalWeight(reservedState.getRoster()),
                    signingWeightPercent);
        } else {
            final double signingWeight1Percent = (((double) signingWeight1) / ((double) totalWeight1)) * 100.0;
            final double signingWeight2Percent = (((double) signingWeight2) / ((double) totalWeight2)) * 100.0;

            logger.info(STATE_TO_DISK.getMarker(), new InsufficientSignaturesPayload(("""
                                    State written to disk for round %d did not have enough signatures.
                                    This log adds debug information for #11422.
                                    Pre-check weight: %d/%d (%f%%)  Post-check weight: %d/%d (%f%%)
                                    Pre-check threshold: %s   Post-check threshold: %s""".formatted(
                            reservedState.getRound(),
                            signingWeight1,
                            totalWeight1,
                            signingWeight1Percent,
                            signingWeight2,
                            totalWeight2,
                            signingWeight2Percent,
                            Threshold.SUPER_MAJORITY.isSatisfiedBy(signingWeight1, totalWeight1),
                            Threshold.SUPER_MAJORITY.isSatisfiedBy(signingWeight2, totalWeight2)))));
        }
    }

    /**
     * Get the directory for a particular signed state. This directory might not exist
     *
     * @param round the round number for the signed state
     * @return the File that represents the directory of the signed state for the particular round
     */
    @NonNull
    private Path getSignedStateDir(final long round) {
        return signedStateFilePath.getSignedStateDirectory(round);
    }

    /**
     * Purge old states on the disk.
     *
     * @return the consensus snapshot of the oldest state still on disk.
     */
    @Nullable
    private ConsensusSnapshot deleteOldStates() {
        final List<SavedStateInfo> savedStates = signedStateFilePath.getSavedStateFiles();

        // States are returned newest to oldest. So delete from the end of the list to delete the oldest states.
        int index = savedStates.size() - 1;
        final StateConfig stateConfig = configuration.getConfigData(StateConfig.class);
        for (; index >= stateConfig.signedStateDisk(); index--) {
            deleteState(savedStates.get(index).stateDirectory());
        }

        if (index < 0) {
            return null;
        }
        final SavedStateInfo oldestStateMetadata = savedStates.get(index);
        try {
            return getConsensusSnapshot(oldestStateMetadata.stateDirectory());
        } catch (final IOException | ParseException e) {
            logger.warn(
                    SIGNED_STATE.getMarker(),
                    "Unable to read {} file from round {} on disk - PCES for this round will be maintained "
                            + "until the next oldest state on disk has a readable consensus snapshot file.",
                    CONSENSUS_SNAPSHOT_FILE_NAME,
                    savedStates.get(index).metadata().round());
            return null;
        }
    }

    /**
     * Deletes a saved state from disk.
     * <p>
     * The state is first moved to the temporary directory, which is atomic, and then deleted there. Deleting a
     * directory tree is not atomic: if the node stopped part way through deleting the state in place, a partially
     * deleted state would be left among the saved states. Whatever is left in the temporary directory is removed
     * when the node starts.
     *
     * @param stateDirectory the directory of the saved state to delete
     */
    private void deleteState(@NonNull final Path stateDirectory) {
        logger.info(STATE_TO_DISK.getMarker(), "Deleting saved state {}", stateDirectory);
        try {
            final Path temporaryDirectory = fileSystemManager.resolveNewTemp();
            Files.move(stateDirectory, temporaryDirectory, ATOMIC_MOVE);
            deleteDirectory(temporaryDirectory);
        } catch (final IOException e) {
            logger.error(EXCEPTION.getMarker(), "Unable to delete saved state {}", stateDirectory, e);
        }
    }
}
