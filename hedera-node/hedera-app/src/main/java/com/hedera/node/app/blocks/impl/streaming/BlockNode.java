// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.blocks.impl.streaming;

import static java.util.Objects.requireNonNull;

import com.hedera.node.app.blocks.impl.streaming.ConnectionId.ConnectionType;
import com.hedera.node.app.blocks.impl.streaming.config.BlockNodeConfiguration;
import com.hedera.node.app.blocks.impl.streaming.config.BlockNodeEndpoint;
import com.hedera.node.config.ConfigProvider;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hiero.block.api.PublishStreamRequest.EndStream;

/**
 * Represents a single block node that can be used to send blocks to.
 */
public class BlockNode extends BlockStreamingBase {

    private static final Logger logger = LogManager.getLogger(BlockNode.class);

    /**
     * Marker for logging that indicates a value is missing
     */
    private static final String NIL = "-";
    /**
     * Marker for logging that indicates a value is inflight because the connection is still active.
     */
    private static final String IN_PROGRESS = "*";
    /**
     * Maximum number of connection history events to keep track of.
     */
    private static final int MAX_HISTORY_ENTRIES = 5;
    /**
     * The latest configuration associated with this block node.
     */
    private final AtomicReference<BlockNodeConfiguration> configurationRef = new AtomicReference<>();
    /**
     * Timestamp of when this block node exits cool down and is eligible for streaming to again.
     */
    private final AtomicReference<Instant> nodeCoolDownTimestampRef = new AtomicReference<>();
    /**
     * Timestamp of when this block node may be observed again, after its observing connections received too many
     * EndOfStream responses. Unlike the node cool down, it does not stop this block node from being streamed to.
     */
    private final AtomicReference<Instant> observerCoolDownTimestampRef = new AtomicReference<>();
    /**
     * Set of the most recent connections associated with this block node. This is for debugging purposes.
     */
    private final ConcurrentMap<ConnectionId, ConnectionHistory> connectionHistories = new ConcurrentHashMap<>();
    /**
     * If this block node is actively being streamed to, the associated connection will be referenced here.
     */
    private final AtomicReference<BlockNodeStreamingConnection> activeStreamingConnectionRef = new AtomicReference<>();
    /**
     * If this block node is actively being observed, the associated connection will be referenced here.
     */
    private final AtomicReference<BlockNodeObservingConnection> activeObservingConnectionRef = new AtomicReference<>();
    /**
     * Flag to indicate if this block node is "terminal" and thus is not eligible for streaming to. A node is in this
     * terminal state usually because it was removed from the block node configuration set and isn't a node we want
     * to stream to anymore.
     */
    private final AtomicBoolean isTerminated = new AtomicBoolean(false);
    /**
     * Reference to the global counter for tracking the number of active streaming connections from this consensus node.
     */
    private final AtomicInteger globalActiveStreamingConnectionCount;
    /**
     * Counter to track the number of local streaming connections active for this block node. Typically, this value will
     * always be 0 or 1, but there are cases where more connections may be active. For example, if this block node is
     * the only available node to stream to and the previous active connection reached its periodic/auto reset time
     * then the old connection will be closed while a new connection is established. If the old connection was closed at
     * a block boundary, it may take a little time for it to close, and thus two connections will be active.
     */
    private final AtomicInteger localActiveStreamingConnectionCount = new AtomicInteger(0);
    /**
     * Reference to the global counter for tracking the number of active streaming connections from this consensus node.
     */
    private final AtomicInteger globalActiveObservingConnectionCount;
    /**
     * Counter to track the number of local observing connections active for this block node. Typically, this value will
     * always be 0 or 1, but there are some cases where more connections may be active for a short period of time.
     */
    private final AtomicInteger localActiveObservingConnectionCount = new AtomicInteger(0);
    /**
     * Reference to statistics related to this block node.
     */
    private final BlockNodeStats stats;
    /**
     * Reference to the clock used any time-based operations. This is used for testing for better time control.
     */
    private final Clock clock;
    /**
     * Reference that holds the most recent wanted block based on block node server status API calls.
     */
    private final AtomicReference<WantedBlock> wantedBlockRef = new AtomicReference<>();
    /**
     * Guards the active connection references, the connection histories and the active connection counters, so a
     * connection's registration and its close are accounted for atomically.
     */
    private final Object connectionLock = new Object();

    /**
     * Simple data holder for a wanted block.
     *
     * @param blockNumber the block wanted
     * @param timestamp the timestamp when the wanted block was recorded
     */
    record WantedBlock(long blockNumber, Instant timestamp) {}

    /**
     * Creates a new block node instance.
     *
     * @param configProvider mechanism to access application config
     * @param configuration the configuration associated with this block node
     * @param globalActiveStreamingConnectionCount the global active connection counter
     * @param stats the block node stats for this block node
     */
    public BlockNode(
            @NonNull final ConfigProvider configProvider,
            @NonNull final BlockNodeConfiguration configuration,
            @NonNull final AtomicInteger globalActiveStreamingConnectionCount,
            @NonNull final AtomicInteger globalActiveObservingConnectionCount,
            @NonNull final BlockNodeStats stats) {
        this(
                configProvider,
                configuration,
                globalActiveStreamingConnectionCount,
                globalActiveObservingConnectionCount,
                stats,
                Clock.systemUTC());
    }

    /**
     * This constructor is for testing purposes only.
     */
    BlockNode(
            @NonNull final ConfigProvider configProvider,
            @NonNull final BlockNodeConfiguration configuration,
            @NonNull final AtomicInteger globalActiveStreamingConnectionCount,
            @NonNull final AtomicInteger globalActiveObservingConnectionCount,
            @NonNull final BlockNodeStats stats,
            @NonNull final Clock clock) {
        super(configProvider);
        this.configurationRef.set(requireNonNull(configuration, "Configuration is required"));
        this.globalActiveStreamingConnectionCount = requireNonNull(
                globalActiveStreamingConnectionCount, "Global active streaming connection counter is required");
        this.globalActiveObservingConnectionCount = requireNonNull(
                globalActiveObservingConnectionCount, "Global active observing connection counter is required");
        this.stats = requireNonNull(stats, "Block node stats is required");
        this.clock = requireNonNull(clock, "Clock is required");
    }

    /**
     * Writes information about this block node to the specified StringBuilder. Information such as basic configuration,
     * whether this node is a streaming candidate, and a history of the most recent connections will be included.
     *
     * @param sb the StringBuilder instance to append the information to
     */
    void writeInformation(@NonNull final StringBuilder sb) {
        requireNonNull(sb, "StringBuilder is required");
        final BlockNodeConfiguration configuration = configurationRef.get();
        final Instant nodeCoolDownTimestamp = nodeCoolDownTimestampRef.get();
        final Instant observerCoolDownTimestamp = observerCoolDownTimestampRef.get();
        final BlockNodeEndpoint streamingEndpoint = configuration.streamingEndpoint();

        sb.append("Block Node (");
        sb.append("host: ").append(streamingEndpoint.host());
        sb.append(", port: ").append(streamingEndpoint.port());
        sb.append(", priority: ").append(configuration.priority());
        sb.append(", isStreamingCandidate: ").append(isStreamingCandidate());
        sb.append(", isObservingCandidate: ").append(isObservingCandidate());
        sb.append(", coolDownTimestamp: ").append(nodeCoolDownTimestamp == null ? NIL : nodeCoolDownTimestamp);
        sb.append(", observerCoolDownTimestamp: ")
                .append(observerCoolDownTimestamp == null ? NIL : observerCoolDownTimestamp);
        sb.append(", activeStreamingConnections: ").append(localActiveStreamingConnectionCount);
        sb.append(", activeObservingConnections: ").append(localActiveObservingConnectionCount);
        sb.append(")\n  Connection History");

        if (connectionHistories.isEmpty()) {
            sb.append("\n    <none>");
        } else {
            final List<ConnectionHistory> sortedHistory = connectionHistories.values().stream()
                    .sorted(Comparator.comparing(ConnectionHistory::createTimestamp)
                            .reversed())
                    .toList();
            for (final ConnectionHistory history : sortedHistory) {
                final boolean isClosed = history.closeTimestamp != null;
                final StreamingConnectionStatistics connStats = history.connectionStatistics;

                // spotless:off
                sb.append("\n    ").append(history.connectionId).append(" => ");
                sb.append("created: ").append(history.createTimestamp);
                sb.append(", activated: ").append(history.activeTimestamp == null ? NIL : history.activeTimestamp);
                sb.append(", closed: ").append(isClosed ? history.closeTimestamp : IN_PROGRESS);
                sb.append(", duration: ").append(isClosed ? history.duration() : IN_PROGRESS);
                sb.append(", closeReason: ").append(isClosed ? history.closeReason : IN_PROGRESS);
                sb.append(", reqSendAttempts: ").append(connStats.numRequestSendAttempts()).append(isClosed ? "" : IN_PROGRESS);
                sb.append(", reqSendSuccesses: ").append(connStats.numRequestSendSuccesses()).append(isClosed ? "" : IN_PROGRESS);
                sb.append(", lastHeartbeat: ").append(connStats.lastHeartbeatMillis()).append(isClosed ? "" : IN_PROGRESS);
                sb.append(", numBlocksAcked: ").append(connStats.numBlocksAcked()).append(isClosed ? "" : IN_PROGRESS);
                sb.append(", lastBlockAcked: ").append(connStats.lastBlockAcked()).append(isClosed ? "" : IN_PROGRESS);

                if (ConnectionType.BLOCK_STREAMING == history.connectionId.type()) {
                    sb.append(", numBlocksSent: ").append(connStats.numBlocksSent()).append(isClosed ? "" : IN_PROGRESS);
                    sb.append(", lastBlockSent: ").append(connStats.lastBlockSent()).append(isClosed ? "" : IN_PROGRESS);
                }
                // spotless:on
            }
        }
    }

    /**
     * @return the block node stats associated with this block node
     */
    @NonNull
    BlockNodeStats stats() {
        return stats;
    }

    /**
     * @return the current configuration associated with this block node
     */
    @NonNull
    BlockNodeConfiguration configuration() {
        return configurationRef.get();
    }

    /**
     * Retrieves whether this block node may be streamed to with a new connection. If this block node is marked as
     * terminated, it is currently in cool down, or there is already an active connection, then this block node will
     * not be considered as a candidate to stream to. If this block node is currently an observer, it will be treated
     * as a candidate to stream to.
     *
     * @return true if this block node can be streamed to, else false
     */
    boolean isStreamingCandidate() {
        // the reference is read first because a close applies its cool-down before it clears the reference
        return !isTerminated.get() && activeStreamingConnectionRef.get() == null && !isNodeInCoolDown();
    }

    /**
     * Retrieves whether this block node may be used as an observer with a new connection. If this block node is marked
     * as terminated, currently in cool down (including the observer cool down), or there is already an active streaming
     * or observing connection, then this block node will not be considered as a candidate to observe.
     *
     * @return true if this block node can be used as an observer, else false
     */
    boolean isObservingCandidate() {
        // the references are read first, as in isStreamingCandidate
        return !isTerminated.get()
                && activeStreamingConnectionRef.get() == null
                && activeObservingConnectionRef.get() == null
                && !isNodeInCoolDown()
                && !isObserverInCoolDown();
    }

    /**
     * Updates the active configuration associated with this block node. If there is an active connection, the
     * connection will be closed at the next block boundary.
     *
     * @param configuration the new configuration to apply for this block node
     */
    void onConfigUpdate(@NonNull final BlockNodeConfiguration configuration) {
        configurationRef.set(requireNonNull(configuration, "Configuration is required"));
        nodeCoolDownTimestampRef.set(null);
        observerCoolDownTimestampRef.set(null);

        closeStreamingConnection(CloseReason.CONFIG_UPDATE);
        closeObservingConnection(CloseReason.CONFIG_UPDATE);
    }

    /**
     * Retrieves whether this block node can be removed from any tracking. If this block node is marked as terminated,
     * and it has no active connection, this block node can safely be removed.
     *
     * @return true if this block node instance can be safely removed, else false
     */
    boolean isRemovable() {
        return isTerminated.get()
                && activeStreamingConnectionRef.get() == null
                && activeObservingConnectionRef.get() == null;
    }

    /**
     * @return true if this block node was terminated and not revived since
     */
    boolean isTerminated() {
        return isTerminated.get();
    }

    /**
     * Makes this terminated block node eligible again with the specified configuration. Connections that are still
     * closing are left alone.
     *
     * @param configuration the configuration to apply for this block node
     */
    void onRevive(@NonNull final BlockNodeConfiguration configuration) {
        configurationRef.set(requireNonNull(configuration, "Configuration is required"));
        nodeCoolDownTimestampRef.set(null);
        observerCoolDownTimestampRef.set(null);
        isTerminated.set(false);
    }

    private void closeStreamingConnection(final CloseReason closeReason) {
        final BlockNodeStreamingConnection streamingConnection = activeStreamingConnectionRef.get();
        if (streamingConnection != null) {
            try {
                streamingConnection.closeAtBlockBoundary(closeReason);
            } catch (final Exception e) {
                logger.warn(
                        "[{}] Error while signaling streaming connection to close at the next block boundary - suppressing",
                        streamingConnection.connectionId(),
                        e);
            }
        }
    }

    private void closeObservingConnection(final CloseReason closeReason) {
        final BlockNodeObservingConnection observingConnection = activeObservingConnectionRef.get();
        if (observingConnection != null) {
            try {
                // we don't have enough context to pick an ideal EndStream code, so just default to RESET
                observingConnection.close(closeReason, true, EndStream.Code.RESET);
            } catch (final Exception e) {
                logger.warn(
                        "[{}] Error while signaling observing connection to close - suppressing",
                        observingConnection.connectionId(),
                        e);
            }
        }
    }

    /**
     * Closes the active connection associated with this block node, if one exists.
     *
     * @param closeReason the reason for closing the connection
     */
    void closeConnection(@NonNull final CloseReason closeReason) {
        closeStreamingConnection(closeReason);
        closeObservingConnection(closeReason);
    }

    /**
     * Marks this block node as being terminated - typically as the result of being removed from the block node
     * configuration set. If there is an active connection, it will be closed too.
     *
     * @param closeReason the reason to indicate why the active connection (if it exists) is being closed
     */
    void onTerminate(final CloseReason closeReason) {
        isTerminated.set(true);
        closeConnection(closeReason);
    }

    /**
     * Determines if this block node is actively in a cool down period. The cool down period is related to the most
     * recent closed connection and whether the reason why the connection was closed requires a cool down.
     *
     * @return true if this block node is currently in a cool down period, else false
     */
    private boolean isNodeInCoolDown() {
        final Instant nodeCoolDownTimestamp = nodeCoolDownTimestampRef.get();
        return nodeCoolDownTimestamp != null && nodeCoolDownTimestamp.isAfter(Instant.now(clock));
    }

    /**
     * @return true if this block node is currently in an observer cool down period, else false
     */
    private boolean isObserverInCoolDown() {
        final Instant observerCoolDownTimestamp = observerCoolDownTimestampRef.get();
        return observerCoolDownTimestamp != null && observerCoolDownTimestamp.isAfter(Instant.now(clock));
    }

    /**
     * Notifies that this block node has a connection that has become active. As a result of this, state such as active
     * connection counters will be incremented and a new connection history entry is created. Lastly, if there was an
     * existing active connection already associated with this block node, that connection will be closed.
     *
     * @param connection the new active connection associated to this block node
     */
    void onActive(@NonNull final BlockNodePublisherConnection connection) {
        requireNonNull(connection, "Connection is required");

        if (connection instanceof final BlockNodeStreamingConnection streamingConnection) {
            onActiveStreaming(streamingConnection);
        } else if (connection instanceof final BlockNodeObservingConnection observingConnection) {
            onActiveObserving(observingConnection);
        }

        synchronized (connectionLock) {
            pruneOldHistory();
        }
    }

    private void onActiveStreaming(final BlockNodeStreamingConnection connection) {
        final BlockNodeEndpoint endpoint = connection.configuration().streamingEndpoint();
        final BlockNodeStreamingConnection oldConnection;
        synchronized (connectionLock) {
            if (!registerActive(
                    connection, globalActiveStreamingConnectionCount, localActiveStreamingConnectionCount)) {
                logNotRegistered(endpoint, connection);
                return;
            }
            oldConnection = activeStreamingConnectionRef.getAndSet(connection);
        }

        if (oldConnection != null) {
            logger.info(
                    "[{}:{}] Block node has multiple active streaming connections (new: {}, old: {}); closing old connection",
                    endpoint.host(),
                    endpoint.port(),
                    connection.connectionId(),
                    oldConnection.connectionId());
            try {
                oldConnection.closeAtBlockBoundary(CloseReason.NEW_CONNECTION);
            } catch (final Exception e) {
                logger.warn("{} Failed to close old streaming connection - suppressing", oldConnection, e);
            }
        }
    }

    private void onActiveObserving(final BlockNodeObservingConnection connection) {
        final BlockNodeEndpoint endpoint = connection.configuration().streamingEndpoint();
        final BlockNodeObservingConnection oldConnection;
        synchronized (connectionLock) {
            if (!registerActive(
                    connection, globalActiveObservingConnectionCount, localActiveObservingConnectionCount)) {
                logNotRegistered(endpoint, connection);
                return;
            }
            oldConnection = activeObservingConnectionRef.getAndSet(connection);
        }

        if (oldConnection != null) {
            logger.info(
                    "[{}:{}] Block node has multiple active observing connections (new: {}, old: {}); closing old connection",
                    endpoint.host(),
                    endpoint.port(),
                    connection.connectionId(),
                    oldConnection.connectionId());
            try {
                oldConnection.close(CloseReason.NEW_CONNECTION, true, EndStream.Code.RESET);
            } catch (final Exception e) {
                logger.warn("{} Failed to close old observing connection - suppressing", oldConnection, e);
            }
        }
    }

    /**
     * Records the specified connection as active. Requires the connection lock.
     *
     * @return true if the connection was registered, false if it already closed or is already registered
     */
    private boolean registerActive(
            @NonNull final BlockNodePublisherConnection connection,
            @NonNull final AtomicInteger globalCounter,
            @NonNull final AtomicInteger localCounter) {
        if (connection.currentState() == ConnectionState.CLOSED
                || connectionHistories.containsKey(connection.connectionId())) {
            return false;
        }

        final ConnectionHistory connectionHistory = new ConnectionHistory(connection);
        connectionHistory.onActive(connection);
        connectionHistories.put(connectionHistory.connectionId, connectionHistory);
        globalCounter.incrementAndGet();
        localCounter.incrementAndGet();
        return true;
    }

    private void logNotRegistered(
            @NonNull final BlockNodeEndpoint endpoint, @NonNull final BlockNodePublisherConnection connection) {
        logger.warn(
                "[{}:{}] Connection ({}) is already closed or registered; not registering",
                endpoint.host(),
                endpoint.port(),
                connection.connectionId());
    }

    /**
     * Prune the connection history to remove old entries. Entries that indicate the connection has been closed are
     * eligible for being removed. In some cases, a connection may be delayed in closing (e.g. closing at a block
     * boundary that takes a bit to process) and as such we should avoid removing those entries prematurely.
     */
    private void pruneOldHistory() {
        if (connectionHistories.size() <= MAX_HISTORY_ENTRIES) {
            return;
        }

        // create a copy of the history map
        final SortedSet<ConnectionId> sortedIds = new TreeSet<>(Comparator.comparing(ConnectionId::sequenceNumber));
        sortedIds.addAll(connectionHistories.keySet());

        for (final ConnectionId id : sortedIds) {
            final ConnectionHistory entry = connectionHistories.get(id);
            if (entry.closeTimestamp != null) {
                // the connection history indicates closed, so we can safely remove this entry
                connectionHistories.remove(id, entry);
                final BlockNodeEndpoint endpoint = configuration().streamingEndpoint();
                logger.trace(
                        "[{}:{}] Connection (id: {}) removed from block node history",
                        endpoint.host(),
                        endpoint.port(),
                        id);
            }

            if (connectionHistories.size() <= MAX_HISTORY_ENTRIES) {
                break;
            }
        }
    }

    /**
     * Notifies that this block node has a connection that has been closed. As a result of this, state such as active
     * connection counters will be decremented and the history entry associated with the connection will be updated.
     * Lastly, if the reason the connection was closed requires a cool down, then the cool down timestamp will be
     * updated. The cool down also applies to a connection that was closed before it ever became active.
     *
     * @param connection the connection that was closed
     */
    void onClose(@NonNull final BlockNodePublisherConnection connection) {
        requireNonNull(connection, "Connection is required");

        final BlockNodeEndpoint endpoint = connection.configuration().streamingEndpoint();
        final ConnectionHistory connHistory;
        final CloseReason closeReason;
        synchronized (connectionLock) {
            // the cool-down goes on before the reference is cleared, so the node is never a candidate without it
            if (connection instanceof final BlockNodeStreamingConnection streamingConnection) {
                connHistory = recordClose(
                        connection, globalActiveStreamingConnectionCount, localActiveStreamingConnectionCount);
                closeReason = applyCloseCoolDown(connection, connHistory);
                activeStreamingConnectionRef.compareAndSet(streamingConnection, null);
            } else if (connection instanceof final BlockNodeObservingConnection observingConnection) {
                connHistory = recordClose(
                        connection, globalActiveObservingConnectionCount, localActiveObservingConnectionCount);
                closeReason = applyCloseCoolDown(connection, connHistory);
                activeObservingConnectionRef.compareAndSet(observingConnection, null);
            } else {
                return;
            }
        }

        if (connHistory == null) {
            // no history entry means the connection was never registered (e.g. it failed to initialize)
            logger.warn(
                    "[{}:{}] Connection ({}) was closed before it was registered (reason: {})",
                    endpoint.host(),
                    endpoint.port(),
                    connection.connectionId(),
                    closeReason);
        }
    }

    /**
     * Applies the cool-down required by the close reason of the specified connection. Requires the connection lock.
     *
     * @return the close reason of the connection
     */
    private @Nullable CloseReason applyCloseCoolDown(
            @NonNull final BlockNodePublisherConnection connection, @Nullable final ConnectionHistory connHistory) {
        final CloseReason closeReason = connHistory == null ? connection.closeReason() : connHistory.closeReason;
        if (closeReason != null && closeReason.isDeviantCloseReason()) {
            applyCoolDown(new DeviantConnectionClose(closeReason));
        }
        return closeReason;
    }

    /**
     * Records the close of the specified connection, decrementing the counters only for the close that ends its
     * registration. Requires the connection lock.
     *
     * @return the history entry of the connection, or null if it never became active
     */
    private @Nullable ConnectionHistory recordClose(
            @NonNull final BlockNodePublisherConnection connection,
            @NonNull final AtomicInteger globalCounter,
            @NonNull final AtomicInteger localCounter) {
        final ConnectionHistory connHistory = connectionHistories.get(connection.connectionId());
        // ConnectionHistory.onClose always records a reason, so a null reason means the entry is still counted
        if (connHistory != null && connHistory.closeReason == null) {
            globalCounter.decrementAndGet();
            localCounter.decrementAndGet();
            connHistory.onClose(connection);
        }
        return connHistory;
    }

    /**
     * Notifies that this block node has had a server status call made to it. If the block node was reachable, then the
     * wanted block is recorded. If the block node was not reachable, then the block node is put into a cool down.
     *
     * @param status the server status from the block node
     */
    void onServerStatusCheck(@NonNull final BlockNodeStatus status) {
        if (status.wasReachable()) {
            wantedBlockRef.set(new WantedBlock(status.nextExpectedBlock(), Instant.now(clock)));
        } else {
            applyCoolDown(new ServiceConnectionFailure());
        }
    }

    /**
     * Retrieve the wanted block based on the most recent server status check. If there is no status check, or if the
     * latest server status check was longer than 2 seconds old then -1 will be returned. In this case, the block node
     * should have the latest block produced by this consensus node streamed first. If there is an in-range status check
     * result, then the wanted block based on that check will be returned.
     *
     * @return the block number to initially stream with, else -1 if the latest block produced should be streamed
     */
    long wantedBlock() {
        final WantedBlock wantedBlock = wantedBlockRef.get();
        if (wantedBlock == null) {
            return -1L;
        }

        final long millis =
                Duration.between(wantedBlock.timestamp(), Instant.now(clock)).toMillis();
        final long wantedBlockExpirationMillis = bncConfig().wantedBlockExpirationMillis();

        if (millis > wantedBlockExpirationMillis) {
            return -1L;
        }

        return wantedBlock.blockNumber();
    }

    /**
     * Reason for why a cool down is being applied.
     */
    sealed interface CoolDownReason permits ServiceConnectionFailure, DeviantConnectionClose, BlockNodeOutOfRange {}

    /**
     * Indicates a cool down may be required since the block node has indicated that it is behind the consensus node.
     *
     * @param numBlocksBehind the number of blocks behind
     */
    record BlockNodeOutOfRange(long numBlocksBehind) implements CoolDownReason {}

    /**
     * Indicates a cool down is required due to a failure with service connections to the block node - e.g. timed out
     * waiting to get server status.
     */
    record ServiceConnectionFailure() implements CoolDownReason {}

    /**
     * Indicates a cool down is required due to a deviant (i.e. unexpected) streaming connection close - e.g. the
     * connection experienced a network error.
     *
     * @param closeReason
     */
    record DeviantConnectionClose(CloseReason closeReason) implements CoolDownReason {}

    /**
     * Applies a cool down to this block node.
     *
     * @param reason the reason for the cool down
     */
    void applyCoolDown(@NonNull final CoolDownReason reason) {
        // convert the raw percentage values to fractions: 50.0 -> .500
        final double behindLowThresholdPercent = bncConfig().numBlocksBehindLowThreshold() / 100.0D;
        final double behindHighThresholdPercent = bncConfig().numBlocksBehindHighThreshold() / 100.0D;
        final int maxBufferedBlocks = bufferConfig().maxBlocks();
        final long behindHighThreshold = Math.round(maxBufferedBlocks * behindHighThresholdPercent);
        final long behindLowThreshold = Math.round(maxBufferedBlocks * behindLowThresholdPercent);

        // spotless:off
        final CoolDownType coolDownType =
                switch (reason) {
                    case BlockNodeOutOfRange(final long numBlocksBehind) when numBlocksBehind >= behindHighThreshold -> CoolDownType.EXTENDED;
                    case BlockNodeOutOfRange(final long numBlocksBehind) when numBlocksBehind >= behindLowThreshold -> CoolDownType.BASIC;
                    case ServiceConnectionFailure() -> CoolDownType.BASIC;
                    case DeviantConnectionClose(final CloseReason closeReason) -> closeReason.coolDownType();
                    default -> CoolDownType.NONE;
                };
        // spotless:on

        final int coolDownSeconds = switch (coolDownType) {
            case BASIC -> bncConfig().basicNodeCoolDownSeconds();
            case EXTENDED -> bncConfig().extendedNodeCoolDownSeconds();
            default -> 0;
        };

        if (coolDownSeconds == 0) {
            return;
        }

        final Instant newCoolDownTimestamp = Instant.now(clock).plusSeconds(coolDownSeconds);
        final Instant actualCoolDownTimestamp = nodeCoolDownTimestampRef.updateAndGet(existingCoolDown -> {
            if (existingCoolDown == null || existingCoolDown.isBefore(newCoolDownTimestamp)) {
                return newCoolDownTimestamp;
            }

            return existingCoolDown;
        });

        if (!newCoolDownTimestamp.equals(actualCoolDownTimestamp)) {
            // there is another cool down active that extends beyond what this invocation wanted the cool down to be
            // leave the longer cool down in place
            logger.debug(
                    "A cool down with a later end is already exists (existing: {}, wanted: {}) - will not modify the cool down",
                    actualCoolDownTimestamp,
                    newCoolDownTimestamp);
            return;
        }

        final BlockNodeEndpoint endpoint = configuration().streamingEndpoint();

        logger.warn(
                "[{}:{}] Block node is in cool down until {} (reason: {})",
                endpoint.host(),
                endpoint.port(),
                actualCoolDownTimestamp,
                reason);
    }

    /**
     * Stops this block node from being selected as an observer for the extended cool down period, because its observing
     * connections received too many EndOfStream responses. Streaming to this block node is not affected.
     */
    void applyObserverCoolDown() {
        final int coolDownSeconds = bncConfig().extendedNodeCoolDownSeconds();
        if (coolDownSeconds == 0) {
            return;
        }

        final Instant newCoolDownTimestamp = Instant.now(clock).plusSeconds(coolDownSeconds);
        final Instant actualCoolDownTimestamp = observerCoolDownTimestampRef.updateAndGet(existing ->
                existing == null || existing.isBefore(newCoolDownTimestamp) ? newCoolDownTimestamp : existing);

        final BlockNodeEndpoint endpoint = configuration().streamingEndpoint();
        logger.warn(
                "[{}:{}] Block node will not be observed until {} (reason: too many EndOfStream responses on observing connections); streaming to it is not affected",
                endpoint.host(),
                endpoint.port(),
                actualCoolDownTimestamp);
    }

    /**
     * Simple data structure to track lifecycle events for a given connection.
     */
    static class ConnectionHistory {
        final ConnectionId connectionId;
        final Instant createTimestamp;
        final StreamingConnectionStatistics connectionStatistics;
        volatile Instant activeTimestamp;
        volatile Instant closeTimestamp;
        volatile CloseReason closeReason;

        ConnectionHistory(@NonNull final BlockNodePublisherConnection connection) {
            connectionId = connection.connectionId();
            createTimestamp = connection.createTimestamp();
            connectionStatistics = connection.connectionStatistics();
        }

        ConnectionHistory(
                final ConnectionId connectionId,
                final Instant createTimestamp,
                final Instant activeTimestamp,
                final Instant closeTimestamp,
                final CloseReason closeReason,
                final StreamingConnectionStatistics connectionStatistics) {
            this.connectionId = connectionId;
            this.createTimestamp = createTimestamp;
            this.activeTimestamp = activeTimestamp;
            this.closeTimestamp = closeTimestamp;
            this.closeReason = closeReason;
            this.connectionStatistics = connectionStatistics;
        }

        @NonNull
        Instant createTimestamp() {
            return createTimestamp;
        }

        /**
         * Updates the internal state to reflect that the specified connection has become active.
         *
         * @param connection the connection that has become active
         */
        void onActive(@NonNull final BlockNodePublisherConnection connection) {
            activeTimestamp = connection.activeTimestamp();
        }

        /**
         * Updates internal state to reflect the specified connection being closed. If the connection was closed without
         * a reason, the reason will be recorded as {@link CloseReason#UNKNOWN}.
         *
         * @param connection the connection that was closed
         */
        void onClose(@NonNull final BlockNodePublisherConnection connection) {
            closeTimestamp = connection.closeTimestamp();
            closeReason = connection.closeReason();
            if (closeReason == null) {
                final BlockNodeEndpoint endpoint = connection.configuration().streamingEndpoint();
                logger.warn(
                        "[{}:{}] Block node connection ({}) was closed without a close reason",
                        endpoint.host(),
                        endpoint.port(),
                        connection.connectionId());
                closeReason = CloseReason.UNKNOWN;
            }
        }

        /**
         * @return the duration of the connection assuming it was closed, else null
         */
        @Nullable
        Duration duration() {
            if (activeTimestamp == null || closeTimestamp == null) {
                return null;
            }

            return Duration.between(activeTimestamp, closeTimestamp);
        }
    }
}
