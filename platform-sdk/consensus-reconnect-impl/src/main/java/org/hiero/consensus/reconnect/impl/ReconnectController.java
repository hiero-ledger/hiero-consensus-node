// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.reconnect.impl;

import static com.swirlds.logging.legacy.LogMarker.EXCEPTION;
import static com.swirlds.logging.legacy.LogMarker.RECONNECT;
import static com.swirlds.logging.legacy.LogMarker.STATE_HASH;
import static java.util.Objects.requireNonNull;
import static org.hiero.consensus.platformstate.PlatformStateUtils.creationSoftwareVersionOf;

import com.hedera.hapi.node.base.SemanticVersion;
import com.hedera.hapi.node.state.roster.Roster;
import com.swirlds.base.time.Time;
import com.swirlds.config.api.Configuration;
import com.swirlds.logging.legacy.payload.ReconnectFailurePayload;
import com.swirlds.logging.legacy.payload.ReconnectFailurePayload.CauseOfFailure;
import com.swirlds.platform.state.ConsensusStateEventHandler;
import com.swirlds.platform.system.InitTrigger;
import com.swirlds.platform.system.Platform;
import com.swirlds.state.State;
import com.swirlds.state.StateLifecycleManager;
import com.swirlds.state.merkle.VirtualMapState;
import com.swirlds.virtualmap.VirtualMap;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hiero.base.concurrent.BlockingResourceProvider;
import org.hiero.base.concurrent.locks.locked.LockedResource;
import org.hiero.base.concurrent.throttle.RateLimitedLogger;
import org.hiero.base.crypto.Hash;
import org.hiero.consensus.adapter.common.system.SystemExitCode;
import org.hiero.consensus.adapter.common.system.SystemExitUtils;
import org.hiero.consensus.gossip.ReservedSignedStateResult;
import org.hiero.consensus.main.model.NodeId;
import org.hiero.consensus.monitoring.FallenBehindMonitor;
import org.hiero.consensus.reconnect.config.ReconnectConfig;
import org.hiero.consensus.roster.RosterRetriever;
import org.hiero.consensus.state.SavedStateController;
import org.hiero.consensus.state.SignedStateFileReader;
import org.hiero.consensus.state.signed.SignedState;
import org.hiero.consensus.status.monitor.actions.FallenBehindAction;
import org.hiero.consensus.status.monitor.actions.ReconnectCompleteAction;

/**
 * Orchestrates the reconnect process when a node falls behind.
 *
 * <p>Once started the controller runs in a continuous loop, waiting for the node to fall behind, then attempting
 * to reconnect until successful or until configured thresholds are exceeded. Each reconnect attempt involves
 * preparing the current state, obtaining a new state from a peer, validating it, and loading it into
 * the platform components.
 *
 * <p>This class blocks the caller until the fall behind condition is detected.
 * Callers are responsible to call this in a separated thread.
 *
 * @see FallenBehindMonitor
 * @see BlockingResourceProvider
 */
public class ReconnectController implements Runnable {

    private static final Logger logger = LogManager.getLogger(ReconnectController.class);

    /**
     * How often a reconnect that waits for state snapshots checks whether the controller is stopped.
     */
    private static final Duration SNAPSHOT_WAIT_CHECK_INTERVAL = Duration.ofSeconds(1);

    /**
     * Writing a state's snapshot takes under a minute even for the largest states. A reconnect that has waited
     * longer than this for one is logged as a warning, since the write may be stuck.
     */
    private static final Duration SNAPSHOT_WAIT_WARNING_THRESHOLD = Duration.ofMinutes(2);

    private final Roster roster;
    private final SignedStateValidator signedStateValidator;
    private final Platform platform;
    private final Configuration configuration;
    private final ReconnectCoordinator reconnectCoordinator;
    private final StateLifecycleManager<VirtualMapState, VirtualMap> stateLifecycleManager;
    private final SavedStateController savedStateController;
    private final ConsensusStateEventHandler consensusStateEventHandler;
    private final BlockingResourceProvider<ReservedSignedStateResult> peerReservedSignedStateResultProvider;
    private final NodeId selfId;
    private final ReconnectConfig reconnectConfig;
    private final Time time;
    private final Instant startupTime;
    private final FallenBehindMonitor fallenBehindMonitor;
    private final AtomicBoolean run = new AtomicBoolean(true);
    /**
     * A rate limited logger for when a reconnect still waits for a state snapshot after
     * {@link #SNAPSHOT_WAIT_WARNING_THRESHOLD}.
     */
    private final RateLimitedLogger snapshotWaitWarningLogger;

    public ReconnectController(
            @NonNull final Configuration configuration,
            @NonNull final Time time,
            @NonNull final Roster roster,
            @NonNull final Platform platform,
            @NonNull final ReconnectCoordinator reconnectCoordinator,
            @NonNull final StateLifecycleManager<VirtualMapState, VirtualMap> stateLifecycleManager,
            @NonNull final SavedStateController savedStateController,
            @NonNull final ConsensusStateEventHandler consensusStateEventHandler,
            @NonNull final BlockingResourceProvider<ReservedSignedStateResult> peerReservedSignedStateResultProvider,
            @NonNull final NodeId selfId,
            @NonNull final FallenBehindMonitor fallenBehindMonitor,
            @NonNull final SignedStateValidator signedStateValidator) {
        this.roster = requireNonNull(roster);
        this.reconnectCoordinator = requireNonNull(reconnectCoordinator);
        this.peerReservedSignedStateResultProvider = requireNonNull(peerReservedSignedStateResultProvider);
        this.fallenBehindMonitor = requireNonNull(fallenBehindMonitor);
        this.signedStateValidator = requireNonNull(signedStateValidator);
        this.reconnectConfig = configuration.getConfigData(ReconnectConfig.class);
        this.platform = requireNonNull(platform);
        this.configuration = requireNonNull(configuration);
        this.stateLifecycleManager = requireNonNull(stateLifecycleManager);
        this.savedStateController = requireNonNull(savedStateController);
        this.consensusStateEventHandler = requireNonNull(consensusStateEventHandler);
        this.time = requireNonNull(time);
        this.selfId = selfId;
        this.startupTime = time.now();
        this.snapshotWaitWarningLogger = new RateLimitedLogger(logger, time, Duration.ofMinutes(1));
    }

    /**
     * Initiates graceful shutdown of the controller.
     * Does not guarantee stopping if the thread where the controller is running is blocked
     */
    public void stopReconnectLoop() {
        run.set(false);
    }

    /**
     * Once started, it manages the lifecycle of reconnection:
     * <ul>
     *   <li>Waits a notification of a fallen-behind condition via {@link FallenBehindMonitor}</li>
     *   <li>Coordinating platform state transitions during reconnect (BEHIND -> RECONNECT COMPLETE -> CHECKING)</li>
     *   <li>Operates the platform to prepare for reconnect ( pausing gossip, flush and clearing queues)</li>
     *   <li>Acquiring and validating signed states from peer nodes</li>
     *   <li>Loading the validated state into the platform</li>
     *   <li>Managing retry logic with configurable limits</li>
     * </ul>
     */
    @Override
    public void run() {
        logger.info(RECONNECT.getMarker(), "Starting the ReconnectController");
        try {
            while (run.get()) {
                fallenBehindMonitor.awaitFallenBehind(); // Block until the monitor notifies the node is behind
                exitIf();
                reconnectCoordinator.submitStatusAction(new FallenBehindAction());
                logger.info(RECONNECT.getMarker(), "Preparing for reconnect, stopping gossip");
                reconnectCoordinator.pauseGossip();
                fallenBehindMonitor.awaitGossipPaused();
                logger.info(RECONNECT.getMarker(), "Preparing for reconnect, start clearing queues");
                reconnectCoordinator.clear();
                logger.info(RECONNECT.getMarker(), "Queues have been cleared");

                final State currentState = stateLifecycleManager.getMutableState();
                currentState.getHash(); // hash the state
                int failedReconnectsInARow = 0;
                do {
                    if (!waitForStateSnapshots()) {
                        break; // the controller is stopped
                    }
                    final AttemptReconnectResult result = attemptReconnect(currentState);
                    if (result.success()) {
                        // reset the monitor to the initial state
                        fallenBehindMonitor.clear();
                        logger.info(RECONNECT.getMarker(), "Reconnect almost done resuming gossip");
                        reconnectCoordinator.resumeGossip();
                        break;
                    }
                    reconnectCoordinator.clear();
                    exitIfMaxRetriesOrWait(++failedReconnectsInARow, result.throwable());
                } while (run.get());
            }
        } catch (final RuntimeException e) {
            logger.error(
                    RECONNECT.getMarker(),
                    () -> new ReconnectFailurePayload(
                            "Unexpected error occurred while reconnecting", CauseOfFailure.ERROR),
                    e);
            // in the future we might want to consider a graceful shutdown hook instead of exitSystem
            SystemExitUtils.exitSystem(SystemExitCode.RECONNECT_FAILURE);
        } catch (final InterruptedException e) {
            if (run.get()) {
                logger.error(
                        RECONNECT.getMarker(),
                        () -> new ReconnectFailurePayload("Thread was interrupted unexpectedly", CauseOfFailure.ERROR),
                        e);
                Thread.currentThread().interrupt();
                // in the future we might want to consider a graceful shutdown hook instead of exitSystem
                SystemExitUtils.exitSystem(SystemExitCode.RECONNECT_FAILURE);
            }
        }
    }

    /**
     * Waits until no state snapshot is being written, before a reconnect attempt lets peers provide a state. A
     * snapshot may hold a copy of the state's in-memory indexes until it's written, and the learner makes another
     * copy. For large states, each copy takes tens of GiB, so both at once may not fit in memory. If the snapshot
     * is written without a copy, the learner's copy waits for it, while the teacher waits too. This happens when
     * the node falls behind again right after a reconnect, while the reconnect state is being written.
     *
     * <p>No peer starts a reconnect meanwhile, as peers can only provide a state while this controller waits for
     * one. The wait lasts for as long as a snapshot is in progress, since after any time limit the memory for
     * both copies may be needed again. If the write is stuck, the node can't write states either way, so a wait
     * longer than {@link #SNAPSHOT_WAIT_WARNING_THRESHOLD} is logged as a warning to make it visible.
     *
     * @return true if no snapshot is in progress anymore, false if the controller was stopped meanwhile
     * @throws InterruptedException if the thread is interrupted while waiting
     */
    private boolean waitForStateSnapshots() throws InterruptedException {
        Future<Void> snapshotsWritten = stateLifecycleManager.snapshotsWritten();
        if (snapshotsWritten.isDone()) {
            return run.get();
        }
        logger.info(RECONNECT.getMarker(), "Delaying the reconnect until no state snapshot is in progress");
        final long waitStart = time.nanoTime();
        while (run.get()) {
            if (snapshotsWritten.isDone()) {
                // Another snapshot may have started since the future was returned
                snapshotsWritten = stateLifecycleManager.snapshotsWritten();
                if (snapshotsWritten.isDone()) {
                    logger.info(
                            RECONNECT.getMarker(),
                            "No state snapshot is in progress anymore, resuming the reconnect after waiting {} ms",
                            Duration.ofNanos(time.nanoTime() - waitStart).toMillis());
                    return true;
                }
            }
            try {
                snapshotsWritten.get(SNAPSHOT_WAIT_CHECK_INTERVAL.toMillis(), TimeUnit.MILLISECONDS);
            } catch (final TimeoutException e) {
                final Duration waited = Duration.ofNanos(time.nanoTime() - waitStart);
                if (waited.compareTo(SNAPSHOT_WAIT_WARNING_THRESHOLD) >= 0) {
                    snapshotWaitWarningLogger.warn(
                            RECONNECT.getMarker(),
                            "The reconnect has been waiting for {} seconds for state snapshots to finish. A "
                                    + "snapshot may be stuck",
                            waited.toSeconds());
                }
            } catch (final ExecutionException e) {
                // Not expected: the future completes normally, also if a snapshot fails
            }
        }
        return false;
    }

    /** One reconnect attempt; returns true on success. */
    private AttemptReconnectResult attemptReconnect(@NonNull final State currentState) throws InterruptedException {
        // This is a direct connection with the protocols at Gossip component.
        // reservedStateResource is a blocking data structure that will provide a signed state from one of the peers
        // At the same time this code is evaluated, the ReconnectStateProtocol is being executed
        // which will select a peer to receive a state (only one from all the ones that reported we are behind)
        // Once the transferred is complete this peerReservedSignedStatePromise will be notified and this code will be
        // unblocked
        logger.info(RECONNECT.getMarker(), "Waiting for a state to be obtained from a peer");
        try (final LockedResource<ReservedSignedStateResult> reservedStateResource =
                        requireNonNull(peerReservedSignedStateResultProvider.waitForResource());
                final ReservedSignedStateResult result = requireNonNull(reservedStateResource.getResource())) {
            if (result.isError()) {
                return AttemptReconnectResult.error(requireNonNull(result.throwable()));
            }

            logger.info(RECONNECT.getMarker(), "A state was obtained from a peer");
            // We validate the data in the peer state relative to our current state
            final SignedStateValidationData data = new SignedStateValidationData(currentState, roster);
            SignedStateFileReader.registerServiceStates(
                    result.reservedSignedState().get());
            signedStateValidator.validate(result.reservedSignedState().get(), roster, data);
            logger.info(RECONNECT.getMarker(), "The state obtained from a peer was validated");
            loadState(result.reservedSignedState().get());
            // Notify any listeners that the reconnect has been completed
            reconnectCoordinator.sendReconnectCompleteNotification(
                    result.reservedSignedState().get());
            return AttemptReconnectResult.ok();
        } catch (final RuntimeException e) {
            return AttemptReconnectResult.error(e);
        }
    }

    /**
     * Loads the received signed state into the platform
     */
    private void loadState(@NonNull final SignedState signedState) {
        // the state was received, so now we load its data into different objects
        logger.info(STATE_HASH.getMarker(), "RECONNECT: loadState: reloading state");
        logger.debug(RECONNECT.getMarker(), "`loadState` : reloading state");
        final Hash reconnectHash = signedState.getState().getHash();
        final VirtualMapState state = signedState.getState();
        final SemanticVersion creationSoftwareVersion = creationSoftwareVersionOf(state);
        consensusStateEventHandler.onStateInitialized(state, platform, InitTrigger.RECONNECT, creationSoftwareVersion);

        if (!Objects.equals(signedState.getState().getHash(), reconnectHash)) {
            throw new IllegalStateException(
                    "State hash is not permitted to change during a reconnect init() call. Previous hash was "
                            + reconnectHash + ", new hash is "
                            + signedState.getState().getHash());
        }

        // Before attempting to load the state, verify that the platform roster matches the state roster.
        final long round = signedState.getRound();
        final Roster stateRoster = RosterRetriever.retrieveActive(state, round);
        if (!roster.equals(stateRoster)) {
            throw new IllegalStateException("Active roster and state-based roster do not contain the same nodes "
                    + " (activeRoster=" + Roster.JSON.toJSON(roster) + ") (stateRoster="
                    + Roster.JSON.toJSON(stateRoster) + ")");
        }

        stateLifecycleManager.initWithState(state);
        // kick off transition to RECONNECT_COMPLETE before beginning to save the reconnect state to disk
        // this guarantees that the platform status will be RECONNECT_COMPLETE before the state is saved
        reconnectCoordinator.submitStatusAction(new ReconnectCompleteAction(signedState.getRound()));
        savedStateController.reconnectStateReceived(signedState.reserve("savedStateController.reconnectStateReceived"));
        reconnectCoordinator.loadReconnectState(configuration, signedState);
    }

    /**
     * Kills the node if we reached the max reconnect retries, otherwise wait until minimumTimeBetweenReconnects
     */
    private void exitIfMaxRetriesOrWait(final int failedReconnectsInARow, final @Nullable Throwable throwable)
            throws InterruptedException {
        if (failedReconnectsInARow >= reconnectConfig.maximumReconnectFailuresBeforeShutdown()) {
            logger.error(
                    EXCEPTION.getMarker(),
                    () -> new ReconnectFailurePayload(
                            "Too many reconnect failures in a row (%s), killing node"
                                    .formatted(reconnectConfig.maximumReconnectFailuresBeforeShutdown()),
                            CauseOfFailure.ERROR),
                    throwable);
            SystemExitUtils.exitSystem(SystemExitCode.RECONNECT_FAILURE);
        } else {
            if (throwable != null) {
                logger.warn(
                        EXCEPTION.getMarker(),
                        () -> new ReconnectFailurePayload(
                                "Unexpected exception during reconnect", CauseOfFailure.ERROR),
                        throwable);
            }
            logger.info(
                    RECONNECT.getMarker(),
                    "Reconnect (try {} of {}) failed with error. Will try again after {}.",
                    failedReconnectsInARow,
                    reconnectConfig.maximumReconnectFailuresBeforeShutdown(),
                    reconnectConfig.minimumTimeBetweenReconnects());
            Thread.sleep(reconnectConfig.minimumTimeBetweenReconnects().toMillis());
        }
    }

    /**
     * Kills the node if the reconnect time window has elapsed.
     */
    private void exitIf() {
        if (!reconnectConfig.active()) {
            logger.error(
                    RECONNECT.getMarker(), "Node {} has fallen behind, reconnect is disabled, will die", selfId.id());
            SystemExitUtils.exitSystem(SystemExitCode.BEHIND_RECONNECT_DISABLED);
        } else if (reconnectConfig.reconnectWindowSeconds() >= 0
                && reconnectConfig.reconnectWindowSeconds()
                        < Duration.between(startupTime, time.now()).toSeconds()) {
            logger.error(
                    RECONNECT.getMarker(),
                    "Node {} has fallen behind, reconnect is disabled outside of time window, will die",
                    selfId.id());
            SystemExitUtils.exitSystem(SystemExitCode.RECONNECT_FAILURE);
        }
    }

    private record AttemptReconnectResult(
            boolean success, @Nullable Throwable throwable) {
        static AttemptReconnectResult ok() {
            return new AttemptReconnectResult(true, null);
        }

        static AttemptReconnectResult error(@NonNull final Throwable error) {
            return new AttemptReconnectResult(false, error);
        }
    }
}
