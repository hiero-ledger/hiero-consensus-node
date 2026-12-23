// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.sync;

import static com.swirlds.logging.legacy.LogMarker.RECONNECT;

import com.hedera.pbj.runtime.io.buffer.BufferedData;
import com.swirlds.config.api.Configuration;
import com.swirlds.metrics.api.Metrics;
import com.swirlds.virtualmap.MerklePathUtils;
import com.swirlds.virtualmap.VirtualMap;
import com.swirlds.virtualmap.VirtualMapLearner;
import com.swirlds.virtualmap.config.VirtualMapConfig;
import com.swirlds.virtualmap.config.VirtualMapLearnerSyncConfig;
import com.swirlds.virtualmap.config.VirtualMapReconnectMode;
import com.swirlds.virtualmap.datasource.VirtualHashChunk;
import com.swirlds.virtualmap.internal.reconnect.LearnerPullVirtualTreeReceiveTask;
import com.swirlds.virtualmap.internal.reconnect.LearnerPullVirtualTreeSendTask;
import com.swirlds.virtualmap.internal.reconnect.NodeRange;
import com.swirlds.virtualmap.internal.reconnect.NodeTraversalOrder;
import com.swirlds.virtualmap.internal.reconnect.ParallelSyncTraversalOrder;
import com.swirlds.virtualmap.internal.reconnect.PullVirtualTreeRequest;
import com.swirlds.virtualmap.internal.reconnect.PullVirtualTreeResponse;
import com.swirlds.virtualmap.internal.reconnect.TopToBottomTraversalOrder;
import com.swirlds.virtualmap.internal.reconnect.TwoPhasePessimisticTraversalOrder;
import com.swirlds.virtualmap.sync.streams.AsyncInputStream;
import com.swirlds.virtualmap.sync.streams.AsyncOutputStream;
import com.swirlds.virtualmap.sync.streams.YieldStrategy;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hiero.base.concurrent.manager.ThreadManager;
import org.hiero.base.concurrent.pool.StandardWorkGroup;
import org.hiero.base.crypto.Cryptography;
import org.hiero.base.crypto.Hash;

/**
 * Performs reconnect in the role of the learner.
 */
public class LearningSynchronizer {

    private static final Logger logger = LogManager.getLogger(LearningSynchronizer.class);

    private static final String WORK_GROUP_NAME = "learning-synchronizer";

    /// The maximum number of hash chunks that hold requested dirty leaves, but can't be flushed yet, because the
    /// hasher can't compute their hashes until more leaves arrive. At each of the two leaf ranks, that's the chunk
    /// with the newest dirty leaf, and the chunk with the first dirty leaf, which is hashed only after the last
    /// leaf arrives. The threshold keeps room for this many full chunks, see
    /// [#leafBacklogThrottleThreshold(VirtualMapLearner)].
    private static final int MAX_UNFINISHED_HASH_CHUNKS = 4;

    private final ThreadManager threadManager;
    private final VirtualMapLearnerSyncConfig syncConfig;
    private final Metrics metrics;

    /** The number of leading hash bytes to send in requests, see {@link PullVirtualTreeRequest}. */
    private final int hashPrefixLength;

    /**
     * Constructs a new learning synchronizer, which sends hash prefixes of the configured length, see
     * {@link VirtualMapLearnerSyncConfig#hashPrefixLength()}.
     *
     * @param threadManager responsible for managing thread lifecycles
     * @param config the configuration
     * @param metrics the metrics system for recording synchronization metrics
     */
    public LearningSynchronizer(
            @NonNull final ThreadManager threadManager,
            @NonNull final Configuration config,
            @NonNull final Metrics metrics) {
        this(
                threadManager,
                config,
                metrics,
                config.getConfigData(VirtualMapLearnerSyncConfig.class).hashPrefixLength());
    }

    /**
     * Constructs a new learning synchronizer.
     *
     * @param threadManager responsible for managing thread lifecycles
     * @param config the configuration
     * @param metrics the metrics system for recording synchronization metrics
     * @param hashPrefixLength the number of leading hash bytes to send in requests, at least
     *     {@link VirtualMapLearnerSyncConfig#MIN_HASH_PREFIX_LENGTH}. If it isn't less than the hash
     *     length, full hashes are sent
     */
    public LearningSynchronizer(
            @NonNull final ThreadManager threadManager,
            @NonNull final Configuration config,
            @NonNull final Metrics metrics,
            final int hashPrefixLength) {

        this.threadManager = Objects.requireNonNull(threadManager, "threadManager cannot be null");
        this.syncConfig = Objects.requireNonNull(config, "config cannot be null")
                .getConfigData(VirtualMapLearnerSyncConfig.class);
        this.metrics = Objects.requireNonNull(metrics, "metrics cannot be null");
        if (hashPrefixLength < VirtualMapLearnerSyncConfig.MIN_HASH_PREFIX_LENGTH) {
            throw new IllegalArgumentException("hashPrefixLength must be at least "
                    + VirtualMapLearnerSyncConfig.MIN_HASH_PREFIX_LENGTH + ": " + hashPrefixLength);
        }
        this.hashPrefixLength = hashPrefixLength;
    }

    /**
     * Creates the learner for a reconnect of the given map. This hashes the map, stops its background
     * compaction, and copies its data source, which takes long for large maps. Since it depends only on the
     * learner's own map, it can be done before the teacher starts sending.
     *
     * @param originalMap original learner virtual map
     * @return the learner to pass to {@link #synchronize(VirtualMapLearner, DataInputStream, DataOutputStream,
     *     Runnable)}. If it's never passed, the caller must close it with {@link VirtualMapLearner#abortOnException()}
     */
    @NonNull
    public VirtualMapLearner createLearner(@NonNull final VirtualMap originalMap) {
        Objects.requireNonNull(originalMap, "originalMap cannot be null");
        logger.info(
                RECONNECT.getMarker(),
                "Building learner exchanger for map with path range [{}, {}]",
                originalMap.getMetadata().getFirstLeafPath(),
                originalMap.getMetadata().getLastLeafPath());
        return new VirtualMapLearner(originalMap, syncConfig.flushInterval());
    }

    @NonNull
    private LearnerTreeExchanger buildLearnerExchanger(
            final VirtualMapLearner vmapLearner, final LearnerSyncMetrics syncMetrics) {
        final VirtualMapConfig virtualMapConfig = vmapLearner.getVirtualMapConfig();
        final NodeTraversalOrder traversalOrder = switch (virtualMapConfig.reconnectMode()) {
            case VirtualMapReconnectMode.PULL_TOP_TO_BOTTOM -> new TopToBottomTraversalOrder();
            case VirtualMapReconnectMode.PULL_TWO_PHASE_PESSIMISTIC -> new TwoPhasePessimisticTraversalOrder();
            case VirtualMapReconnectMode.PULL_PARALLEL_SYNC -> new ParallelSyncTraversalOrder();
            default ->
                throw new UnsupportedOperationException("Unknown reconnect mode: "
                        + virtualMapConfig.reconnectMode()
                        + ". Supported modes: PULL_TOP_TO_BOTTOM,"
                        + " PULL_TWO_PHASE_PESSIMISTIC, PULL_PARALLEL_SYNC");
        };
        return new LearnerTreeExchanger(
                vmapLearner,
                traversalOrder,
                syncMetrics,
                leafBacklogThrottleThreshold(vmapLearner),
                syncConfig.leafRangeBatchSize());
    }

    /// Returns the leaf backlog threshold for the given learner: the configured one, or a larger one, if the
    /// configured one could stop the reconnect for good.
    ///
    /// Dirty leaves leave the backlog only when their hash chunk is flushed. The hasher finishes a chunk only when
    /// it knows every slot of it, and it learns that a slot is clean only when a later dirty leaf at the same rank
    /// skips it. So at each leaf rank, up to two chunks with dirty leaves can stay unfinished for long: the one
    /// with the first dirty leaf, whose earlier slots are known to be clean only after the last leaf, and the one
    /// with the newest dirty leaf. The chunk with leaves at both leaf ranks is one of these whenever it holds
    /// backlog leaves. A chunk holds at most as many leaves as it has hashes, so these 4 chunks hold at most
    /// `4 * 2^chunkHeight` backlog leaves. With `flushInterval` more, the backlog always holds enough finished
    /// chunks to fill a batch, so a flush always starts, and the learner never stops for good.
    ///
    /// @param vmapLearner the learner
    /// @return the threshold to use
    private int leafBacklogThrottleThreshold(@NonNull final VirtualMapLearner vmapLearner) {
        final int configured = syncConfig.leafBacklogThrottleThreshold();
        final long minimum = (long) syncConfig.flushInterval()
                + MAX_UNFINISHED_HASH_CHUNKS * VirtualHashChunk.getChunkSize(vmapLearner.getHashChunkHeight());
        if (configured >= minimum) {
            return configured;
        }
        final int threshold = (int) Math.min(minimum, Integer.MAX_VALUE);
        logger.warn(
                RECONNECT.getMarker(),
                "reconnect.learner.leafBacklogThrottleThreshold {} is too small for flushInterval {} and hash chunk"
                        + " height {}, using {} instead",
                configured,
                syncConfig.flushInterval(),
                vmapLearner.getHashChunkHeight(),
                threshold);
        return threshold;
    }

    /**
     * Perform reconnect in the role of the learner blocking until it's finished.
     *
     * @param originalMap original learner virtual map
     * @param in data input stream for reading requests from the teacher
     * @param out data output stream for sending responses to the teacher
     * @param breakConnection action to break the connection, which should be called if a reconnect-related exception is encountered and the connection should be closed.
     *
     * @return the synchronized virtual map
     * @throws InterruptedException if the synchronization is interrupted
     * @throws MerkleSynchronizationException if the synchronization fails due to an exception
     */
    public VirtualMap synchronize(
            @NonNull final VirtualMap originalMap,
            @NonNull final DataInputStream in,
            @NonNull final DataOutputStream out,
            @NonNull final Runnable breakConnection)
            throws InterruptedException {
        // Checked before the learner is created, so that invalid arguments don't cost a data source copy
        requireConnection(in, out, breakConnection);
        return synchronize(createLearner(originalMap), in, out, breakConnection);
    }

    /**
     * Perform reconnect in the role of the learner blocking until it's finished, with a learner created by
     * {@link #createLearner(VirtualMap)}. This method takes ownership of the learner: if the synchronization
     * fails, it aborts the learner.
     *
     * @param vmapLearner the learner created for the original learner virtual map
     * @param in data input stream for reading requests from the teacher
     * @param out data output stream for sending responses to the teacher
     * @param breakConnection action to break the connection, which should be called if a reconnect-related exception is encountered and the connection should be closed.
     *
     * @return the synchronized virtual map
     * @throws InterruptedException if the synchronization is interrupted
     * @throws MerkleSynchronizationException if the synchronization fails due to an exception
     */
    public VirtualMap synchronize(
            @NonNull final VirtualMapLearner vmapLearner,
            @NonNull final DataInputStream in,
            @NonNull final DataOutputStream out,
            @NonNull final Runnable breakConnection)
            throws InterruptedException {

        Objects.requireNonNull(vmapLearner, "vmapLearner cannot be null");
        requireConnection(in, out, breakConnection);

        final LearnerSyncMetrics syncMetrics;
        final LearnerTreeExchanger exchanger;
        try {
            syncMetrics = new LearnerSyncMetrics(metrics);
            exchanger = buildLearnerExchanger(vmapLearner, syncMetrics);
        } catch (final Throwable t) {
            // E.g. an unsupported reconnect mode. Close the learner's data source copy, or every attempt leaks one
            vmapLearner.abortOnException();
            throw t;
        }

        try (final StandardWorkGroup workGroup = createStandardWorkGroup(threadManager, breakConnection)) {
            logger.info(RECONNECT.getMarker(), "learner start synchronizing, hashPrefixLength={}", hashPrefixLength);

            final AsyncInputStream input = new AsyncInputStream(
                    in,
                    syncConfig.asyncStreamBufferSize(),
                    syncConfig.asyncStreamIdleTimeout(),
                    syncConfig.maxMessageSizeBytes());
            input.start(workGroup);
            final AsyncOutputStream output = buildOutputStream(out, syncConfig);
            output.start(workGroup);

            // Perform the root-node (path 0) request/response handshake synchronously before forking
            // any parallel tasks. The root response carries the teacher's first/last leaf path range,
            // which must be known before the traversal order can be started and before any parallel
            // send tasks can generate meaningful non-root requests.
            exchangeRootNode(exchanger, input, output);

            final int learnerReceiveTasks = syncConfig.numReceiveThreads();
            final CountDownLatch receiveTasksDone = new CountDownLatch(learnerReceiveTasks);
            for (int i = 0; i < learnerReceiveTasks; i++) {
                workGroup.fork(
                        "reconnect-learner-receiver",
                        new LearnerPullVirtualTreeReceiveTask(input, exchanger, receiveTasksDone));
            }

            // Dedicated ordered leaf-apply thread. The leaf hash-feed must stay in anticipatedLeafPaths
            // FIFO order, but running that drain on a receiver thread lets a long contiguous backlog
            // block that receiver from reading the socket — stalling the TCP receive window and
            // throttling the teacher. This single thread performs the ordered drain continuously,
            // overlapping transfer, while the receivers stay free to drain the socket. It exits once
            // every receiver has finished (receiveTasksDone) and the FIFO is fully drained.
            workGroup.fork("reconnect-learner-applier", () -> exchanger.applierLoop(receiveTasksDone));

            final int learnerSendTasks = syncConfig.numSendThreads();
            final CountDownLatch sendTasksDone = new CountDownLatch(learnerSendTasks);
            for (int i = 0; i < learnerSendTasks; i++) {
                workGroup.fork(
                        "reconnect-learner-sender",
                        new LearnerPullVirtualTreeSendTask(output, exchanger, hashPrefixLength, sendTasksDone));
            }

            // when all send tasks done, output can be closed, which signals the teacher that no more requests will be
            // sent.
            // This allows the teacher to complete and close its input stream, which allows the receive tasks to finish.
            try {
                sendTasksDone.await();
            } catch (final InterruptedException ie) {
                Thread.currentThread().interrupt();
            } finally {
                output.done(); // always signal the peer, even on interrupt
            }

            workGroup.join();
        } catch (final InterruptedException ie) {
            Thread.currentThread().interrupt();
            exchanger.abortOnException();
            throw ie;
        } catch (final Throwable t) {
            logger.info(RECONNECT.getMarker(), "Caught exception while receiving tree", t);
            exchanger.abortOnException();
            throwCause(t);
        }

        try {
            VirtualMap syncedVirtualMap = exchanger.onSuccessfulComplete();
            logger.info(RECONNECT.getMarker(), "learner is done synchronizing");
            logger.info(RECONNECT.getMarker(), syncMetrics::toString);
            final String traversalStatistics = exchanger.getTraversalStatistics();
            if (!traversalStatistics.isEmpty()) {
                logger.info(RECONNECT.getMarker(), "Traversal statistics: {}", traversalStatistics);
            }
            return syncedVirtualMap;
        } catch (final Throwable t) {
            logger.info(RECONNECT.getMarker(), "Caught exception while completing synchronization", t);
            exchanger.abortOnException();
            throw new MerkleSynchronizationException("Failed to finish synchronization", t);
        }
    }

    private static void requireConnection(
            final DataInputStream in, final DataOutputStream out, final Runnable breakConnection) {
        Objects.requireNonNull(in, "input stream cannot be null");
        Objects.requireNonNull(out, "output stream cannot be null");
        Objects.requireNonNull(breakConnection, "break connection action cannot be null");
    }

    private void throwCause(Throwable ex) throws MerkleSynchronizationException {
        if (ex instanceof MerkleSynchronizationException) {
            throw (MerkleSynchronizationException) ex;
        } else if (ex.getCause() instanceof MerkleSynchronizationException) {
            throw (MerkleSynchronizationException) ex.getCause();
        } else {
            throw new MerkleSynchronizationException("Synchronization failed with exceptions", ex);
        }
    }

    protected StandardWorkGroup createStandardWorkGroup(ThreadManager threadManager, Runnable breakConnection) {
        return new StandardWorkGroup(threadManager, WORK_GROUP_NAME, breakConnection);
    }

    /**
     * Build the output stream. Exposed to allow unit tests to override implementation to simulate latency.
     */
    protected AsyncOutputStream buildOutputStream(
            @NonNull final DataOutputStream out, @NonNull final VirtualMapLearnerSyncConfig syncConfig) {
        return new AsyncOutputStream(
                out,
                syncConfig.asyncStreamBufferSize(),
                syncConfig.asyncOutputStreamFlush(),
                syncConfig.asyncStreamIdleTimeout());
    }

    /**
     * Synchronously sends the root node request to the teacher, waits for the root response, and
     * initializes the traversal order and learner state from the response. This must complete
     * before any parallel tasks are forked, because all subsequent requests depend on the leaf
     * path range carried in the root response.
     *
     * @param exchanger learner view
     * @param in  the async input stream to read the root response from
     * @param out the async output stream to send the root request to
     * @throws MerkleSynchronizationException if the exchange fails, times out, or is interrupted
     */
    private void exchangeRootNode(
            LearnerTreeExchanger exchanger, final AsyncInputStream in, final AsyncOutputStream out) {
        logger.info(RECONNECT.getMarker(), "Learner sending root node request to teacher");
        final PullVirtualTreeRequest rootRequest = new PullVirtualTreeRequest(
                new NodeRange(MerklePathUtils.ROOT_PATH),
                List.of(new Hash(Cryptography.DEFAULT_DIGEST_TYPE)),
                hashPrefixLength);
        final byte[] rootRequestBytes = new byte[rootRequest.getSizeInBytes()];
        rootRequest.writeTo(BufferedData.wrap(rootRequestBytes));
        try {
            out.sendAsync(rootRequestBytes);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new MerkleSynchronizationException("Interrupted while sending root node request", e);
        }
        exchanger.onRequestSend();

        // wait for response
        final byte[] rootResponseBytes = in.readOrWait(YieldStrategy.PARK);
        if (rootResponseBytes == null) {
            throw new MerkleSynchronizationException("Stream closed before root node response was received");
        }
        final PullVirtualTreeResponse rootResponse =
                PullVirtualTreeResponse.parseFrom(BufferedData.wrap(rootResponseBytes));
        if (!rootResponse.isRoot()) {
            throw new MerkleSynchronizationException(
                    "Expected root node response, but received response for " + rootResponse.range());
        }
        logger.info(RECONNECT.getMarker(), "Root node response received from teacher");

        exchanger.init(rootResponse);
    }
}
