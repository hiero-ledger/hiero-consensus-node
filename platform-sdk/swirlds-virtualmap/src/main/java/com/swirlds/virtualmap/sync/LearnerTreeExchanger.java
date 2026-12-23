// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.sync;

import static com.swirlds.logging.legacy.LogMarker.RECONNECT;

import com.swirlds.virtualmap.VirtualMap;
import com.swirlds.virtualmap.VirtualMapLearner;
import com.swirlds.virtualmap.datasource.VirtualLeafBytes;
import com.swirlds.virtualmap.internal.reconnect.NodeRange;
import com.swirlds.virtualmap.internal.reconnect.NodeTraversalOrder;
import com.swirlds.virtualmap.internal.reconnect.PullVirtualTreeResponse;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.time.Duration;
import java.util.ArrayList;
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
 * It uses {@link NodeTraversalOrder} to provide the next node ranges to request from teacher via
 * {@link #takeRangesToSend(List)}.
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
     * is important for hashing, so it's restored using this queue of requested leaf ranges. Leaf ranges
     * are requested in ascending path order. Once hashing is improved to work with unsorted dirty leaves
     * stream, this code may be cleaned up.
     */
    private final Queue<NodeRange> anticipatedLeafRanges = new ConcurrentLinkedDeque<>();

    /// Related to [#anticipatedLeafRanges]. If a response is received out of order, it's temporarily stored
    /// in this map.
    ///
    /// This map can't hold more than [#leafBacklogThrottleThreshold] responses, since it only holds responses
    /// to leaf requests that are not applied yet. Its size is reported as `responsesWaiting` in the
    /// periodic status log.
    private final Map<NodeRange, PullVirtualTreeResponse> responses = new ConcurrentHashMap<>();

    private final AtomicBoolean lastLeafSent = new AtomicBoolean(false);

    /// While the [#leafBacklog] is at this threshold or above, [#takeRangesToSend(List)] doesn't take leaf ranges.
    /// Flusher backpressure throttles both receiving and hashing, but it doesn't keep hashing up with receiving.
    /// Without this threshold, leaves that are received faster than they are hashed pile up in memory, either in
    /// [#responses] or in the hasher. Dirty leaves leave the backlog only when they are flushed, so the threshold
    /// must be large enough for the backlog to fill a flush, see [LearningSynchronizer].
    private final int leafBacklogThrottleThreshold;

    /// Number of leaves requested from the teacher, but not stored to disk yet. Incremented when a leaf is
    /// requested. Decremented when a clean leaf response is applied, since a clean leaf is already on disk, or
    /// when a dirty leaf is flushed together with its hash.
    private final LongAdder leafBacklog = new LongAdder();

    /// The maximum number of leaf ranges [#takeRangesToSend(List)] takes at once, under the lock
    private final int leafRangeBatchSize;

    /// The number of times leaf ranges were taken, and the number of leaf ranges taken, for the status log.
    /// Guarded by `this`
    private long leafRangeTakes;

    private long leafRangesTaken;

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
     * @param leafRangeBatchSize
     *      the maximum number of leaf ranges to take at once, see {@code reconnect.learner.leafRangeBatchSize}
     */
    public LearnerTreeExchanger(
            @NonNull final VirtualMapLearner vmapLearner,
            @NonNull final NodeTraversalOrder traversalOrder,
            @NonNull final LearnerSyncMetrics stats,
            final int leafBacklogThrottleThreshold,
            final int leafRangeBatchSize) {
        this.vmapLearner = Objects.requireNonNull(vmapLearner, "vmapLearner is null");
        this.traversalOrder = Objects.requireNonNull(traversalOrder, "traversalOrder is null");
        this.stats = Objects.requireNonNull(stats, "mapStats is null");
        if (leafBacklogThrottleThreshold <= 0) {
            throw new IllegalArgumentException(
                    "leafBacklogThrottleThreshold must be positive: " + leafBacklogThrottleThreshold);
        }
        this.leafBacklogThrottleThreshold = leafBacklogThrottleThreshold;
        if (leafRangeBatchSize <= 0) {
            throw new IllegalArgumentException("leafRangeBatchSize must be positive: " + leafRangeBatchSize);
        }
        this.leafRangeBatchSize = leafRangeBatchSize;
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
     * Takes the next node ranges to request from the teacher, and adds them to the given list. Internal ranges
     * come first, one at a time. Otherwise, up to {@code reconnect.learner.leafRangeBatchSize} leaf ranges are
     * taken at once, under one lock, so that send threads take the lock less often. A leaf range holds only
     * leaves, and is added to the queue of anticipated leaf ranges. The caller must request all ranges it
     * takes, in the list order.
     *
     * <p>This method is called concurrently from multiple threads.
     *
     * @param ranges the list to add the ranges to
     * @return false if there is nothing left to request, true otherwise. If true, but no ranges are added,
     *     ranges may be available later
     */
    public boolean takeRangesToSend(@NonNull final List<NodeRange> ranges) {
        // If the last leaf range request has been sent, don't send anything else
        if (lastLeafSent.get()) {
            return false;
        }
        final NodeRange internals = traversalOrder.getNextInternalRangeToSend();
        if (internals != null) {
            assert !internals.isEmpty() && !isLeafRange(internals) : "Wrong internal range: " + internals;
            ranges.add(internals);
            return true;
        }
        // No internal nodes to send at the moment, proceed to leaves
        synchronized (this) {
            // If the last leaf range is taken by another thread meanwhile, getNextLeafRangeToSend() returns
            // null again, so there is no need to check lastLeafSent.get() here again
            int taken = 0;
            // Backpressure: don't request more leaves until some of the requested ones are stored. Checked
            // under the lock for every range, so the backlog overshoots the threshold by less than one range
            while ((taken < leafRangeBatchSize) && (leafBacklog.sum() < leafBacklogThrottleThreshold)) {
                final NodeRange leaves = traversalOrder.getNextLeafRangeToSend();
                if (leaves == null) {
                    lastLeafSent.set(true);
                    break;
                }
                if (leaves.isEmpty()) {
                    // The next leaves aren't known yet
                    break;
                }
                assert isLeafRange(leaves);
                anticipatedLeafRanges.add(leaves);
                leafBacklog.add(leaves.count());
                ranges.add(leaves);
                taken++;
            }
            if (taken > 0) {
                leafRangeTakes++;
                leafRangesTaken += taken;
            }
            return (taken > 0) || !lastLeafSent.get();
        }
    }

    /**
     * @return the number of times leaf ranges were taken, and the number of leaf ranges taken, for the status log
     */
    private synchronized String getLeafRangeTakeStatus() {
        return "leafRangeTakes=" + leafRangeTakes + ", leafRangesTaken=" + leafRangesTaken;
    }

    /**
     * Determines if a node range holds leaves of the teacher tree. Traversal orders return ranges of either
     * leaves only or internal nodes only, so only the first node of the range is checked.
     *
     * @param range a node range
     * @return true if the range holds leaves, false if internal nodes
     */
    private boolean isLeafRange(final NodeRange range) {
        final boolean isLeaf = isLeafOnTeacher(range.firstPath());
        assert isLeaf == isLeafOnTeacher(range.lastPath()) : "Range of both leaves and internal nodes: " + range;
        return isLeaf;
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
        if (!isLeafRange(response.range())) {
            handleResponse(response);
        } else {
            // The ordered hash-feed is performed by the dedicated applier thread (see applierLoop),
            // which drains this map in anticipatedLeafRanges FIFO order. Receiver threads stay free to
            // keep draining the socket instead of blocking on a long contiguous-backlog drain.
            //
            // Publish before the store below: the store may block on flusher backpressure until the running
            // flush completes. If the response were published after that, the applier would stall on this
            // path for the whole flush, while other receivers keep filling the map.
            responses.put(response.range(), response);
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
     * {@link #anticipatedLeafRanges} FIFO order. Exactly one thread (this one) ever drains the FIFO,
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
            final NodeRange head = anticipatedLeafRanges.peek();
            final PullVirtualTreeResponse r = (head == null) ? null : responses.remove(head);
            if (r == null) {
                final long parkStart = System.nanoTime();
                LockSupport.parkNanos(50_000L); // head not yet received; nothing to drain this pass
                status.parked(head, parkStart, System.nanoTime());
                continue;
            }
            final long applyStart = System.nanoTime();
            handleResponse(r);
            anticipatedLeafRanges.remove();
            status.applied(applyStart, System.nanoTime());
        }

        // If we exited because of an interrupt (sibling failure), the work group is tearing down —
        // do not drain; just return and let it complete.
        if (Thread.currentThread().isInterrupted()) {
            return;
        }

        // Phase 2 — drain the tail. The terminal condition held on exit, so both maps are frozen: no
        // receiver can publish again. Every remaining anticipated range must therefore already have its
        // response in the map. A missing one is a lost response / protocol violation — fail the
        // reconnect rather than leave a leaf unsupplied (a silently corrupt tree).
        for (NodeRange range = anticipatedLeafRanges.poll(); range != null; range = anticipatedLeafRanges.poll()) {
            final PullVirtualTreeResponse r = responses.remove(range);
            if (r == null) {
                throw new MerkleSynchronizationException(
                        "Reconnect ended with an undrained leaf range " + range + " whose response was never received");
            }
            final long applyStart = System.nanoTime();
            handleResponse(r);
            status.applied(applyStart, System.nanoTime());
        }
        status.log(System.nanoTime(), null, 0);
    }

    /**
     * Applier-thread-local counters, periodically logged to diagnose where the leaf pipeline is
     * bottlenecked: the applier waiting for the next leaf response (parked), the applier blocked on
     * the hashing buffer (most of the apply time), or the flusher. Only accessed by the applier thread.
     */
    private final class ApplierStatus {
        private long appliedRanges;
        private long applyNanos;
        private long parkedNanos;
        private long lastLogNanos = System.nanoTime();
        // The head range the applier is waiting for, and since when; null if not waiting
        private NodeRange waitingHead;
        private long waitingSinceNanos;

        void parked(@Nullable final NodeRange head, final long parkStart, final long now) {
            parkedNanos += now - parkStart;
            if (!Objects.equals(head, waitingHead)) {
                waitingHead = head;
                waitingSinceNanos = parkStart;
            }
            maybeLog(now);
        }

        void applied(final long applyStart, final long now) {
            appliedRanges++;
            applyNanos += now - applyStart;
            waitingHead = null;
            maybeLog(now);
        }

        private void maybeLog(final long now) {
            if (now - lastLogNanos >= STATUS_LOG_INTERVAL_NANOS) {
                log(now, waitingHead, waitingSinceNanos);
            }
        }

        void log(final long now, @Nullable final NodeRange head, final long headWaitStart) {
            lastLogNanos = now;
            logger.info(
                    RECONNECT.getMarker(),
                    "Learner leaf pipeline: appliedRanges={}, {}, leafBacklog={} (throttle threshold {}), "
                            + "responsesWaiting={}, "
                            + "applyMillis={}, parkedMillis={}, waitingForRange={}, waitingMillis={}, "
                            + "hashingBuffer={}, chunk status: {}, flusher: {}, old leaf reads: {}",
                    appliedRanges,
                    getLeafRangeTakeStatus(),
                    leafBacklog.sum(),
                    leafBacklogThrottleThreshold,
                    responses.size(),
                    TimeUnit.NANOSECONDS.toMillis(applyNanos),
                    TimeUnit.NANOSECONDS.toMillis(parkedNanos),
                    head,
                    (head == null) ? 0 : TimeUnit.NANOSECONDS.toMillis(now - headWaitStart),
                    vmapLearner.getHashingBufferSize(),
                    traversalOrder.getStatus(),
                    vmapLearner.getFlusherStatus(),
                    vmapLearner.getOldLeafReaderStatus());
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
     * Get the hashes of the nodes in a range, in path order. A node beyond the original tree gets a
     * {@link Cryptography#NULL_HASH null hash}. Hash chunks are looked up once for all the range's nodes in them.
     *
     * @param range the node range, with paths in the original tree
     * @return the hashes of the nodes
     */
    public List<Hash> getNodeHashes(@NonNull final NodeRange range) {
        // The paths are of _ORIGINAL_ nodes. This method is only called for the original state from the original tree
        final Hash[] hashes = vmapLearner.findHashes(range.firstPath(), range.count());
        final long lastLeafPath = vmapLearner.getOriginalMetadata().getLastLeafPath();
        final List<Hash> result = new ArrayList<>(hashes.length);
        for (int i = 0; i < hashes.length; i++) {
            final long path = range.firstPath() + i;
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
