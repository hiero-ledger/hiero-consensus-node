// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.blocks.impl.streaming;

import static java.util.Objects.requireNonNull;

import com.hedera.hapi.block.internal.BufferedBlock;
import com.hedera.hapi.block.stream.BlockItem;
import com.hedera.hapi.node.base.Timestamp;
import com.hedera.node.app.blocks.impl.streaming.BlockBufferSaturationInfo.SaturationDetail;
import com.hedera.node.app.blocks.impl.streaming.config.BlockNodeEndpoint;
import com.hedera.node.app.blocks.impl.streaming.obs.BlockStreamingObs;
import com.hedera.node.app.metrics.BlockStreamMetrics;
import com.hedera.node.config.ConfigProvider;
import com.hedera.node.config.data.BlockBufferConfig;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.NavigableMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import javax.inject.Inject;
import javax.inject.Singleton;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Manages the state and lifecycle of blocks being streamed to block nodes.
 * This class is responsible for:
 * <ul>
 *     <li>Maintaining the block states in a buffer</li>
 *     <li>Handling backpressure when the buffer is saturated</li>
 *     <li>Pruning the buffer based on max buffer size and saturation</li>
 * </ul>
 */
@Singleton
public class BlockBufferService extends BlockStreamingBase {
    private static final Logger logger = LogManager.getLogger(BlockBufferService.class);
    private static final Duration DEFAULT_WORKER_INTERVAL = Duration.ofSeconds(1);
    private static final int DEFAULT_BUFFER_SIZE = 150;
    private static final long DEFAULT_BUFFER_BYTES = 15L * BlockStreamingUtils.GB_TO_BYTES; // 15 GB
    private static final long MIN_BUFFER_BYTES = 10L * BlockStreamingUtils.MB_TO_BYTES; // 10 MB
    private static final int DEFAULT_MAX_IN_PROGRESS_BLOCKS = 5;
    private static final BigDecimal ONE_HUNDRED = BigDecimal.valueOf(100);

    /**
     * Buffer that stores recent blocks. This buffer is unbounded, however it is technically capped because back
     * pressure will prevent blocks from being created. Generally speaking, the buffer should contain only blocks that
     * are recent (that are within the configured {@link BlockBufferConfig#maxBlocks() number}) and have yet to be
     * acknowledged. There may be cases where older blocks still exist in the buffer if they are unacknowledged, but
     * once they are acknowledged they will be pruned the next time {@link #openBlock(long)} is invoked.
     */
    private final ConcurrentMap<Long, BlockState> blockBuffer = new ConcurrentHashMap<>();

    /**
     * This tracks the earliest block number in the buffer.
     */
    private final AtomicLong earliestBlockNumber = new AtomicLong(Long.MIN_VALUE);
    /**
     * This tracks the latest (highest) block that has been closed.
     */
    private final AtomicLong lastBlockClosed = new AtomicLong(Long.MIN_VALUE);
    /**
     * This tracks the highest block number that has been acknowledged by the connected block node. This is kept
     * separately instead of individual acknowledgement tracking on a per-block basis because it is possible that after
     * a block node reconnects, it (being the block node) may have processed blocks from another consensus node that are
     * newer than the blocks processed by this consensus node.
     */
    private final AtomicLong highestAckedBlockNumber = new AtomicLong(Long.MIN_VALUE);
    /**
     * Guard to skip redundant concurrent persist operations. When a periodic persist and a freeze
     * persist overlap, the second one is skipped since the first is already writing the same data.
     */
    private final AtomicBoolean isPersistInProgress = new AtomicBoolean(false);
    /**
     * Executor that is used to schedule buffer pruning and triggering backpressure if needed.
     */
    private ScheduledExecutorService execSvc;
    /**
     * Global CompletableFuture reference that is used to apply backpressure via {@link #ensureNewBlocksPermitted()}. If
     * the completed future has a value of {@code true}, then it means that the buffer is no longer saturated and no
     * blocking/backpressure is needed. If the value is {@code false} then it means this future was completed but
     * another one took its place and backpressure is still enabled.
     */
    private final AtomicReference<CompletableFuture<Boolean>> backpressureCompletableFutureRef =
            new AtomicReference<>();
    /** Guards access to {@link #acknowledgementFutures}. */
    private final Object acknowledgementFuturesLock = new Object();

    /**
     * Futures waiting for the acknowledgement watermark to reach a given block number.
     */
    private final NavigableMap<Long, List<CompletableFuture<Void>>> acknowledgementFutures = new TreeMap<>();
    /**
     * The most recent produced block number (i.e. the last block to be opened). A value of -1 indicates that no blocks
     * have been open/produced yet.
     */
    private final AtomicLong lastProducedBlockNumber = new AtomicLong(-1);
    /**
     * Metrics API for block stream-specific metrics.
     */
    private final BlockStreamMetrics blockStreamMetrics;
    /**
     * The most recent buffer pruning result.
     */
    private final AtomicReference<PruneResult> lastPruningResultRef = new AtomicReference<>(PruneResult.NIL);
    /**
     * Flag indicating whether the buffer transitioned from fully saturated to not, but we are still waiting to reach
     * the recovery threshold.
     */
    private boolean awaitingRecovery = false;
    /**
     * Utility for managing reading and writing block buffer to disk.
     */
    private final BlockBufferIO bufferIO;
    /**
     * Flag indicating if the buffer service has been started.
     */
    private final AtomicBoolean isStarted = new AtomicBoolean(false);
    /**
     * Low-level observability mechanism for block streaming.
     */
    private final BlockStreamingObs streamingObs;
    /**
     * Tracks the amount of data (in bytes) held by the block buffer in memory. This value represents the serialized
     * data and does not include any overhead of things like the ConcurrentMap or overhead related to sending the block
     * data to a block node or persisting on disk.
     */
    private final LongAdder bufferSizeInBytes = new LongAdder();
    /**
     * The most recent parsed value for the {@link BlockBufferConfig#maxBytes()} configuration.
     */
    private final AtomicReference<BufferMaxBytes> bufferMaxBytesRef =
            new AtomicReference<>(new BufferMaxBytes("*", DEFAULT_BUFFER_BYTES));
    /**
     * Tracks the highest block acknowledged by each block node.
     */
    private final ConcurrentMap<BlockNodeEndpoint, BlockNodeAckWatermark> highestAcknowledgementByBlockNode =
            new ConcurrentHashMap<>();

    private record BlockNodeAckWatermark(
            AtomicLong watermark, AtomicReference<Instant> ackTimestamp, AtomicReference<Instant> expirationTimestamp) {
        BlockNodeAckWatermark() {
            this(new AtomicLong(-1), new AtomicReference<>(), new AtomicReference<>());
        }
    }

    /**
     * Creates a new BlockBufferService with the given configuration.
     *
     * @param configProvider the configuration provider
     * @param blockStreamMetrics metrics factory for monitoring block streaming
     */
    @Inject
    public BlockBufferService(
            @NonNull final ConfigProvider configProvider,
            @NonNull final BlockStreamMetrics blockStreamMetrics,
            @NonNull final BlockStreamingObs streamingObs) {
        super(configProvider);
        this.blockStreamMetrics = requireNonNull(blockStreamMetrics);
        this.streamingObs = requireNonNull(streamingObs);
        this.bufferIO =
                new BlockBufferIO(bufferConfig().bufferDirectory(), bsConfig().maxReadDepth());
    }

    /**
     * @return the most recent block buffer check result
     */
    public @Nullable BlockBufferSaturationInfo latestBufferSaturationInfo() {
        final PruneResult latestResult = lastPruningResultRef.get();

        if (latestResult == null) {
            return null;
        }
        return latestResult.saturationInfo;
    }

    /**
     * If block streaming is enabled, then this method will attempt to load the latest buffer from disk and start the
     * background worker thread. Calling this method multiple times on the same instance will do nothing.
     */
    public void start() {
        start(isStreamingEnabled());
    }

    /**
     * Starts the buffer service if the caller has determined that streaming to block nodes is enabled, without
     * consulting the current configuration for that decision.
     *
     * @param streamingEnabled whether streaming to block nodes is enabled
     */
    public void start(final boolean streamingEnabled) {
        if (!streamingEnabled || !isStarted.compareAndSet(false, true)) {
            return;
        }

        // a persist during the restore would save a partial buffer and delete the complete copy on disk
        while (!isPersistInProgress.compareAndSet(false, true)) {
            Thread.onSpinWait();
        }

        // Initialize buffer and start worker thread if streaming is enabled
        try {
            loadBufferFromDisk();
        } catch (final RuntimeException e) {
            // Restoring the buffer is best-effort; a failure must not stop the worker from being scheduled
            logger.error("Failed to restore block buffer from disk; continuing startup", e);
        } finally {
            isPersistInProgress.set(false);
        }

        execSvc = Executors.newSingleThreadScheduledExecutor();
        scheduleNextWorkerTask();
    }

    /**
     * Returns whether this service is started. The service is started and shut down only for a streaming decision that
     * is final (the configuration at startup, or a committed writer mode), so this is what opening a block, adding an
     * item and closing a block follow.
     *
     * @return true if the service is started, else false
     */
    public boolean isStarted() {
        return isStarted.get();
    }

    /**
     * Shuts down the block buffer service and its associated resources.
     * This terminates the executor service.
     */
    public void shutdown() {
        if (!isStarted.compareAndSet(true, false)) {
            // buffer already shutdown
            return;
        }

        logger.info("Shutting down block buffer service...");

        // on shutdown, attempt to persist the buffer
        persistBufferImpl();

        // stop the background task from running
        execSvc.shutdownNow();
        // since the pruning task is no longer running, free up the buffer
        blockBuffer.clear();
        // if back pressure was enabled, disable it during shutdown
        disableBackPressure();
        // clear metadata
        highestAckedBlockNumber.set(Long.MIN_VALUE);
        highestAcknowledgementByBlockNode.clear();
        lastProducedBlockNumber.set(-1);
        lastBlockClosed.set(Long.MIN_VALUE);
        earliestBlockNumber.set(Long.MIN_VALUE);
        lastPruningResultRef.set(PruneResult.NIL);
        bufferSizeInBytes.reset();
        awaitingRecovery = false;
        completeAcknowledgementFuturesExceptionally(
                new IllegalStateException("Block buffer service shut down before acknowledgement completed"));

        logger.info("Block buffer service shutdown complete");
    }

    /**
     * @return the interval in which the block buffer periodic operations will be invoked
     */
    private Duration workerTaskInterval() {
        final Duration interval = bufferConfig().workerInterval();
        if (interval.isNegative() || interval.isZero()) {
            return DEFAULT_WORKER_INTERVAL;
        } else {
            return interval;
        }
    }

    /**
     * @return the configured maximum number of in-progress blocks allowed
     */
    private int maxInProgressBlocks() {
        final int maxInProgressBlocks = bufferConfig().maxInProgressBlocks();
        return maxInProgressBlocks <= 1 ? DEFAULT_MAX_IN_PROGRESS_BLOCKS : maxInProgressBlocks;
    }

    /**
     * @return the configured maximum number of buffered blocks
     */
    private int maxBufferedBlocks() {
        final int maxBufferedBlocks = bufferConfig().maxBlocks();
        return maxBufferedBlocks <= 0 ? DEFAULT_BUFFER_SIZE : maxBufferedBlocks;
    }

    /**
     * @return the configured maximum number of bytes the buffer can consume
     */
    private long maxBufferedBytes() {
        final String rawMaxBytes = bufferConfig().maxBytes();
        final BufferMaxBytes maxBytes = bufferMaxBytesRef.get();

        if (maxBytes.raw.equals(rawMaxBytes)) {
            // config is unchanged, no need to parse the config value again
            return maxBytes.bytes;
        }

        if (rawMaxBytes == null || rawMaxBytes.isBlank()) {
            return DEFAULT_BUFFER_BYTES;
        }

        final long bytes = BlockStreamingUtils.parseToBytes(rawMaxBytes);

        if (bytes == -1) {
            logger.warn(
                    "Configured max buffer size in bytes (input: '{}') is not valid; defaulting to max size of {} bytes",
                    rawMaxBytes,
                    DEFAULT_BUFFER_BYTES);
            bufferMaxBytesRef.compareAndSet(maxBytes, new BufferMaxBytes(rawMaxBytes, DEFAULT_BUFFER_BYTES));
        } else if (bytes < MIN_BUFFER_BYTES) {
            logger.warn(
                    "Configured max buffer size in bytes (input: '{}' -> {} bytes) is below minimum size (min: {} bytes); defaulting to {} bytes",
                    rawMaxBytes,
                    bytes,
                    MIN_BUFFER_BYTES,
                    MIN_BUFFER_BYTES);
            bufferMaxBytesRef.compareAndSet(maxBytes, new BufferMaxBytes(rawMaxBytes, MIN_BUFFER_BYTES));
        } else {
            bufferMaxBytesRef.compareAndSet(maxBytes, new BufferMaxBytes(rawMaxBytes, bytes));
            logger.debug("Successfully parsed max buffer size (input: '{}', result: {} bytes)", rawMaxBytes, bytes);
        }

        return bufferMaxBytesRef.get().bytes();
    }

    /**
     * @return the buffer saturation level that once exceeded, proactive measures (i.e. switching block nodes) will be
     * taken to attempt buffery recovery
     */
    private double actionStageThreshold() {
        final double threshold = bufferConfig().actionStageThreshold();
        return Math.max(0.0D, threshold);
    }

    /**
     * @return the level of buffer saturation that needs to be achieved after back pressure is enabled before it will be
     * disabled. For example, if the threshold is 60.0, then once back pressure is engaged
     */
    private double recoveryThreshold() {
        final double threshold = bufferConfig().recoveryThreshold();
        return Math.max(0.0D, threshold);
    }

    /**
     * Opens a new block for streaming with the given block number. Creates a new BlockState, adds it to the buffer,
     * and notifies block nodes if streaming is enabled. This will also attempt to prune older blocks from the buffer.
     *
     * @param blockNumber the block number
     * @throws IllegalArgumentException if the block number is negative
     */
    public void openBlock(final long blockNumber) {
        if (!isStarted.get()) {
            return;
        }
        logger.debug("Opening block: {}", blockNumber);

        if (blockNumber < 0) {
            throw new IllegalArgumentException("Block number must be non-negative");
        }

        final BlockState existingBlock = blockBuffer.get(blockNumber);
        if (existingBlock != null && existingBlock.isClosed()) {
            logger.debug("Block {} is already open and its closed; ignoring open request", blockNumber);
            return;
        }

        // Create a new block state
        final long blockPeriodMillis = bsConfig().blockPeriod().toMillis();
        final BlockState blockState = new BlockState(blockNumber, blockPeriodMillis);
        streamingObs.onBlockOpen(blockNumber);
        blockBuffer.put(blockNumber, blockState);
        // update the earliest block number if this is the first block or lower than current earliest
        earliestBlockNumber.updateAndGet(
                current -> current == Long.MIN_VALUE ? blockNumber : Math.min(current, blockNumber));
        lastProducedBlockNumber.updateAndGet(old -> Math.max(old, blockNumber));
        blockStreamMetrics.recordLatestBlockOpened(blockNumber);
        blockStreamMetrics.recordBlockOpened();
    }

    /**
     * Adds a new block item, in its serialized form, to the streaming queue for the specified block.
     *
     * @param blockNumber the block number to add the block item to
     * @param serializedItem the full serialized bytes of the block item to add
     * @param itemType the type of the block item being added
     * @throws IllegalStateException if no block is currently open
     */
    public void addItem(
            final long blockNumber,
            @NonNull final Bytes serializedItem,
            @NonNull final BlockItem.ItemOneOfType itemType) {
        if (!isStarted.get()) {
            return;
        }
        requireNonNull(serializedItem, "serializedItem must not be null");
        requireNonNull(itemType, "itemType must not be null");
        final BlockState blockState = getBlockState(blockNumber);
        if (blockState == null || blockState.isClosed()) {
            return;
        }

        final long sizeInBytes = serializedItem.length();
        bufferSizeInBytes.add(sizeInBytes);
        blockStreamMetrics.recordBlockItemBytes(sizeInBytes);
        final int itemIndex = blockState.addSerializedItem(serializedItem, itemType);

        if (itemIndex != -1) {
            streamingObs.onBlockItemAdd(
                    blockNumber,
                    itemIndex,
                    (int) serializedItem.length(),
                    itemType == BlockItem.ItemOneOfType.BLOCK_PROOF);
        }
    }

    /**
     * Closes the current block and marks it as complete.
     * @param blockNumber the block number
     * @throws IllegalStateException if no block is currently open
     */
    public void closeBlock(final long blockNumber) {
        if (!isStarted.get()) {
            return;
        }

        final BlockState blockState = getBlockState(blockNumber);
        if (blockState == null || blockState.isClosed()) {
            return;
        }

        streamingObs.onBlockClose(blockNumber);

        blockStreamMetrics.recordBlockClosed();
        blockStreamMetrics.recordBlockItemsPerBlock(blockState.itemCount());
        blockStreamMetrics.recordBlockBytes(blockState.sizeBytes());
        blockState.closeBlock();
        lastBlockClosed.updateAndGet(old -> Math.max(old, blockNumber));
    }

    /**
     * Gets the block state for the given block number.
     *
     * @param blockNumber the block number
     * @return the block state, or null if no block state exists for the given block number
     */
    public @Nullable BlockState getBlockState(final long blockNumber) {
        final BlockState block = blockBuffer.get(blockNumber);

        if (block == null && blockNumber <= lastProducedBlockNumber.get()) {
            blockStreamMetrics.recordBlockMissing();
        }

        return block;
    }

    /**
     * Retrieves if the specified block has been marked as acknowledged.
     *
     * @param blockNumber the block to check
     * @return true if the block has been acknowledged, else false
     * @throws IllegalArgumentException if the specified block is not found
     */
    public boolean isAcked(final long blockNumber) {
        return highestAckedBlockNumber.get() >= blockNumber;
    }

    /**
     * Returns a future that completes when all blocks up to and including the given block number have been acknowledged
     * by a block node.
     *
     * @param blockNumber the block number to wait for
     * @return a future that completes when the acknowledgement watermark reaches the block number
     */
    public @NonNull CompletableFuture<Void> acknowledgedThroughFuture(final long blockNumber) {
        if (getHighestAckedBlockNumber() >= blockNumber) {
            return CompletableFuture.completedFuture(null);
        }

        final CompletableFuture<Void> future = new CompletableFuture<>();
        synchronized (acknowledgementFuturesLock) {
            if (getHighestAckedBlockNumber() >= blockNumber) {
                return CompletableFuture.completedFuture(null);
            }
            acknowledgementFutures
                    .computeIfAbsent(blockNumber, ignore -> new ArrayList<>())
                    .add(future);
        }
        return future;
    }

    /**
     * Notifies the block buffer that the specified block node has disconnected.
     *
     * @param blockNodeEndpoint the block node that disconnected
     */
    public void notifyBlockNodeDisconnected(@NonNull final BlockNodeEndpoint blockNodeEndpoint) {
        requireNonNull(blockNodeEndpoint);

        final BlockNodeAckWatermark blockNodeAckWatermark = highestAcknowledgementByBlockNode.get(blockNodeEndpoint);
        if (blockNodeAckWatermark == null) {
            return;
        }

        // set the acknowledgement expiration to be N seconds into the future
        final int expirationSeconds = bufferConfig().disconnectedBlockNodeAckExpirationSeconds();
        final Instant expiration = Instant.now().plusSeconds(expirationSeconds);
        final Instant preExistingExpiration = blockNodeAckWatermark.expirationTimestamp.get();
        final Instant lastAckTimestamp = blockNodeAckWatermark.ackTimestamp.get();

        if (lastAckTimestamp == null
                || (preExistingExpiration != null && preExistingExpiration.isAfter(lastAckTimestamp))) {
            // don't reset the expiration since there are no new ACKs since the last expiration
            logger.trace(
                    "Block node ({}) disconnected; no new acknowledgements received since last disconnect therefore acknowledgement expiration will not be extended",
                    blockNodeEndpoint);
        } else {
            logger.info(
                    "Block node ({}) disconnected; acknowledgements will expire after {} unless the node reconnects and acknowledges another block",
                    blockNodeEndpoint,
                    expiration);
            blockNodeAckWatermark.expirationTimestamp.set(Instant.now().plusSeconds(expirationSeconds));
        }
    }

    /**
     * Records an acknowledgement for the given block, from the specified block node. A block will only be considered
     * truly acknowledged if the number of unique block nodes that have acknowledged the block meets the minimum
     * threshold.
     *
     * @param blockNumber the block being acknowledged
     * @param blockNodeEndpoint the origin (i.e. block node) of the acknowledgement
     * @return the latest highest acknowledged block, which may or may not be the block being acknowledged when this
     * method was invoked
     */
    public long acknowledgeBlock(final long blockNumber, @NonNull final BlockNodeEndpoint blockNodeEndpoint) {
        requireNonNull(blockNodeEndpoint);

        if (!isStreamingEnabled() || !isStarted.get()) {
            return getHighestAckedBlockNumber();
        }

        final BlockNodeAckWatermark blockNodeAckWatermark =
                highestAcknowledgementByBlockNode.computeIfAbsent(blockNodeEndpoint, _ -> new BlockNodeAckWatermark());
        blockNodeAckWatermark.watermark.updateAndGet(current -> Math.max(current, blockNumber));
        blockNodeAckWatermark.ackTimestamp.set(Instant.now());

        blockNodeAckWatermark.expirationTimestamp.set(null); // clear any expiration for this block node

        final int minAcknowledgementsRequired = bufferConfig().minAcksRequiredPerBlock();

        if (minAcknowledgementsRequired == 1) {
            // fast path: only one ack is required so we can jump to updating the high watermark and exit early
            return updateAcknowledgementHighWatermark(blockNumber);
        }

        /*
        Since the number of required acknowledgements is more than one, we need to figure out what our new high
        watermark is. Block nodes also use an internal high watermark for tracking which blocks they have verified and
        acknowledged. This means that the acknowledgements we received from different block nodes could all be
        different. For example, let's assume we require two ACKs for a block, and we have four block nodes that have
        sent us the following acknowledgements:
        BN 1 - ACK'ed block 15
        BN 2 - ACK'ed block 17
        BN 3 - ACK'ed block 16
        BN 4 - ACK'ed block 19

        Given this arrangement of acknowledgements and a minimum requirement of two acknowledgements per block, block 17
        has become the new acknowledgement high watermark for this consensus node. This is because block 17 is the
        highest block acknowledged across at least two block nodes.

        Visually this looks like:
                       19+
                       18~
             17+       17~  <---- new ACK high watermark for this CN
             16~  16+  16~
        15+  15~  15~  15~
        BN1  BN2  BN3  BN4
        + = explicit ACK, ~ = implicit ACK
         */

        // to determine the new watermark, fetch the highest N acknowledgement received where N is the minimum number of
        // acknowledgements required
        final List<Long> orderedBlockAcks = new ArrayList<>(highestAcknowledgementByBlockNode.size());
        final Instant now = Instant.now();
        highestAcknowledgementByBlockNode.forEach((endpoint, ackWatermark) -> {
            final Instant expirationTimestamp = ackWatermark.expirationTimestamp.get();
            if (expirationTimestamp != null && expirationTimestamp.isBefore(now)) {
                logger.trace(
                        "Latest acknowledgement ({}) from block node ({}) has expired at {}; ignoring",
                        ackWatermark.watermark.get(),
                        endpoint,
                        expirationTimestamp);
            } else {
                orderedBlockAcks.add(ackWatermark.watermark.get());
            }
        });
        orderedBlockAcks.sort(Collections.reverseOrder()); // sort by descending order

        if (orderedBlockAcks.size() < minAcknowledgementsRequired) {
            logger.warn(
                    "Not enough unique acknowledgements received to reach block acknowledgement threshold (received: {}, threshold: {})",
                    orderedBlockAcks.size(),
                    minAcknowledgementsRequired);
            return getHighestAckedBlockNumber();
        }

        final long pendingAcknowledgementHighWatermark = orderedBlockAcks.get(minAcknowledgementsRequired - 1);
        return updateAcknowledgementHighWatermark(pendingAcknowledgementHighWatermark);
    }

    /**
     * Updates the acknowledgement high watermark to the specified block number, if the specified block number is higher
     * than the current watermark.
     *
     * @param blockNumber the block to maybe set as the newest acknowledgement high watermark
     * @return the latest acknowledgement high watermark
     */
    private long updateAcknowledgementHighWatermark(final long blockNumber) {
        final long prevHighestBlock = highestAckedBlockNumber.getAndUpdate(current -> Math.max(current, blockNumber));
        final long latestHighestBlock = highestAckedBlockNumber.get();

        if (prevHighestBlock == latestHighestBlock) {
            // there was no change in the high watermark; this is likely because either another acknowledgement
            // for the same block has already moved the high watermark up, or because the block attempting to be set
            // as the new watermark is an older block than what the current highest watermark is already set to
            return getHighestAckedBlockNumber();
        }

        logger.trace("Block acknowledgement high watermark is now at block {}", latestHighestBlock);

        // only walk the newly-acked range; clamp it to the earliest buffered block so the walk stays bounded on the
        // first ack (previousHighest == MIN_VALUE) and does not depend on buffer contents for termination, so an
        // ack for an already-pruned block still marks the rest of the range
        final long earliest = earliestBlockNumber.get();
        if (earliest != Long.MIN_VALUE) {
            final long highestToMark = Math.min(latestHighestBlock, lastProducedBlockNumber.get());
            final long lowestToMark = Math.max(prevHighestBlock + 1, earliest);
            for (long blockNum = highestToMark; blockNum >= lowestToMark; --blockNum) {
                streamingObs.onBlockAcknowledge(blockNum);
            }
        }

        blockStreamMetrics.recordLatestBlockAcked(latestHighestBlock);
        completeAcknowledgementFutures(latestHighestBlock);

        return getHighestAckedBlockNumber();
    }

    /**
     * Acknowledges the specified block without checking if enough acknowledgements were received. This method is only
     * meant for use when replaying persisted blocks. Live acknowledgements should NEVER use this method.
     *
     * @param blockNumber the block being acknowledged
     */
    private void acknowledgeBlock(final long blockNumber) {
        if (!isStreamingEnabled() || !isStarted.get()) {
            return;
        }

        final long highestBlock = highestAckedBlockNumber.updateAndGet(current -> Math.max(current, blockNumber));

        blockStreamMetrics.recordLatestBlockAcked(highestBlock);
        completeAcknowledgementFutures(highestBlock);
    }

    private void completeAcknowledgementFutures(final long highestBlock) {
        final List<CompletableFuture<Void>> futuresToComplete = new ArrayList<>();
        synchronized (acknowledgementFuturesLock) {
            final var completedFutures = acknowledgementFutures.headMap(highestBlock, true);
            completedFutures.values().forEach(futuresToComplete::addAll);
            completedFutures.clear();
        }
        futuresToComplete.forEach(future -> future.complete(null));
    }

    private void completeAcknowledgementFuturesExceptionally(@NonNull final Throwable cause) {
        requireNonNull(cause);
        final List<CompletableFuture<Void>> futuresToComplete = new ArrayList<>();
        synchronized (acknowledgementFuturesLock) {
            acknowledgementFutures.values().forEach(futuresToComplete::addAll);
            acknowledgementFutures.clear();
        }
        futuresToComplete.forEach(future -> future.completeExceptionally(cause));
    }

    /**
     * Gets the current block number.
     *
     * @return the current block number or -1 if no blocks have been opened yet
     */
    public long getLastBlockNumberProduced() {
        return lastProducedBlockNumber.get();
    }

    /**
     * Retrieves the highest acked block number in the buffer.
     * This is the highest block number that has been acknowledged.
     * @return the highest acked block number or -1 if the buffer is empty
     */
    public long getHighestAckedBlockNumber() {
        return highestAckedBlockNumber.get() == Long.MIN_VALUE ? -1 : highestAckedBlockNumber.get();
    }

    /**
     * Retrieves the earliest available block number in the buffer.
     * This is the lowest block number currently in the buffer.
     * @return the earliest available block number or -1 if the buffer is empty
     */
    public long getEarliestAvailableBlockNumber() {
        return earliestBlockNumber.get() == Long.MIN_VALUE ? -1 : earliestBlockNumber.get();
    }

    /**
     * Retrieves the latest (highest) block number that was closed.
     * @return the latest block closed or -1 if no blocks have been closed yet
     */
    public long getLastBlockClosed() {
        final long latest = lastBlockClosed.get();
        return latest == Long.MIN_VALUE ? -1 : latest;
    }

    /**
     * Ensures that there is enough capacity in the block buffer to permit a new block being created. If there is not
     * enough capacity - i.e. the buffer is saturated - then this method will block until there is enough capacity.
     */
    public void ensureNewBlocksPermitted() {
        if (!isStreamingEnabled() || !isStarted.get()) {
            return;
        }

        final CompletableFuture<Boolean> cf = backpressureCompletableFutureRef.get();
        if (cf != null && !cf.isDone()) {
            try {
                logger.error("!!! Block buffer is saturated; blocking thread until buffer is no longer saturated");
                final long startMs = System.currentTimeMillis();
                final boolean bufferAvailable = cf.get(); // this will block until the future is completed
                final long durationMs = System.currentTimeMillis() - startMs;
                logger.warn("Thread was blocked for {}ms waiting for block buffer to free space", durationMs);

                if (!bufferAvailable) {
                    logger.warn("Block buffer still not available to accept new blocks; reentering wait...");
                    ensureNewBlocksPermitted();
                }
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (final Exception e) {
                logger.warn("Failed to wait for block buffer to be available", e);
            }
        }
    }

    /**
     * Loads the latest block buffer from disk, if one exists.
     */
    private void loadBufferFromDisk() {
        if (!bufferConfig().isBufferPersistenceEnabled()) {
            return;
        }

        final List<BufferedBlock> blocks;
        try {
            blocks = bufferIO.read();
        } catch (final IOException e) {
            logger.error("Failed to read block buffer from disk!", e);
            return;
        }

        if (blocks.isEmpty()) {
            logger.info("Block buffer will not be repopulated (reason: no blocks found on disk)");
            return;
        }

        logger.info("Block buffer is being restored from disk (blocksRead: {})", blocks.size());
        BigInteger totalBlockSizeLoaded = BigInteger.ZERO;
        long totalItemsLoaded = 0;
        int numBlocksLoaded = 0;

        for (final BufferedBlock bufferedBlock : blocks) {
            final long blockNumber = bufferedBlock.blockNumber();
            final BlockState block;
            try {
                block = restoreBlock(bufferedBlock);
            } catch (final RuntimeException e) {
                // The file parsed, but the block in it is invalid (e.g. an item with a malformed tag). Skip the block,
                // just as BlockBufferIO skips block files that fail to parse.
                logger.error("Failed to restore block {} from disk; ignoring block", blockNumber, e);
                continue;
            }
            final long blockItemTotalSize = block.sizeBytes();
            totalItemsLoaded += block.itemCount();

            if (bufferedBlock.isAcknowledged()) {
                acknowledgeBlock(blockNumber);
            }

            if (blockBuffer.putIfAbsent(blockNumber, block) != null) {
                logger.debug(
                        "Block {} was read from disk but it was already in the buffer; ignoring block from disk",
                        blockNumber);
            } else {
                ++numBlocksLoaded;
                bufferSizeInBytes.add(blockItemTotalSize);
                totalBlockSizeLoaded = totalBlockSizeLoaded.add(BigInteger.valueOf(blockItemTotalSize));
                lastProducedBlockNumber.updateAndGet(old -> Math.max(old, block.blockNumber()));
                lastBlockClosed.updateAndGet(old -> Math.max(old, block.blockNumber()));
                earliestBlockNumber.updateAndGet(
                        current -> current == Long.MIN_VALUE ? blockNumber : Math.min(current, blockNumber));
            }
        }

        logger.info(
                "Finished loading blocks from disk (blocks: {}, items: {}, bytes: {})",
                numBlocksLoaded,
                totalItemsLoaded,
                totalBlockSizeLoaded);
    }

    /**
     * Rebuilds a block that was read from disk. This only builds the block; it does not modify the buffer.
     *
     * @param bufferedBlock the block read from disk
     * @return the rebuilt block, closed with its persisted timestamps
     * @throws RuntimeException if the block's contents are invalid, e.g. an item with a malformed tag or a missing
     * timestamp
     */
    private static BlockState restoreBlock(@NonNull final BufferedBlock bufferedBlock) {
        final long blockNumber = bufferedBlock.blockNumber();
        final BlockState block = new BlockState(blockNumber, bufferedBlock.blockPeriodMillisOrElse(-1L));
        for (final Bytes itemBytes : bufferedBlock.block().items()) {
            block.addSerializedItem(itemBytes);
        }

        final Timestamp closedTimestamp = bufferedBlock.closedTimestamp();
        final Instant closedInstant = Instant.ofEpochSecond(closedTimestamp.seconds(), closedTimestamp.nanos());
        final Timestamp openedTimestamp = bufferedBlock.openedTimestamp();
        final Instant openedInstant = Instant.ofEpochSecond(openedTimestamp.seconds(), openedTimestamp.nanos());
        logger.debug("Reconstructed block {} from disk and closed at {}", blockNumber, closedInstant);
        block.closeBlock(closedInstant);
        block.setOpenedTimestamp(openedInstant);
        return block;
    }

    /**
     * If block buffer persistence is enabled, then all blocks that are closed at the time of invocation will be
     * persisted to disk. These persisted blocks can be loaded upon startup to recover the buffer.
     *
     * @see BlockBufferIO
     */
    public void persistBuffer() {
        if (!isStreamingEnabled() || !isStarted.get()) {
            return;
        }

        persistBufferImpl();
    }

    /**
     * Persists any unacknowledged blocks to disk, if block buffer persistence is enabled. This method differs from
     * {@link #persistBuffer()} in that this method does not contain checks of whether streaming is enabled and whether
     * the buffer service is started. This means this method, unlike the public one, can be invoked during shutdown
     * when the buffer service is in a terminal state (i.e. {@link #isStarted} is set to false.)
     */
    private void persistBufferImpl() {
        if (!bufferConfig().isBufferPersistenceEnabled()) {
            return;
        }

        if (!isPersistInProgress.compareAndSet(false, true)) {
            logger.debug("Persistence request skipped; another persist is already in progress");
            return;
        }

        try {
            // collect all closed blocks which are not acked yet
            final List<BlockState> blocksToPersist = blockBuffer.values().stream()
                    .filter(BlockState::isClosed)
                    .filter(blockState -> blockState.blockNumber() > highestAckedBlockNumber.get())
                    .toList();

            if (blocksToPersist.isEmpty()) {
                logger.debug("No unacked blocks in the buffer to persist");
                return;
            }

            bufferIO.write(blocksToPersist, highestAckedBlockNumber.get());
            logger.info("Block buffer persisted to disk (blocksWritten: {})", blocksToPersist.size());
        } catch (final RuntimeException | IOException e) {
            logger.error("Failed to write block buffer to disk!", e);
        } finally {
            isPersistInProgress.set(false);
        }
    }

    /**
     * Prunes the block buffer deterministically by always removing the oldest acknowledged blocks first
     * until the buffer size is within the configured limit. Also computes saturation based on the number of
     * unacknowledged blocks.
     *
     * <p> During the pruning process a soft retention policy is enforced for acknowledged blocks. Based on
     * {@link BlockBufferConfig#ackedBlocksToRetain()}, a certain number of acknowledged blocks may be retained in the
     * buffer. Acknowledged blocks that fall outside of this retention policy are aggressively pruned. However, this
     * retention policy is overruled when the amount of unacknowledged blocks (either as a count of blocks or as the
     * total bytes those blocks consume) exceeds the configured limits. When this happens the number of acknowledged
     * blocks to retain may be less than what is configured - potentially zero.
     */
    private PruneResult pruneBuffer() {
        final long highestBlockAcked = highestAckedBlockNumber.get();
        final int maxBlocksAllowed = maxBufferedBlocks();
        final long maxBytesAllowed = maxBufferedBytes();
        final int maxInProgressBlocksAllowed = maxInProgressBlocks();
        final boolean backpressureEnabled = isBackpressureEnabled();
        final int maxAckedBlocksToRetain = bufferConfig().ackedBlocksToRetain();
        final List<Long> orderedBlocks = new ArrayList<>(blockBuffer.keySet());
        Collections.sort(orderedBlocks);

        final long ackedBlockRetentionThreshold;

        if (orderedBlocks.isEmpty() || highestBlockAcked < 0) {
            ackedBlockRetentionThreshold = -1L;
        } else {
            final long highestBufferedBlock = orderedBlocks.getLast();

            if (highestBufferedBlock < highestBlockAcked) {
                ackedBlockRetentionThreshold = highestBufferedBlock - maxAckedBlocksToRetain + 1;
            } else {
                ackedBlockRetentionThreshold = highestBlockAcked - maxAckedBlocksToRetain + 1;
            }
        }

        int numPruned = 0;
        int numChecked = 0;
        long newEarliestBlock = Long.MAX_VALUE;
        long newLatestBlock = Long.MIN_VALUE;
        long bytesPruned = 0;
        final SortedSet<Long> blocksPruned = new TreeSet<>();

        for (final long blockNumber : orderedBlocks) {
            final BlockState block = blockBuffer.get(blockNumber);
            ++numChecked;

            final boolean isAcked = blockNumber <= highestBlockAcked;
            final boolean maxBlocksExceeded = blockBuffer.size() > maxBlocksAllowed;
            final boolean maxBytesExceeded = bufferSizeInBytes.sum() > maxBytesAllowed;
            final boolean blockOlderThanRetentionThreshold = blockNumber < ackedBlockRetentionThreshold;

            if (isAcked && (maxBlocksExceeded || maxBytesExceeded || blockOlderThanRetentionThreshold)) {
                /*
                The block is acknowledged, and at least one of the following is true: 1) the buffer is too large in
                terms of number of blocks, 2) the buffer is too large in terms of bytes, or 3) the block is older than
                the threshold used to retain acknowledged blocks
                 */
                logger.trace(
                        "Acknowledged block ({}) is being pruned (reason: maxBlocksExceeded({}), maxBytesExceeded({}), blockOlderThanRetentionThreshold({}))",
                        blockNumber,
                        maxBlocksExceeded,
                        maxBytesExceeded,
                        blockOlderThanRetentionThreshold);
                blockBuffer.remove(blockNumber);
                ++numPruned;
                final long blockSizeInBytes = block.sizeBytes();
                bytesPruned += blockSizeInBytes;
                bufferSizeInBytes.add(-blockSizeInBytes);
                blocksPruned.add(blockNumber);
            } else if (!isAcked && !backpressureEnabled && (maxBlocksExceeded || maxBytesExceeded)) {
                /*
                The block is not yet acknowledged, but back pressure is not enabled. Additionally, the buffer is too
                large (either in terms of number of blocks or number of bytes). Based on this, the block can safely be
                pruned.
                 */
                if (!block.isClosed()) {
                    logger.warn(
                            "Incomplete block ({}) is being pruned (reason: backPressureEnabled(false), maxBlocksExceeded({}), maxBytesExceeded({}))",
                            blockNumber,
                            maxBlocksExceeded,
                            maxBytesExceeded);
                } else {
                    logger.trace(
                            "Unacknowledged block ({}) is being pruned (reason: backPressureEnabled(false), maxBlocksExceeded({}), maxBytesExceeded({}))",
                            blockNumber,
                            maxBlocksExceeded,
                            maxBytesExceeded);
                }
                blockBuffer.remove(blockNumber);
                ++numPruned;
                final long blockSizeInBytes = block.sizeBytes();
                bytesPruned += blockSizeInBytes;
                bufferSizeInBytes.add(-blockSizeInBytes);
                blocksPruned.add(blockNumber);
            } else {
                // The block is not a candidate to prune
                newEarliestBlock = Math.min(newEarliestBlock, blockNumber);
                newLatestBlock = Math.max(newLatestBlock, blockNumber);
            }
        }

        newEarliestBlock = newEarliestBlock == Long.MAX_VALUE ? Long.MIN_VALUE : newEarliestBlock;
        newLatestBlock = newLatestBlock == Long.MIN_VALUE ? -1 : newLatestBlock;
        earliestBlockNumber.set(newEarliestBlock);

        blockStreamMetrics.recordNumberOfBlocksPruned(numPruned);
        blockStreamMetrics.recordBufferOldestBlock(newEarliestBlock == Long.MIN_VALUE ? -1 : newEarliestBlock);
        blockStreamMetrics.recordBufferNewestBlock(newLatestBlock);

        final long latestProducedBlock = lastProducedBlockNumber.get();
        final long finalHighestAckedBlock = highestAckedBlockNumber.get();
        int finalUnackedBlockCount = 0;
        long finalUnackedBlockBytes = 0;
        int finalNumInProgress = 0;

        for (final BlockState block : blockBuffer.values()) {
            if (latestProducedBlock == block.blockNumber() && !block.isClosed()) {
                // the most recent block isn't closed yet, so don't count it as unacked
                continue;
            }

            if (!block.isClosed()) {
                ++finalNumInProgress;
            }

            if (finalHighestAckedBlock < 0 || block.blockNumber() > finalHighestAckedBlock) {
                finalUnackedBlockCount++;
                finalUnackedBlockBytes += block.sizeBytes();
            }
        }

        final double actionStage = actionStageThreshold();
        final SaturationDetail unackedBlockCountSaturation =
                buildSaturationDetail(finalUnackedBlockCount, maxBlocksAllowed, actionStage);
        final SaturationDetail unackedBlockBytesSaturation =
                buildSaturationDetail(finalUnackedBlockBytes, maxBytesAllowed, actionStage);
        final SaturationDetail inProgressBlocksSaturation =
                buildSaturationDetail(finalNumInProgress, maxInProgressBlocksAllowed, actionStage);
        final Instant now = Instant.now();
        final BlockBufferSaturationInfo saturationInfo = new BlockBufferSaturationInfo(
                now, unackedBlockCountSaturation, unackedBlockBytesSaturation, inProgressBlocksSaturation);
        final int liveBlockCount = blockBuffer.size();
        final long liveByteCount = bufferSizeInBytes.sum();
        final int minAcknowledgementsRequired = bufferConfig().minAcksRequiredPerBlock();

        blockStreamMetrics.recordBufferedBlocks(liveBlockCount);
        blockStreamMetrics.recordBufferedBlocksPendingAck(finalUnackedBlockCount);
        blockStreamMetrics.recordBufferSizeInBytes(liveByteCount);
        blockStreamMetrics.recordBufferSaturation(saturationInfo.maxSaturationPercent());
        blockStreamMetrics.recordInProgressBlocksSaturation(inProgressBlocksSaturation.percentage());
        blockStreamMetrics.recordUnackedBlocksSaturation(unackedBlockCountSaturation.percentage());
        blockStreamMetrics.recordUnackedBytesSaturation(unackedBlockBytesSaturation.percentage());
        blockStreamMetrics.recordMinimumAcknowledgementsRequired(minAcknowledgementsRequired);

        if (logger.isDebugEnabled()) {
            logger.debug(
                    "Block Buffer Status - Config(MaxBlocks: {}, MaxBytes: {}, MaxAckedBlocksToRetain: {}, MinAcksRequired: {}) CheckInfo(Checked: {}, InProgress: {}, PendingAck: {}) PruneInfo(Blocks: {}, Bytes: {}) LiveInfo(Blocks: {}, Bytes: {}, HighestBlockAcked: {}) SaturationInfo(ByBlockCount: {}%, ByTotalBytes: {}%, ByInProgressBlocks: {}%)",
                    maxBlocksAllowed,
                    maxBytesAllowed,
                    maxAckedBlocksToRetain,
                    minAcknowledgementsRequired,
                    numChecked,
                    finalNumInProgress,
                    finalUnackedBlockCount,
                    numPruned,
                    bytesPruned,
                    getContiguousRangesAsString(new ArrayList<>(blockBuffer.keySet())),
                    liveByteCount,
                    finalHighestAckedBlock < 0 ? "<none>" : finalHighestAckedBlock,
                    unackedBlockCountSaturation.percentage(),
                    unackedBlockBytesSaturation.percentage(),
                    inProgressBlocksSaturation.percentage());
        }

        return new PruneResult(
                now,
                new PruneConfig(maxBlocksAllowed, maxBytesAllowed, maxAckedBlocksToRetain, minAcknowledgementsRequired),
                new CheckInfo(numChecked, finalNumInProgress, finalUnackedBlockCount),
                new PruneInfo(numPruned, bytesPruned, blocksPruned),
                new LiveBufferInfo(liveBlockCount, liveByteCount, finalHighestAckedBlock),
                saturationInfo);
    }

    private SaturationDetail buildSaturationDetail(
            final long current, final long maxAllowed, final double actionStageThreshold) {
        final BigDecimal percentage = BigDecimal.valueOf(current)
                .divide(BigDecimal.valueOf(maxAllowed), 4, RoundingMode.HALF_EVEN)
                .multiply(ONE_HUNDRED);
        final boolean isAtActionStage =
                actionStageThreshold > 0 && percentage.compareTo(BigDecimal.valueOf(actionStageThreshold)) >= 0;

        return new SaturationDetail(percentage.doubleValue(), isAtActionStage, current, maxAllowed);
    }

    record PruneConfig(int maxBlocks, long maxBytes, int maxAckedBlocksToRetain, int minAcksRequired) {
        static final PruneConfig NIL = new PruneConfig(-1, -1, -1, -1);
    }

    record CheckInfo(int blocksChecked, int blocksInProgress, int blocksPendingAck) {
        static final CheckInfo NIL = new CheckInfo(0, 0, 0);
    }

    record PruneInfo(int prunedBlockCount, long prunedByteCount, SortedSet<Long> blocksPruned) {
        static final PruneInfo NIL = new PruneInfo(0, 0, Collections.unmodifiableSortedSet(new TreeSet<>()));
    }

    record LiveBufferInfo(int liveBlockCount, long liveByteCount, long highestAckedBlockNumber) {
        static final LiveBufferInfo NIL = new LiveBufferInfo(0, 0, -1);
    }

    record PruneResult(
            Instant timestamp,
            PruneConfig config,
            CheckInfo checkInfo,
            PruneInfo pruneInfo,
            LiveBufferInfo liveBufferInfo,
            BlockBufferSaturationInfo saturationInfo) {
        static final PruneResult NIL = new PruneResult(
                Instant.MIN,
                PruneConfig.NIL,
                CheckInfo.NIL,
                PruneInfo.NIL,
                LiveBufferInfo.NIL,
                BlockBufferSaturationInfo.NIL);
    }

    /**
     * Logs the buffer transitioning from a healthy state to an unhealthy state.
     *
     * @param previousResult the previous buffer pruning result
     * @param latestResult the latest buffer pruning result
     */
    private void maybeLogBufferUnhealthyTransition(final PruneResult previousResult, final PruneResult latestResult) {
        if (!logger.isWarnEnabled()) {
            return;
        }

        boolean shouldLog = false;
        final StringBuilder sb = new StringBuilder("Block buffer has become unhealthy (reason:");

        // check unacked block count saturation
        shouldLog |= appendLogIfNecessary(
                sb,
                "unacked-blocks",
                previousResult.saturationInfo.unackedBlocksSaturation(),
                latestResult.saturationInfo.unackedBlocksSaturation());

        // check unacked block bytes saturation
        shouldLog |= appendLogIfNecessary(
                sb,
                "unacked-bytes",
                previousResult.saturationInfo.unackedBytesSaturation(),
                latestResult.saturationInfo.unackedBytesSaturation());

        // check in-progress blocks saturation
        shouldLog |= appendLogIfNecessary(
                sb,
                "in-progress-blocks",
                previousResult.saturationInfo.inProgressBlocksSaturation(),
                latestResult.saturationInfo.inProgressBlocksSaturation());

        sb.append(")");

        if (shouldLog) {
            logger.warn("{}", sb);
        }
    }

    private boolean appendLogIfNecessary(
            final StringBuilder sb,
            final String facet,
            final SaturationDetail previous,
            final SaturationDetail latest) {
        boolean shouldLog = false;

        if (!previous.isAtActionStage()) {
            if (latest.isSaturated()) {
                shouldLog = true;
                sb.append(" ").append(facet).append("[Healthy->Saturated]");
            } else if (latest.isAtActionStage()) {
                shouldLog = true;
                sb.append(" ").append(facet).append("[Healthy->ActionStage]");
            }
        } else if (!previous.isSaturated() && latest.isSaturated()) {
            shouldLog = true;
            sb.append(" ").append(facet).append("[ActionStage->Saturated]");
        }

        return shouldLog;
    }

    /**
     * Prunes the block buffer and checks if the buffer is saturated. If the buffer is saturated, then a backpressure
     * mechanism is activated. The backpressure will be enabled until the next time this method is invoked, after which
     * the backpressure mechanism will be disabled if the buffer is no longer saturated, or maintained if the buffer
     * continues to be saturated.
     */
    private void checkBuffer() {
        if (!isStreamingEnabled()) {
            return;
        }

        final PruneResult latestResult = pruneBuffer();
        final PruneResult previousResult = lastPruningResultRef.getAndSet(latestResult);
        final double actionStageThreshold = actionStageThreshold();
        final double previousMaxSaturation = previousResult.saturationInfo.maxSaturationPercent();
        final double latestMaxSaturation = latestResult.saturationInfo.maxSaturationPercent();

        maybeLogBufferUnhealthyTransition(previousResult, latestResult);

        if (previousMaxSaturation < actionStageThreshold) {
            if (latestResult.saturationInfo.isSaturated()) {
                /*
                Zero -> Full
                The buffer has transitioned from zero/low saturation levels to fully saturated. We need to ensure back
                pressure is engaged and potentially change which Block Node we are connected to.
                 */
                enableBackPressure(latestResult);
            } else if (latestMaxSaturation >= actionStageThreshold) {
                /*
                Zero -> Action Stage
                The buffer has transitioned from zero/low saturation levels to exceeding the action stage threshold. We
                don't need to engage back pressure, but we should take proactive measures and maybe swap to a different
                Block Node.
                 */
                blockStreamMetrics.recordBackPressureActionStage();
            } else {
                /*
                Zero -> Zero
                Before and after the pruning, the buffer saturation remained lower than the action stage threshold so
                there is no action we need to take.
                 */
                blockStreamMetrics.recordBackPressureDisabled();
            }
        } else if (!previousResult.saturationInfo.isSaturated() && previousMaxSaturation >= actionStageThreshold) {
            if (latestResult.saturationInfo.isSaturated()) {
                /*
                Action Stage -> Full
                The buffer has transitioned from the action stage saturation level to being completely full/saturated.
                Back pressure needs to be applied and possibly switch to a different Block Node.
                 */
                enableBackPressure(latestResult);
            } else if (latestMaxSaturation >= actionStageThreshold) {
                /*
                Action Stage -> Action Stage
                Before and after the pruning, the buffer saturation remained at the action stage level. Back pressure
                does not need to be enabled yet (though may eventually if recovery is slow/blocked) but we should maybe
                swap Block Node connections.
                 */
                blockStreamMetrics.recordBackPressureActionStage();
            } else {
                /*
                Action Stage -> Zero
                The buffer has transitioned from an action stage to having a saturation that is below the action stage
                threshold. There is no further action to take since recovery has been achieved.
                 */
                blockStreamMetrics.recordBackPressureDisabled();
            }
        } else if (previousResult.saturationInfo.isSaturated()) {
            if (latestResult.saturationInfo.isSaturated()) {
                /*
                Full -> Full
                Before and after pruning, the buffer remained fully saturated. Back pressure should be enabled - if not
                already - and we should maybe swap to a different Block Node.
                 */
                enableBackPressure(latestResult);
            } else if (latestMaxSaturation >= actionStageThreshold) {
                /*
                Full -> Action Stage
                Before the pruning, the buffer was fully saturated, but after pruning the buffer is no longer fully
                saturated, although it is still above the action stage threshold. Back pressure should be disabled if
                there has been enough buffer recovery. Since the buffer appears to be recovering, avoid trying to
                connect to a different Block Node.
                 */
                disableBackPressureIfRecovered(latestResult);
                if (awaitingRecovery) {
                    blockStreamMetrics.recordBackPressureRecovering();
                } else {
                    blockStreamMetrics.recordBackPressureActionStage();
                }
            } else {
                /*
                Full -> Zero
                Before pruning, the buffer was fully saturated, but after pruning the buffer saturation level dropped
                below the action stage threshold. If back pressure is still engaged, it should be removed. Furthermore,
                since the buffer fully recovered we should avoid trying to connect to a different Block Node.
                 */
                disableBackPressureIfRecovered(latestResult);
                if (awaitingRecovery) {
                    blockStreamMetrics.recordBackPressureRecovering();
                } else {
                    blockStreamMetrics.recordBackPressureDisabled();
                }
            }
        }

        if (awaitingRecovery && !latestResult.saturationInfo.isSaturated()) {
            disableBackPressureIfRecovered(latestResult);
        }
    }

    /**
     * Disables back pressure if the buffer has recovered. Recovery is defined as the buffer saturation falling below
     * the recovery threshold (configured by {@link BlockBufferConfig#recoveryThreshold()}. If this method is invoked
     * and buffer saturation is not below the recovery threshold, then back pressure will remain engaged.
     *
     * @param latestPruneResult the latest pruning result
     */
    private void disableBackPressureIfRecovered(final PruneResult latestPruneResult) {
        if (!isBackpressureEnabled()) {
            // back pressure is not enabled, so nothing to do
            return;
        }
        final double recoveryThreshold = recoveryThreshold();

        if (latestPruneResult.saturationInfo.maxSaturationPercent() > recoveryThreshold) {
            // there is not enough of the buffer reclaimed/available yet... do not disable back pressure
            awaitingRecovery = true;
            logger.debug(
                    "Attempted to disable back pressure, but buffer saturation is not less than or equal to recovery threshold (saturation: {}%, recoveryThreshold: {}%)",
                    latestPruneResult.saturationInfo.maxSaturationPercent(), recoveryThreshold);
            return;
        }

        awaitingRecovery = false;
        logger.debug(
                "Buffer saturation is below or equal to the recovery threshold; back pressure will be disabled (saturation: {}%, recoveryThreshold: {}%)",
                latestPruneResult.saturationInfo.maxSaturationPercent(), recoveryThreshold);

        disableBackPressure();
    }

    /**
     * Disables back pressure.
     */
    private void disableBackPressure() {
        final CompletableFuture<Boolean> cf = backpressureCompletableFutureRef.get();
        if (cf != null && !cf.isDone()) {
            // the future isn't completed, so complete it to disable the blocking back pressure
            cf.complete(true);
        }
    }

    /**
     * Enables back pressure by creating a {@link CompletableFuture} that is not completed until back pressure is
     * removed. Calls to {@link #ensureNewBlocksPermitted()} will block when this future exists and is not completed.
     *
     * @param latestPruneResult the latest pruning result
     */
    private void enableBackPressure(final PruneResult latestPruneResult) {
        if (!isBackpressureEnabled()) {
            return;
        }

        CompletableFuture<Boolean> oldCf;
        CompletableFuture<Boolean> newCf;

        do {
            oldCf = backpressureCompletableFutureRef.get();

            if (oldCf == null || oldCf.isDone()) {
                // If the existing future is null or is completed, we need to create a new one
                newCf = new CompletableFuture<>();
                blockStreamMetrics.recordBackPressureActive();

                logger.warn(
                        "Block buffer is saturated; backpressure is being enabled (blockCountSaturation: {}%, bytesSaturation: {}%, blocksInProgressSaturation: {}%)",
                        latestPruneResult
                                .saturationInfo
                                .unackedBlocksSaturation()
                                .percentage(),
                        latestPruneResult
                                .saturationInfo
                                .unackedBytesSaturation()
                                .percentage(),
                        latestPruneResult
                                .saturationInfo
                                .inProgressBlocksSaturation()
                                .percentage());
            } else {
                // If the existing future is not null and not completed, re-use it
                newCf = oldCf;
            }
        } while (!backpressureCompletableFutureRef.compareAndSet(oldCf, newCf));
    }

    /**
     * Schedules the next buffer pruning task based on the configured prune interval.
     * If the prune interval is set to 0, a default interval of 1 second is used to periodically
     * check if the configuration has changed. The task keeps running for as long as the service is started; whether
     * it is started is decided by {@link #start(boolean)} and {@link #shutdown()}, not by the configuration in effect
     * when this runs, which may be one a transaction is still trying out.
     */
    private void scheduleNextWorkerTask() {
        if (!isStarted.get()) {
            return;
        }

        final Duration interval = workerTaskInterval();
        execSvc.schedule(new BufferWorkerTask(), interval.toMillis(), TimeUnit.MILLISECONDS);
    }

    /**
     * For each block in the buffer, check if there are any delays in closing the block or appending items.
     */
    private void checkBlockDelays() {
        final List<Long> orderedBlocks = new ArrayList<>(blockBuffer.keySet());
        Collections.sort(orderedBlocks);

        for (final long blockNumber : orderedBlocks) {
            final BlockState block = blockBuffer.get(blockNumber);
            if (block != null) {
                block.checkForDelays();
            }
        }
    }

    /**
     * Task that performs regular operations on the buffer (e.g. pruning and persisting to disk).
     */
    private class BufferWorkerTask implements Runnable {

        @Override
        public void run() {
            if (!isStarted.get()) {
                logger.debug("Buffer service shutdown; aborting worker task");
                return;
            }

            try {
                checkBuffer();
                checkBlockDelays();
            } catch (final RuntimeException e) {
                logger.warn("Periodic buffer worker task failed", e);
            } finally {
                scheduleNextWorkerTask();
            }
        }
    }

    /**
     * Format the specified block numbers into a string that shows the range of discrete contiguous ranges. For example,
     * block numbers 3, 4, 5, 6 will be formatted as string "[(3-6)]". If the block numbers were 1, 2, 3, 10, 11, 12
     * then the formatted string will be "[(1-3),(10-12)]". If no block numbers are specified, then "[]" is returned.
     * If only one unique block number is specified, then it will be formatted as "[(N)]" where N is the unique number.
     *
     * @param blockNumbers the block numbers to format
     * @return a String representing the contiguous ranges of block numbers specified
     */
    private static String getContiguousRangesAsString(final List<Long> blockNumbers) {
        // Sort the block numbers
        Collections.sort(blockNumbers);

        if (blockNumbers.isEmpty()) {
            return "[]";
        }

        final List<String> ranges = new ArrayList<>();
        long start = blockNumbers.getFirst();
        long prev = start;

        for (int i = 1; i < blockNumbers.size(); i++) {
            final long current = blockNumbers.get(i);
            if (current != prev + 1) {
                // Close previous range
                ranges.add(formatRange(start, prev));
                start = current;
            }
            prev = current;
        }
        // Add last range
        ranges.add(formatRange(start, prev));

        return "[" + String.join(",", ranges) + "]";
    }

    /**
     * Format the specified range into a string. If the start and end are the same number N, the output will be "(N)".
     * If the start (S) and end (E) are different, then the output will be formatted as "(S-E)".
     *
     * @param start the start of the range
     * @param end the end of the range
     * @return a String representing the specified range
     */
    private static String formatRange(final long start, final long end) {
        return start == end ? "(" + start + ")" : "(" + start + "-" + end + ")";
    }

    private record BufferMaxBytes(String raw, long bytes) {}
}
