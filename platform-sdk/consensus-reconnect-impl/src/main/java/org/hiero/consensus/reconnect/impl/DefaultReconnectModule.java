// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.reconnect.impl;

import static com.swirlds.logging.legacy.LogMarker.EXCEPTION;

import com.hedera.hapi.node.state.roster.Roster;
import com.swirlds.base.time.Time;
import com.swirlds.config.api.Configuration;
import com.swirlds.platform.reconnect.ReconnectModule;
import com.swirlds.platform.state.ConsensusStateEventHandler;
import com.swirlds.platform.system.Platform;
import com.swirlds.state.StateLifecycleManager;
import com.swirlds.state.merkle.VirtualMapState;
import com.swirlds.virtualmap.VirtualMap;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.time.Duration;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hiero.base.concurrent.framework.config.CompositeThreadNameProvider;
import org.hiero.base.concurrent.framework.config.ThreadConfiguration;
import org.hiero.base.concurrent.manager.AdHocThreadManager;
import org.hiero.consensus.ConsensusLayerBuildingBlocks;
import org.hiero.consensus.main.model.NodeId;

/**
 * The default implementation of {@link ReconnectModule}.
 */
public class DefaultReconnectModule implements ReconnectModule {

    private static final Logger logger = LogManager.getLogger(DefaultReconnectModule.class);

    /**
     * Maximum time to wait for the reconnect controller thread to terminate when destroyed.
     */
    private static final Duration DESTROY_TIMEOUT = Duration.ofSeconds(30);

    @Nullable
    private ReconnectController reconnectController;

    @Nullable
    private Thread reconnectControllerThread;

    @Nullable
    private Thread shutdownHook;

    /**
     * {@inheritDoc}
     */
    @Override
    public synchronized void initialize(
            @NonNull final Configuration configuration,
            @NonNull final Time time,
            @NonNull final Roster activeRoster,
            @NonNull final ConsensusLayerBuildingBlocks buildingBlocks,
            @NonNull final Platform platform,
            @NonNull final StateLifecycleManager<VirtualMapState, VirtualMap> stateLifecycleManager,
            @NonNull final ConsensusStateEventHandler consensusStateEventHandler,
            @NonNull final NodeId selfId) {
        if (reconnectController != null) {
            throw new IllegalStateException("Already initialized");
        }

        final ReconnectCoordinator reconnectCoordinator = new ReconnectCoordinator(buildingBlocks);

        this.reconnectController = new ReconnectController(
                configuration,
                time,
                activeRoster,
                platform,
                reconnectCoordinator,
                stateLifecycleManager,
                buildingBlocks.savedStateController(),
                consensusStateEventHandler,
                buildingBlocks.reservedSignedStateResultPromise(),
                selfId,
                buildingBlocks.fallenBehindMonitor(),
                new DefaultSignedStateValidator());

        this.reconnectControllerThread = new ThreadConfiguration(AdHocThreadManager.getStaticThreadManager())
                .setSingleThreadName(CompositeThreadNameProvider.create("platform-core", "reconnectController"))
                .setRunnable(reconnectController)
                .build(true);

        // Stops the controller if the JVM exits without destroy() being called; destroy() deregisters it.
        this.shutdownHook = new Thread(this::destroy, "reconnect-shutdown");
        Runtime.getRuntime().addShutdownHook(shutdownHook);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public synchronized void destroy() {
        if (reconnectController == null || reconnectControllerThread == null || shutdownHook == null) {
            return;
        }
        final boolean calledByShutdownHook = Thread.currentThread() == shutdownHook;
        if (!calledByShutdownHook) {
            try {
                Runtime.getRuntime().removeShutdownHook(shutdownHook);
            } catch (final IllegalStateException ignored) {
                // the JVM is shutting down; the hook will find this module already destroyed
            }
        }
        reconnectController.stopReconnectLoop();
        reconnectControllerThread.interrupt();
        // The hook must not wait for the controller thread: that thread may be the one that called System.exit(),
        // which doesn't return until all shutdown hooks have finished.
        if (!calledByShutdownHook) {
            try {
                if (!reconnectControllerThread.join(DESTROY_TIMEOUT)) {
                    logger.error(EXCEPTION.getMarker(), "Reconnect controller thread did not terminate in time");
                }
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        reconnectController = null;
        reconnectControllerThread = null;
        shutdownHook = null;
    }
}
