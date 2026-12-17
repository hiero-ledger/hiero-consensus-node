// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.sync;

import static com.swirlds.logging.legacy.LogMarker.RECONNECT;

import com.swirlds.virtualmap.VirtualMap;
import com.swirlds.virtualmap.VirtualMapLearner;
import com.swirlds.virtualmap.datasource.VirtualLeafBytes;
import com.swirlds.virtualmap.internal.reconnect.NodeGroup;
import com.swirlds.virtualmap.internal.reconnect.NodeTraversalOrder;
import com.swirlds.virtualmap.internal.reconnect.PullVirtualTreeResponse;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.time.Duration;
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
 * It uses {@link NodeTraversalOrder} to provide the next node group to request from teacher via
 * {@link #getNextGroupToSend()}.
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
     * is important for hashing, so it's restored using this queue of requested leaf groups. Leaf groups
     * are requested in ascending path order. Once hashing is improved to work with unsorted dirty leaves
     * stream, this code may be cleaned up.
     */
    private final Queue<NodeGroup> anticipatedLeafGroups = new ConcurrentLinkedDeque<>();

    /// Related to [#anticipatedLeafGroups]. If a response is received out of order, it's temporarily stored
    /// in this map.
    ///
    /// This map can't hold more than [#leafBacklogThrottleThreshold] responses, since it only holds responses
    /// to leaf requests that are not applied yet. Its size is reported as `responsesWaiting` in the
    /// periodic status log.
    private final Map<NodeGroup, PullVirtualTreeResponse> responses = new ConcurrentHashMap<>();

    private final AtomicBoolean lastLeafSent = new AtomicBoolean(false);

    /// While the [#leafBacklog] is at this threshold or above, [#getNextGroupToSend()] doesn't return leaf groups.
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
     */
    public LearnerTreeExchanger(
            @NonNull final VirtualMapLearner vmapLearner,
            @NonNull final NodeTraversalOrder traversalOrder,
            @NonNull final LearnerSyncMetrics stats,
            final int leafBacklogThrottleThreshold) {
        this.vmapLearner = Objects.requireNonNull(vmapLearner, "vmapLearner is null");
        this.traversalOrder = Objects.requireNonNull(traversalOrder, "traversalOrder is null");
        this.stats = Objects.requireNonNull(stats, "mapStats is null");
        if (leafBacklogThrottleThreshold <= 0) {
            throw new IllegalArgumentException(
                    "leafBacklogThrottleThreshold must be positive: " + leafBacklogThrottleThreshold);
        }
        this.leafBacklogThrottleThreshold = leafBacklogThrottleThreshold;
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
     * Returns the next node group to request from the teacher. Internal groups are returned first. A leaf group
     * holds only leaves, and is added to the queue of anticipated leaf groups.
     *
     * <p>This method is called concurrently from multiple threads.
     *
     * @return the next group to request, {@link NodeGroup#NOT_AVAILABLE_YET} if a group may be available later,
     *     or null if there is nothing left to request
     */
    @Nullable
    public NodeGroup getNextGroupToSend() {
        // If the last leaf group request has been sent, don't send anything else
        if (lastLeafSent.get()) {
            return null;
        }
        final NodeGroup internals = traversalOrder.getNextInternalGroupToSend();
        if (internals != null) {
            assert (internals == NodeGroup.NOT_AVAILABLE_YET) || !isLeafGroup(internals);
            return internals;
        }
        synchronized (this) {
            // Backpressure: don't request more leaves until some of the requested ones are stored. Checked
            // under the lock, so concurrent senders overshoot the threshold by less than one group
            if (leafBacklog.sum() >= leafBacklogThrottleThreshold) {
                return NodeGroup.NOT_AVAILABLE_YET;
            }
            // If the last leaf group is sent, all subsequent calls to getNextGroupToSend()
            // are expected to return null, so there is no need to check
            // lastLeafSent.get() here again
            final NodeGroup leaves = traversalOrder.getNextLeafGroupToSend();
            if (leaves == null) {
                lastLeafSent.set(true);
            } else if (leaves != NodeGroup.NOT_AVAILABLE_YET) {
                assert isLeafGroup(leaves);
                anticipatedLeafGroups.add(leaves);
                leafBacklog.add(leaves.size());
            }
            return leaves;
        }
    }

    /**
     * Determines if a node group holds leaves of the teacher tree. Traversal orders return groups of either
     * leaves only or internal nodes only, so only the first node of the group is checked.
     *
     * @param group a node group
     * @return true if the group holds leaves, false if internal nodes
     */
    private boolean isLeafGroup(final NodeGroup group) {
        final boolean isLeaf = isLeafOnTeacher(group.firstPath());
        assert isLeaf == isLeafOnTeacher(group.lastPath()) : "Group of both leaves and internal nodes: " + group;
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
        if (!isLeafGroup(response.group())) {
            handleResponse(response);
        } else {
            // The ordered hash-feed is performed by the dedicated applier thread (see applierLoop),
            // which drains this map in anticipatedLeafGroups FIFO order. Receiver threads stay free to
            // keep draining the socket instead of blocking on a long contiguous-backlog drain.
            //
            // Publish before the store below: the store may block on flusher backpressure until the running
            // flush completes. If the response were published after that, the applier would stall on this
            // path for the whole flush, while other receivers keep filling the map.
            responses.put(response.group(), response);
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
     * {@link #anticipatedLeafGroups} FIFO order. Exactly one thread (this one) ever drains the FIFO,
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
            final NodeGroup head = anticipatedLeafGroups.peek();
            final PullVirtualTreeResponse r = (head == null) ? null : responses.remove(head);
            if (r == null) {
                final long parkStart = System.nanoTime();
                LockSupport.parkNanos(50_000L); // head not yet received; nothing to drain this pass
                status.parked(head, parkStart, System.nanoTime());
                continue;
            }
            final long applyStart = System.nanoTime();
            handleResponse(r);
            anticipatedLeafGroups.remove();
            status.applied(applyStart, System.nanoTime());
        }

        // If we exited because of an interrupt (sibling failure), the work group is tearing down —
        // do not drain; just return and let it complete.
        if (Thread.currentThread().isInterrupted()) {
            return;
        }

        // Phase 2 — drain the tail. The terminal condition held on exit, so both maps are frozen: no
        // receiver can publish again. Every remaining anticipated group must therefore already have its
        // response in the map. A missing one is a lost response / protocol violation — fail the
        // reconnect rather than leave a leaf unsupplied (a silently corrupt tree).
        for (NodeGroup group = anticipatedLeafGroups.poll(); group != null; group = anticipatedLeafGroups.poll()) {
            final PullVirtualTreeResponse r = responses.remove(group);
            if (r == null) {
                throw new MerkleSynchronizationException(
                        "Reconnect ended with an undrained leaf group " + group + " whose response was never received");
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
        private long appliedGroups;
        private long applyNanos;
        private long parkedNanos;
        private long lastLogNanos = System.nanoTime();
        // The head group the applier is waiting for, and since when; null if not waiting
        private NodeGroup waitingHead;
        private long waitingSinceNanos;

        void parked(@Nullable final NodeGroup head, final long parkStart, final long now) {
            parkedNanos += now - parkStart;
            if (!Objects.equals(head, waitingHead)) {
                waitingHead = head;
                waitingSinceNanos = parkStart;
            }
            maybeLog(now);
        }

        void applied(final long applyStart, final long now) {
            appliedGroups++;
            applyNanos += now - applyStart;
            waitingHead = null;
            maybeLog(now);
        }

        private void maybeLog(final long now) {
            if (now - lastLogNanos >= STATUS_LOG_INTERVAL_NANOS) {
                log(now, waitingHead, waitingSinceNanos);
            }
        }

        void log(final long now, @Nullable final NodeGroup head, final long headWaitStart) {
            lastLogNanos = now;
            logger.info(
                    RECONNECT.getMarker(),
                    "Learner leaf pipeline: appliedGroups={}, leafBacklog={} (throttle threshold {}), "
                            + "responsesWaiting={}, "
                            + "applyMillis={}, parkedMillis={}, waitingForGroup={}, waitingMillis={}, "
                            + "hashingBuffer={}, chunk status: {}, flusher: {}",
                    appliedGroups,
                    leafBacklog.sum(),
                    leafBacklogThrottleThreshold,
                    responses.size(),
                    TimeUnit.NANOSECONDS.toMillis(applyNanos),
                    TimeUnit.NANOSECONDS.toMillis(parkedNanos),
                    head,
                    (head == null) ? 0 : TimeUnit.NANOSECONDS.toMillis(now - headWaitStart),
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
     * Get the hash of a node. If this view represents a tree that has null nodes within it, those nodes should cause
     * this method to return a {@link Cryptography#NULL_HASH null hash}.
     *
     * @param originalNodePath the original node path
     * @return the hash of the node
     */
    public Hash getNodeHash(final Long originalNodePath) {
        // The path given is the _ORIGINAL_ node. Each call to this
        // method will be made only for the original state from the original tree.

        // Make sure the path is valid for the original state
        if (originalNodePath > vmapLearner.getOriginalMetadata().getLastLeafPath()) {
            return Cryptography.NULL_HASH;
        }

        final Hash hash = vmapLearner.findHash(originalNodePath);
        // The hash must have been specified by this point. The original tree was hashed before
        // we started running on the learner, so either the hash is in cache or on disk, but it
        // definitely exists at this point. If it is null, something bad happened elsewhere.
        if (hash == null) {
            throw new MerkleSynchronizationException("Node found, but hash was null. path=" + originalNodePath);
        }
        return hash;
    }
}
