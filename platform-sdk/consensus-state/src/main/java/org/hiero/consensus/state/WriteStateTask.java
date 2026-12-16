// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.state;

import static com.swirlds.logging.legacy.LogMarker.STATE_TO_DISK;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.util.Objects.requireNonNull;
import static org.hiero.base.file.FileUtils.deleteDirectory;
import static org.hiero.base.file.FileUtils.throwIfFileExists;
import static org.hiero.consensus.platformstate.PlatformStateUtils.ancientThresholdOf;

import com.swirlds.config.api.Configuration;
import com.swirlds.logging.legacy.payload.StateSavedToDiskPayload;
import com.swirlds.state.StateLifecycleManager;
import com.swirlds.state.merkle.VirtualMapState;
import com.swirlds.virtualmap.VirtualMap;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hiero.base.file.FileSystemManager;
import org.hiero.consensus.main.model.NodeId;
import org.hiero.consensus.state.config.StateConfig;
import org.hiero.consensus.state.signed.ReservedSignedState;
import org.hiero.consensus.state.signed.SignedState;
import org.hiero.consensus.state.snapshot.StateToDiskReason;

/**
 * Writes a signed state to a new directory in two steps, so that the owner of the state's reservation can release it
 * between them:
 * <pre>{@code
 * try (final WriteStateTask writeStateTask = new WriteStateTask(...)) {
 *     try (reservedSignedState) {
 *         writeStateTask.start(reservedSignedState, directory, reason);
 *     }
 *     writeStateTask.complete();
 * }
 * }</pre>
 * If {@link StateConfig#saveStateAsync()} is enabled, the snapshot of a periodic state is created asynchronously by
 * {@code VirtualMap#flush}. A copy is only flushed once every reservation on it is released, so {@link #complete()}
 * would time out if the reservation were still held. Other snapshots are created synchronously by
 * {@link #start(ReservedSignedState, Path, StateToDiskReason)}.
 * <p>
 * The files are written to a temporary directory, which {@link #complete()} moves to the target directory, so that
 * directory only exists once it is complete. Closing a task that hasn't completed cancels the snapshot and deletes the
 * temporary directory. A task writes one state.
 */
public final class WriteStateTask implements AutoCloseable {

    private static final Logger logger = LogManager.getLogger(WriteStateTask.class);

    /** Needed by the writer for settingsUsed.txt and the PCES copy */
    private final Configuration configuration;
    /** See {@link StateConfig#saveStateAsync()} */
    private final boolean saveStateAsync;
    /** See {@link StateConfig#asyncSnapshotTimeout()} */
    private final long asyncSnapshotTimeout;

    private final FileSystemManager fileSystemManager;
    private final NodeId selfId;
    private final StateLifecycleManager<VirtualMapState, VirtualMap> stateLifecycleManager;

    // Read from the state by start(), so that complete() doesn't need the state
    private Path savedStateDirectory;
    private Path tmpDirectory;
    private long round;
    private boolean freezeState;
    private String reason;
    private long pcesLowerBound;
    /** The future of an asynchronous snapshot, or {@code null} if the snapshot was created by start(). */
    private Future<Void> snapshotFuture;

    private boolean completed;

    /**
     * Creates a task that writes one signed state.
     *
     * @param configuration         the platform configuration
     * @param fileSystemManager     the file system manager
     * @param selfId                the id of the platform, or {@code null} if no PCES files are copied
     * @param stateLifecycleManager the state lifecycle manager
     */
    public WriteStateTask(
            @NonNull final Configuration configuration,
            @NonNull final FileSystemManager fileSystemManager,
            @Nullable final NodeId selfId,
            @NonNull final StateLifecycleManager<VirtualMapState, VirtualMap> stateLifecycleManager) {
        this.configuration = requireNonNull(configuration);
        final StateConfig stateConfig = configuration.getConfigData(StateConfig.class);
        this.saveStateAsync = stateConfig.saveStateAsync();
        this.asyncSnapshotTimeout = stateConfig.asyncSnapshotTimeout();
        this.fileSystemManager = requireNonNull(fileSystemManager);
        this.selfId = selfId;
        this.stateLifecycleManager = requireNonNull(stateLifecycleManager);
    }

    /**
     * Writes the files that need the state to a temporary directory, and creates the state snapshot or, for an
     * asynchronous snapshot, requests it. The state must be reserved during this call. This method doesn't release the
     * reservation.
     *
     * @param reservedSignedState the reserved state to write
     * @param savedStateDirectory the directory where the state will be stored, which must not exist yet
     * @param stateToDiskReason   the reason the state is being written to disk
     * @throws IOException if the files or the snapshot can't be written
     */
    public void start(
            @NonNull final ReservedSignedState reservedSignedState,
            @NonNull final Path savedStateDirectory,
            @Nullable final StateToDiskReason stateToDiskReason)
            throws IOException {
        if (this.savedStateDirectory != null) {
            throw new IllegalStateException("The task has already been started");
        }
        final SignedState signedState = reservedSignedState.get();
        this.savedStateDirectory = requireNonNull(savedStateDirectory);
        this.round = signedState.getRound();
        this.freezeState = signedState.isFreezeState();
        this.reason = stateToDiskReason == null ? "UNKNOWN" : stateToDiskReason.toString();
        logger.info(
                STATE_TO_DISK.getMarker(),
                "Started writing round {} state to disk. Reason: {}, directory: {}",
                round,
                reason,
                savedStateDirectory);

        throwIfFileExists(savedStateDirectory);
        tmpDirectory = fileSystemManager.resolveNewTemp();
        Files.createDirectories(tmpDirectory);
        Files.createDirectories(savedStateDirectory.getParent());

        if (saveStateAsync && StateToDiskReason.PERIODIC_SNAPSHOT.equals(signedState.getStateToDiskReason())) {
            // Creating the snapshot asynchronously is the optimization which allows it to be created faster within
            // the `VirtualMap#flush`, because it is done without one extra data source snapshot as data source and
            // cache are already in place, so the only thing needed is an actual data source snapshot. Sync method
            // would be slower here, and it would block the VirtualPipeline until it is done, causing the backpressure.
            // This optimization applies only to PERIODIC_SNAPSHOT states. States saved for other reasons (e.g., freeze
            // states) may retain additional references and won't be destroyed, and thus flushed.
            // The snapshot is requested here, while the state is reserved: once it is released, the copy may be
            // flushed at any time, and a snapshot requested after that would never be created.
            pcesLowerBound = ancientThresholdOf(signedState.getState());
            SignedStateFileWriter.writeSnapshotSupplementalFiles(selfId, tmpDirectory, signedState, configuration);
            snapshotFuture = stateLifecycleManager.createSnapshotAsync(signedState.getState(), tmpDirectory);
        } else {
            SignedStateFileWriter.writeSignedStateFilesToDirectory(
                    configuration, fileSystemManager, selfId, tmpDirectory, reservedSignedState, stateLifecycleManager);
        }
    }

    /**
     * Waits for an asynchronous snapshot and copies the PCES files, then moves the written state to its directory.
     * Doesn't use the state, which may be released before this call. The PCES files are copied after the snapshot,
     * see {@link SignedStateFileWriter#writeSignedStateFilesToDirectory} for why.
     *
     * @throws IOException if the snapshot fails, times out, or is interrupted, or the files can't be written or moved
     */
    public void complete() throws IOException {
        if (tmpDirectory == null) {
            throw new IllegalStateException("The task hasn't been started");
        }
        if (completed) {
            throw new IllegalStateException("The task has already completed");
        }
        if (snapshotFuture != null) {
            awaitSnapshot();
            SignedStateFileWriter.copyPcesFiles(
                    selfId, tmpDirectory, configuration, fileSystemManager, pcesLowerBound, round);
        }
        // Move needs to be atomic to guarantee that the directory only exists when its contents are complete
        Files.move(tmpDirectory, savedStateDirectory, ATOMIC_MOVE);
        completed = true;

        logger.info(
                STATE_TO_DISK.getMarker(),
                () -> new StateSavedToDiskPayload(round, freezeState, reason, savedStateDirectory).toString());
    }

    private void awaitSnapshot() throws IOException {
        try {
            snapshotFuture.get(asyncSnapshotTimeout, TimeUnit.SECONDS);
        } catch (final TimeoutException e) {
            throw new IOException(
                    "Timed out after " + asyncSnapshotTimeout + " seconds waiting for the snapshot of round " + round,
                    e);
        } catch (final ExecutionException e) {
            throw new IOException("The snapshot of round " + round + " failed", e);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while waiting for the snapshot of round " + round, e);
        }
    }

    /**
     * If the task was started but hasn't completed, cancels the snapshot and deletes the temporary directory.
     */
    @Override
    public void close() {
        if (tmpDirectory == null || completed) {
            return;
        }
        if (snapshotFuture != null) {
            snapshotFuture.cancel(true);
        }
        try {
            deleteDirectory(tmpDirectory);
        } catch (final IOException e) {
            logger.warn(STATE_TO_DISK.getMarker(), "Unable to delete temporary directory {}", tmpDirectory, e);
        }
    }
}
