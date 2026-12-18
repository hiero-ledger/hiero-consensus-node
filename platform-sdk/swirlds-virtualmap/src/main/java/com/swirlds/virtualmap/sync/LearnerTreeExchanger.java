// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.sync;

import static com.swirlds.logging.legacy.LogMarker.RECONNECT;

import com.swirlds.virtualmap.MerklePathUtils;
import com.swirlds.virtualmap.VirtualMap;
import com.swirlds.virtualmap.VirtualMapLearner;
import com.swirlds.virtualmap.datasource.VirtualLeafBytes;
import com.swirlds.virtualmap.internal.reconnect.NodeTraversalOrder;
import com.swirlds.virtualmap.internal.reconnect.PullVirtualTreeRequest;
import com.swirlds.virtualmap.internal.reconnect.PullVirtualTreeResponse;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hiero.base.crypto.Cryptography;
import org.hiero.base.crypto.Hash;

/**
 * Class for learner handle merkle tree node exchanges.
 * <p>
 * It uses {@link NodeTraversalOrder} to provide the next paths to request from teacher via {@link #getNextPathsToSend()}.
 * Responses from teacher should be handled via {@link #responseReceived(PullVirtualTreeResponse)}.
 */
public final class LearnerTreeExchanger {

    private static final Logger logger = LogManager.getLogger(LearnerTreeExchanger.class);

    /**
     * The reconnect helper that manages hashing and lifecycle for this learner reconnect operation.
     */
    private final VirtualMapLearner vmapLearner;

    /**
     * Node traversal order. Defines the order in which node requests will be sent to the teacher.
     */
    private final NodeTraversalOrder traversalOrder;

    private final LearnerSyncMetrics stats;

    /**
     * Responses from teacher may come in a different order than they are sent by learner. The order
     * is important for hashing, so it's restored using this queue of the first paths of leaf requests.
     * Leaves are requested in ascending path order. Once hashing is improved to work with unsorted dirty
     * leaves stream, this code may be cleaned up.
     */
    private final Queue<Long> anticipatedLeafPaths = new ConcurrentLinkedDeque<>();

    /// Related to [#anticipatedLeafPaths]. If a response is received out of order, it's temporarily stored
    /// in this map, by its first path.
    ///
    /// This map can't hold more than [#leafBacklogThrottleThreshold] responses, since it only holds responses
    /// to leaf requests that are not applied yet. Its size is reported as `responsesWaiting` in the
    /// periodic status log.
    private final Map<Long, PullVirtualTreeResponse> responses = new ConcurrentHashMap<>();

    private final AtomicBoolean lastLeafSent = new AtomicBoolean(false);

    /// Returned by [#getNextPathsToSend()] when no path is available at the moment.
    private static final long[] NO_PATHS = new long[0];

    /// The largest number of nodes requested in one request.
    private final int maxPathsPerRequest;

    /// Per sender thread buffer for internal paths taken from the traversal order. Paths are copied to a new
    /// array only if there are any, so senders that poll for paths when none are available don't create garbage.
    private final ThreadLocal<long[]> internalPathBuffer;

    /// While the [#leafBacklog] is at this threshold or above, [#getNextPathsToSend()] doesn't return leaf paths.
    /// Flusher backpressure throttles both receiving and hashing, but it doesn't keep hashing up with receiving.
    /// Without this threshold, leaves that are received faster than they are hashed pile up in memory, either in
    /// [#responses] or in the hasher. Dirty leaves leave the backlog only when they are flushed, so the threshold
    /// must be large enough for the backlog to fill a flush, see [LearningSynchronizer].
    private final int leafBacklogThrottleThreshold;

    /// Number of leaves requested from the teacher, but not stored to disk yet. Incremented when a leaf is
    /// requested. Decremented when a clean leaf response is applied, since a clean leaf is already on disk, or
    /// when a dirty leaf is flushed together with its hash.
    private final LongAdder leafBacklog = new LongAdder();

    /**
     * How often the applier thread logs the state of the leaf pipeline (responses waiting, hashing buffer,
     * chunk status, flusher) during reconnect.
     */
    private static final long STATUS_LOG_INTERVAL_NANOS = Duration.ofSeconds(60).toNanos();

    private VirtualMap.Metadata teacherMetadata = new VirtualMap.Metadata();

    /**
     * Create a new {@link LearnerTreeExchanger}.
     *
     * @param vmapLearner
     * 		The reconnect helper managing this learner reconnect operation. Cannot be null.
     * @param traversalOrder
     *      the traversal order defining which paths to request
     * @param stats
     *      a ReconnectMapStats object to collect reconnect metrics
     * @param leafBacklogThrottleThreshold
     *      the leaf backlog at which the learner stops requesting leaves, see
     *      {@code reconnect.learner.leafBacklogThrottleThreshold}
     * @param maxPathsPerRequest
     *      the largest number of nodes to request in one request, see
     *      {@code reconnect.learner.maxPathsPerRequest}
     */
    public LearnerTreeExchanger(
            @NonNull final VirtualMapLearner vmapLearner,
            @NonNull final NodeTraversalOrder traversalOrder,
            @NonNull final LearnerSyncMetrics stats,
            final int leafBacklogThrottleThreshold,
            final int maxPathsPerRequest) {
        this.vmapLearner = Objects.requireNonNull(vmapLearner, "vmapLearner is null");
        this.traversalOrder = Objects.requireNonNull(traversalOrder, "traversalOrder is null");
        this.stats = Objects.requireNonNull(stats, "mapStats is null");
        if (leafBacklogThrottleThreshold <= 0) {
            throw new IllegalArgumentException(
                    "leafBacklogThrottleThreshold must be positive: " + leafBacklogThrottleThreshold);
        }
        this.leafBacklogThrottleThreshold = leafBacklogThrottleThreshold;
        if ((maxPathsPerRequest <= 0) || (maxPathsPerRequest > PullVirtualTreeRequest.MAX_PATHS)) {
            throw new IllegalArgumentException("maxPathsPerRequest must be from 1 to "
                    + PullVirtualTreeRequest.MAX_PATHS + ": " + maxPathsPerRequest);
        }
        this.maxPathsPerRequest = maxPathsPerRequest;
        this.internalPathBuffer = ThreadLocal.withInitial(() -> new long[maxPathsPerRequest]);
    }

    /**
     * Initialize the exchanger with the root response from the teacher.
     * This will initialize the traversal order and the learner with the teacher's leaf key range, and handle the root response.
     *
     * @param rootResponse root information from teacher
     */
    public void init(PullVirtualTreeResponse rootResponse) {
        // init with teacher key range
        final long firstLeafPath = rootResponse.firstLeafPath();
        final long lastLeafPath = rootResponse.lastLeafPath();
        teacherMetadata = new VirtualMap.Metadata(firstLeafPath, lastLeafPath);

        traversalOrder.start(
                vmapLearner.getOriginalMetadata().getFirstLeafPath(),
                vmapLearner.getOriginalMetadata().getLastLeafPath(),
                firstLeafPath,
                lastLeafPath);
        vmapLearner.init(firstLeafPath, lastLeafPath, storedLeaves -> leafBacklog.add(-storedLeaves));
        handleResponse(rootResponse);
    }

    VirtualMap onSuccessfulComplete() {
        return vmapLearner.finish();
    }

    void abortOnException() {
        vmapLearner.abortOnException();
    }

    /**
     * Determines if a given path refers to a leaf of the teacher tree.
     *
     * @param path a path
     * @return true if a leaf path, false if internal node
     */
    public boolean isLeafOnTeacher(long path) {
        return teacherMetadata.isLeaf(path);
    }

    /**
     * Returns the next paths to request from the teacher in one request, up to {@link #maxPathsPerRequest}. They
     * are either internal nodes only or leaves only: internal nodes while the traversal order has them, taken in
     * one call, then leaves, taken one after another. A request for leaves is added to the queue of anticipated
     * leaf requests.
     *
     * <p>This method is called concurrently from multiple threads.
     *
     * @return the next paths to request, an empty array if no path is available at the moment, but may be later,
     *     or null if there is nothing left to request
     */
    @Nullable
    public long[] getNextPathsToSend() {
        // If the last leaf request has been sent, don't send anything else
        if (lastLeafSent.get()) {
            return null;
        }
        final long[] internalPaths = internalPathBuffer.get();
        final int internalCount = traversalOrder.getNextInternalPathsToSend(internalPaths, 0, maxPathsPerRequest);
        if (internalCount > 0) {
            assert noLeavesOnTeacher(internalPaths, internalCount);
            return Arrays.copyOf(internalPaths, internalCount);
        }
        if (internalCount != MerklePathUtils.INVALID_PATH) {
            // More internal nodes may be available later
            return NO_PATHS;
        }
        long[] paths = null;
        int count = 0;
        synchronized (this) {
            // Backpressure: don't request more leaves until some of the requested ones are stored. Checked
            // under the lock, so concurrent senders overshoot the threshold by less than one request
            if (leafBacklog.sum() >= leafBacklogThrottleThreshold) {
                return NO_PATHS;
            }
            while (count < maxPathsPerRequest) {
                final long leafPath = traversalOrder.getNextLeafPathToSend();
                if (leafPath == MerklePathUtils.INVALID_PATH) {
                    // All subsequent calls to getNextPathsToSend() return null, so there is no need to check
                    // lastLeafSent.get() here again
                    lastLeafSent.set(true);
                    break;
                }
                if (leafPath < 0) {
                    // More leaves may be available later
                    break;
                }
                assert isLeafOnTeacher(leafPath);
                if (paths == null) {
                    paths = new long[maxPathsPerRequest];
                }
                paths[count++] = leafPath;
            }
            if (count == 0) {
                return lastLeafSent.get() ? null : NO_PATHS;
            }
            anticipatedLeafPaths.add(paths[0]);
            leafBacklog.add(count);
        }
        return trim(paths, count);
    }

    private boolean noLeavesOnTeacher(final long[] paths, final int count) {
        for (int i = 0; i < count; i++) {
            if (isLeafOnTeacher(paths[i])) {
                return false;
            }
        }
        return true;
    }

    private static long[] trim(final long[] paths, final int count) {
        return (count == paths.length) ? paths : Arrays.copyOf(paths, count);
    }

    /**
     * Returns traversal statistics collected by the traversal order.
     *
     * @return traversal statistics summary, see {@link NodeTraversalOrder#getStatistics()}
     */
    public String getTraversalStatistics() {
        return traversalOrder.getStatistics();
    }

    public void onRequestSend() {
        stats.incrementTransfersFromLearner();
    }

    // This method is called concurrently from multiple threads and called for non-root nodes (internal and leaves)
    public void responseReceived(final PullVirtualTreeResponse response) {
        final long responsePath = response.paths()[0];
        if (!isLeafOnTeacher(responsePath)) {
            handleResponse(response);
        } else {
            // The ordered hash-feed is performed by the dedicated applier thread (see applierLoop),
            // which drains this map in anticipatedLeafPaths FIFO order. Receiver threads stay free to
            // keep draining the socket instead of blocking on a long contiguous-backlog drain.
            //
            // Publish before the store below: the store may block on flusher backpressure until the running
            // flush completes. If the response were published after that, the applier would stall on this
            // path for the whole flush, while other receivers keep filling the map.
            responses.put(responsePath, response);
            // Eager, order-independent store: stale-key tracking + leaf store, done in parallel on this
            // receiver the moment the leaf arrives. Only the ordered hash-feed (dirtyLeafReceived, on the
            // applier) is deferred. nodeReceived is a no-op for leaf paths, so it is not needed here.
            // storeDirtyLeaf() may block, while the flusher is busy and the next batch is already full.
            // This backpressure intentionally throttles receiving to the disk write rate.
            if (teacherMetadata.getLastLeafPath() > 0) {
                for (final VirtualLeafBytes<?> leaf : response.leaves()) {
                    vmapLearner.storeDirtyLeaf(leaf);
                }
            }
        }
    }

    /**
     * Dedicated, single-threaded loop that feeds leaf responses to the hasher in
     * {@link #anticipatedLeafPaths} FIFO order. Exactly one thread (this one) ever drains the FIFO,
     * so leaf apply remains single-threaded — identical to the previous inline behaviour, just
     * relocated off the receiver threads so a long contiguous-backlog drain can no longer block a
     * receiver from reading the socket (which would stall the TCP window and throttle the teacher).
     *
     * @param receiveTasksDone latch counted down as each receiver task finishes; when it reaches zero
     *                         no further responses will arrive, so once the FIFO is drained the loop exits
     */
    void applierLoop(final CountDownLatch receiveTasksDone) {
        final ApplierStatus status = new ApplierStatus();
        // Phase 1 — steady state. Drain the FIFO head whenever its response has been published,
        // otherwise spin. Runs until either the work group interrupts us (a sibling task failed) or
        // every receiver has finished (latch zero) after the last leaf request was sent. The latter is
        // the terminal condition: each receiver publishes into `responses` before counting the latch
        // down, so once the count is zero every response that will ever arrive is already in the map.
        while (!Thread.currentThread().isInterrupted() && (!lastLeafSent.get() || receiveTasksDone.getCount() != 0)) {
            final Long head = anticipatedLeafPaths.peek();
            final PullVirtualTreeResponse r = (head == null) ? null : responses.remove(head);
            if (r == null) {
                final long parkStart = System.nanoTime();
                LockSupport.parkNanos(50_000L); // head not yet received; nothing to drain this pass
                status.parked(head, parkStart, System.nanoTime());
                continue;
            }
            final long applyStart = System.nanoTime();
            handleResponse(r);
            anticipatedLeafPaths.remove();
            status.applied(applyStart, System.nanoTime(), r.paths().length);
        }

        // If we exited because of an interrupt (sibling failure), the work group is tearing down —
        // do not drain; just return and let it complete.
        if (Thread.currentThread().isInterrupted()) {
            return;
        }

        // Phase 2 — drain the tail. The terminal condition held on exit, so both maps are frozen: no
        // receiver can publish again. Every remaining anticipated path must therefore already have its
        // response in the map. A missing one is a lost response / protocol violation — fail the
        // reconnect rather than leave a leaf unsupplied (a silently corrupt tree).
        for (Long path = anticipatedLeafPaths.poll(); path != null; path = anticipatedLeafPaths.poll()) {
            final PullVirtualTreeResponse r = responses.remove(path);
            if (r == null) {
                throw new MerkleSynchronizationException(
                        "Reconnect ended with an undrained leaf path " + path + " whose response was never received");
            }
            final long applyStart = System.nanoTime();
            handleResponse(r);
            status.applied(applyStart, System.nanoTime(), r.paths().length);
        }
        status.log(System.nanoTime(), null, 0);
    }

    /**
     * Applier-thread-local counters, periodically logged to diagnose where the leaf pipeline is
     * bottlenecked: the applier waiting for the next leaf response (parked), the applier blocked on
     * the hashing buffer (most of the apply time), or the flusher. Only accessed by the applier thread.
     */
    private final class ApplierStatus {
        private long appliedLeaves;
        private long applyNanos;
        private long parkedNanos;
        private long lastLogNanos = System.nanoTime();
        // The head path the applier is waiting for, and since when; INVALID_PATH if not waiting
        private long waitingHeadPath = MerklePathUtils.INVALID_PATH;
        private long waitingSinceNanos;

        void parked(final Long head, final long parkStart, final long now) {
            parkedNanos += now - parkStart;
            final long headPath = (head == null) ? MerklePathUtils.INVALID_PATH : head;
            if (headPath != waitingHeadPath) {
                waitingHeadPath = headPath;
                waitingSinceNanos = parkStart;
            }
            maybeLog(now);
        }

        void applied(final long applyStart, final long now, final int leaves) {
            appliedLeaves += leaves;
            applyNanos += now - applyStart;
            waitingHeadPath = MerklePathUtils.INVALID_PATH;
            maybeLog(now);
        }

        private void maybeLog(final long now) {
            if (now - lastLogNanos >= STATUS_LOG_INTERVAL_NANOS) {
                log(now, (waitingHeadPath == MerklePathUtils.INVALID_PATH) ? null : waitingHeadPath, waitingSinceNanos);
            }
        }

        void log(final long now, final Long headPath, final long headWaitStart) {
            lastLogNanos = now;
            logger.info(
                    RECONNECT.getMarker(),
                    "Learner leaf pipeline: appliedLeaves={}, leafBacklog={} (throttle threshold {}), "
                            + "responsesWaiting={}, "
                            + "applyMillis={}, parkedMillis={}, waitingForPath={}, waitingMillis={}, "
                            + "hashingBuffer={}, chunk status: {}, flusher: {}",
                    appliedLeaves,
                    leafBacklog.sum(),
                    leafBacklogThrottleThreshold,
                    responses.size(),
                    TimeUnit.NANOSECONDS.toMillis(applyNanos),
                    TimeUnit.NANOSECONDS.toMillis(parkedNanos),
                    headPath,
                    (headPath == null) ? 0 : TimeUnit.NANOSECONDS.toMillis(now - headWaitStart),
                    vmapLearner.getHashingBufferSize(),
                    traversalOrder.getStatus(),
                    vmapLearner.getFlusherStatus());
        }
    }

    private void handleResponse(final PullVirtualTreeResponse response) {
        // Root node was exchanged synchronously in exchangeRootNode() before any tasks started,
        // so by the time this is called from parallel tasks the root has already been processed.
        if (teacherMetadata.getLastLeafPath() <= 0) {
            return;
        }
        stats.incrementTransfersFromTeacher();
        response.forEachNode(this::handleNode);
    }

    private void handleNode(final long path, final boolean isClean, @Nullable final VirtualLeafBytes<?> leafData) {
        traversalOrder.nodeReceived(path, isClean);
        if (isLeafOnTeacher(path)) {
            if (!isClean) {
                if (leafData == null) {
                    throw new MerkleSynchronizationException("No leaf data in the response for dirty leaf " + path);
                }
                // The store (stale-key tracking + updateLeaf) already ran eagerly in responseReceived.
                // Here, on the applier in FIFO order, do only the ordered hash-feed. May block if
                // hashing is slower than ingest.
                vmapLearner.dirtyLeafReceived(leafData);
            } else {
                // A clean leaf is already on disk, so it leaves the backlog here
                leafBacklog.decrement();
            }
            stats.incrementLeafData(isClean);
        } else {
            stats.incrementInternalHashes(isClean);
        }
    }

    /**
     * Get the hashes of nodes, in the order of their paths. A node beyond the original tree gets a
     * {@link Cryptography#NULL_HASH null hash}. A hash chunk is looked up once for consecutive paths in it.
     *
     * @param originalNodePaths the node paths in the original tree
     * @return the hashes of the nodes
     */
    public List<Hash> getNodeHashes(@NonNull final long[] originalNodePaths) {
        // The paths are of _ORIGINAL_ nodes. This method is only called for the original state from the original tree
        final Hash[] hashes = vmapLearner.findHashes(originalNodePaths);
        final long lastLeafPath = vmapLearner.getOriginalMetadata().getLastLeafPath();
        final List<Hash> result = new ArrayList<>(hashes.length);
        for (int i = 0; i < hashes.length; i++) {
            final long path = originalNodePaths[i];
            // Make sure the path is valid for the original state
            if (path > lastLeafPath) {
                result.add(Cryptography.NULL_HASH);
                continue;
            }
            // The hash must have been specified by this point. The original tree was hashed before
            // we started running on the learner, so either the hash is in cache or on disk, but it
            // definitely exists at this point. If it is null, something bad happened elsewhere.
            if (hashes[i] == null) {
                throw new MerkleSynchronizationException("Node found, but hash was null. path=" + path);
            }
            result.add(hashes[i]);
        }
        return result;
    }
}
