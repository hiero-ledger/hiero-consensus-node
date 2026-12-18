// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.internal.reconnect;

import static com.swirlds.logging.legacy.LogMarker.RECONNECT;

import com.swirlds.virtualmap.MerklePathUtils;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.util.Deque;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongFieldUpdater;
import java.util.concurrent.atomic.LongAdder;
import java.util.stream.LongStream;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Virtual node traversal policy, which sends requests to the teacher rank by rank,
 * internal nodes first, then leaves. After a request for an internal node is sent,
 * no requests for the node's children (leaves or internals) are sent till the
 * response is received from the teacher. If the response is clean, the node is
 * added to the list of clean nodes, and no more requests in the node's sub-tree
 * are sent. If the response is dirty, node's children are sent to the teacher.
 *
 * <p>There are two edge strategies while sending internal nodes. If the policy is
 * to send child nodes without waiting for responses for parent nodes, the changes
 * are redundant clean nodes will be sent. On the other hand, if a node is only
 * sent after it's parent is confirmed to be dirty by the teacher, it would result
 * in too much waiting, and overall throughput would be low. That's why the current
 * implementation is somewhat in between. For every internal node, this class waits
 * for the teacher to confirm it's clean or dirty. If a node is dirty, its child
 * nodes are sent to the teacher, but not immediate children, but the grand children
 * several ranks lower in the tree. Drill-down stops {@link #BOTTOM_GAP} ranks above the
 * leaf rank, where a dirty node causes all its leaves to be sent.
 *
 * <p>When leaves are processed, the policy is to wait till they have a clean parent
 * anywhere up in the tree (in this case, the leaves will be skipped, no requests to
 * the teacher), or there is a dirty parent node a few ranks above the leaves.
 *
 * <p>Tree processing is done in chunks. First, the chunk root rank is fixed, this is
 * where every chunk's root paths are. Then a chunk containing the first leaf path is
 * processed, both internals and leaves. Then the next chunk, and the next one, till
 * the chunk, which contains the last leaf. Each chunk maintains its own set of
 * accumulated clean and dirty nodes (see {@link ChunkState}). Since chunk subtrees
 * are disjoint, these sets are scoped to a single chunk and discarded once the chunk's
 * leaves are fully processed, ensuring that memory usage stays bounded.
 *
 * <p>One more optimization is effective processing of the beginning or the end of
 * the leaf path range. If the range is [N, 2N] on the learner, and [N+X, 2N+2X] on
 * the teacher (which means, the teacher has X more leaves than the learner), then
 * all leaves in range [2N+1, 2N+2X] are known to be dirty, no need to send any
 * internals in the corresponding sub-tree.
 */
public class TopToBottomTraversalOrder implements NodeTraversalOrder {

    /**
     * The number of ranks to skip, when a response for a dirty node is received from the
     * teacher. This means, all grand children at node's rank + RANK_STEP are sent.
     */
    private static final int RANK_STEP = 3;

    /**
     * Default chunk height. If the tree is large enough, the chunk root rank is the last
     * leaf rank minus DEFAULT_CHUNK_HEIGHT. Chunks that cover leaves at the first leaf
     * rank are one rank smaller. If the tree is less than DEFAULT_CHUNK_HEIGHT ranks,
     * the chunk root rank is 1, and chunk heights are adjusted accordingly.
     */
    private static final int DEFAULT_CHUNK_HEIGHT = 23;

    /**
     * The distance between the lowest checked internal rank and the chunk leaf rank. A dirty internal
     * at this distance isn't drilled down further. Instead, all its {@code 2^BOTTOM_GAP} leaves are sent.
     *
     * <p>A smaller gap sends fewer clean leaves under dirty internals, but more internal requests at the
     * lowest checked rank. Gap 2 minimizes the total number of requests for dirty leaf fractions from
     * about 0.01% to about 30%. Compared to gap 3, it needs 8-13% fewer requests at 1-10% dirty leaves.
     * Gap 1 is never better than gap 2.
     */
    private static final int BOTTOM_GAP = 2;

    private static final Logger logger = LogManager.getLogger(TopToBottomTraversalOrder.class);

    /**
     * Size of per-distance statistics arrays. Paths are longs, so no rank, and therefore no distance
     * from an internal node to a leaf rank, can exceed 63.
     */
    private static final int MAX_RANK_DISTANCE = 64;

    /**
     * Returns the number of ranks between a chunk root and the rank, where the chunk's initial
     * internals are seeded.
     *
     * <p>The lowest checked rank is {@link #BOTTOM_GAP} ranks above the chunk leaf rank, and dirty
     * internals are drilled down by {@link #RANK_STEP} ranks. The seed rank is therefore the highest
     * rank at or below the chunk midpoint, which is a multiple of {@code RANK_STEP} ranks above the
     * lowest checked rank: the midpoint, or up to {@code RANK_STEP - 1} ranks below it. Seeding below
     * rather than above the midpoint doesn't add a drill-down step, but increases the number of seeded
     * internals by up to {@code 2^(RANK_STEP - 1)} times.
     *
     * @param chunkHeight the number of ranks between the chunk root and the chunk leaf rank, at least 3
     * @return the seed rank offset from the chunk root rank
     */
    static int seedRankOffset(final int chunkHeight) {
        final int midpoint = chunkHeight / 2;
        final int lowestCheckedOffset = chunkHeight - BOTTOM_GAP;
        assert lowestCheckedOffset >= midpoint : "Chunk height is too small: " + chunkHeight;
        return lowestCheckedOffset - (lowestCheckedOffset - midpoint) / RANK_STEP * RANK_STEP;
    }

    // ═══════════════════════════════════════════════════════════════════════
    // Statistics
    // ═══════════════════════════════════════════════════════════════════════

    /**
     * Response statistics for chunks, whose leaves are at a single leaf rank. Internal response counts
     * are indexed by the distance from the internal node rank to the chunk leaf rank. Leaf counts only
     * include leaves within the old leaf path range, i.e. leaves checked via internal node responses.
     *
     * <p>The dirty fraction of internals at distance {@code d} estimates the dirty leaf fraction
     * {@code p}: a node is dirty if any of its {@code 2^d} leaves is dirty, so the expected dirty
     * fraction of all nodes at that distance is {@code 1 - (1 - p)^(2^d)}.
     */
    private static final class LeafRankStats {

        // LongAdders rather than atomics: internal responses are recorded concurrently by all receiver
        // threads, and most of them hit the same one or two distances
        final LongAdder[] internals = newAdders();
        final LongAdder[] cleanInternals = newAdders();
        final LongAdder leaves = new LongAdder();
        final LongAdder cleanLeaves = new LongAdder();

        private static LongAdder[] newAdders() {
            final LongAdder[] adders = new LongAdder[MAX_RANK_DISTANCE];
            for (int i = 0; i < adders.length; i++) {
                adders[i] = new LongAdder();
            }
            return adders;
        }

        void appendTo(final StringBuilder sb, final int leafRank) {
            sb.append("leaf rank ").append(leafRank).append(": leaves=").append(leaves.sum());
            sb.append(", cleanLeaves=").append(cleanLeaves.sum());
            sb.append(", internals by distance to leaf rank (total/clean)=[");
            boolean first = true;
            for (int distance = MAX_RANK_DISTANCE - 1; distance >= 0; distance--) {
                final long total = internals[distance].sum();
                if (total == 0) {
                    continue;
                }
                if (!first) {
                    sb.append(", ");
                }
                first = false;
                sb.append(distance).append('=').append(total).append('/').append(cleanInternals[distance].sum());
            }
            sb.append(']');
        }
    }

    /** Stats for chunks with leaves at {@link #firstLeafRank}, if it differs from {@link #lastLeafRank}. */
    private final LeafRankStats firstLeafRankStats = new LeafRankStats();

    /** Stats for chunks with leaves at {@link #lastLeafRank}. */
    private final LeafRankStats lastLeafRankStats = new LeafRankStats();

    /** Responses for leaves outside the old leaf path range. Such leaves are sent without checks. */
    private final LongAdder outOfRangeLeaves = new LongAdder();

    /** Internal node responses received after their chunks were completed. */
    private final LongAdder staleInternals = new LongAdder();

    /** The number of chunks created, including pre-fetched chunks. */
    private final LongAdder chunks = new LongAdder();

    // ═══════════════════════════════════════════════════════════════════════
    // Per-chunk state
    // ═══════════════════════════════════════════════════════════════════════

    /**
     * A concurrent FIFO queue of paths, stored as ranges of consecutive paths. Paths are added a range at a
     * time and taken one at a time.
     *
     * <p>Internal paths are always queued in ranges: a chunk's seed internals, and the {@code 2^RANK_STEP}
     * grandchildren of a dirty internal. All receiver threads add to and all sender threads take from the
     * current chunk's queue, so an entry per range rather than per path cuts queue operations and contention
     * several times. Paths aren't boxed either.
     */
    static final class PathRanges {

        private static final class Range {

            private static final AtomicLongFieldUpdater<Range> NEXT =
                    AtomicLongFieldUpdater.newUpdater(Range.class, "next");

            final long last;

            /**
             * The next path to take. May grow past {@code last}, when several threads claim paths from the range
             * at once. The range is exhausted once it's past {@code last}.
             */
            volatile long next;

            Range(final long first, final long last) {
                this.next = first;
                this.last = last;
            }

            long remaining() {
                return Math.max(0, last - next + 1);
            }
        }

        private final Queue<Range> ranges = new ConcurrentLinkedQueue<>();

        /**
         * Adds paths from {@code first} to {@code last}, inclusive, to the end of the queue.
         */
        void add(final long first, final long last) {
            assert first <= last : "Empty range " + first + ".." + last;
            ranges.add(new Range(first, last));
        }

        /**
         * Takes the next path from the queue. Called concurrently from multiple threads.
         *
         * @return the next path, or {@link MerklePathUtils#INVALID_PATH} if the queue is empty
         */
        long poll() {
            for (final Range range : ranges) {
                if (range.next > range.last) {
                    // Exhausted, and the thread that took its last path is removing it
                    continue;
                }
                final long path = Range.NEXT.getAndIncrement(range);
                if (path <= range.last) {
                    if (path == range.last) {
                        // Exactly one thread takes the last path, and it removes the exhausted range. The range is
                        // at or near the head of the queue, so the removal doesn't scan far
                        ranges.remove(range);
                    }
                    return path;
                }
                // Other threads took the rest of the range, try the next one
            }
            return MerklePathUtils.INVALID_PATH;
        }

        /**
         * Takes up to {@code max} next paths from the queue and puts them into {@code paths}, starting at index
         * {@code from}. Paths are taken from a range with a single atomic operation, so taking several paths at
         * once is much cheaper than calling {@link #poll()} for each. Called concurrently from multiple threads.
         *
         * @return the number of paths taken, zero if the queue is empty
         */
        int poll(final long[] paths, final int from, final int max) {
            int count = 0;
            for (final Range range : ranges) {
                if (count == max) {
                    break;
                }
                if (range.next > range.last) {
                    // Exhausted, and the thread that took its last path is removing it
                    continue;
                }
                final int wanted = max - count;
                // This thread claims paths [first, first + wanted), possibly past the end of the range
                final long first = Range.NEXT.getAndAdd(range, wanted);
                final long last = Math.min(range.last, first + wanted - 1);
                for (long path = first; path <= last; path++) {
                    paths[from + count++] = path;
                }
                if ((first <= range.last) && (last == range.last)) {
                    // Claims of all threads are disjoint, so exactly one of them includes the last path, and that
                    // thread removes the exhausted range, like in poll()
                    ranges.remove(range);
                }
            }
            return count;
        }

        /**
         * Returns the number of paths in the queue. Takes time proportional to the number of ranges.
         */
        long size() {
            long size = 0;
            for (final Range range : ranges) {
                size += range.remaining();
            }
            return size;
        }

        boolean isEmpty() {
            return size() == 0;
        }

        /**
         * Returns the number of ranges in the queue, including exhausted ranges not removed yet. For tests.
         */
        int rangeCount() {
            return ranges.size();
        }

        /**
         * Returns the paths in the queue, in order. For tests.
         */
        long[] toArray() {
            return ranges.stream()
                    .flatMapToLong(r -> LongStream.rangeClosed(r.next, r.last))
                    .toArray();
        }
    }

    /**
     * Encapsulates all mutable state that is scoped to a single chunk. A new instance
     * is created for every chunk and discarded once the chunk's leaves are fully processed.
     */
    static final class ChunkState {

        /**
         * Node path of this chunk's root
         */
        final long chunkRootPath;

        /**
         * The rightmost descendant of this chunk's root at the leaf rank. For the last
         * chunk in the traversal, this value may exceed the tree's {@code lastLeafPath}
         * — callers must clamp against {@code lastLeafPath} when iterating leaves.
         */
        final long chunkLastLeafPath;

        /**
         * The leaf rank of this chunk (either firstLeafRank or lastLeafRank)
         */
        final int chunkLastRank;

        /**
         * The rank at which initial chunk internals are seeded, equal to
         * {@code chunkRootRank + seedRankOffset(chunkLastRank - chunkRootRank)} — the midpoint of
         * the chunk, or up to {@code RANK_STEP - 1} ranks below it. Used by
         * {@code skipCleanPaths} to bound how far up the tree it walks looking for clean ancestors.
         */
        final int chunkFirstCheckedRank;

        /**
         * Clean internal nodes for this chunk. Used by {@code skipCleanPaths} to skip
         * subtrees known to be identical on learner and teacher.
         */
        final Set<Long> cleanPaths = ConcurrentHashMap.newKeySet();

        /**
         * Dirty internal nodes within RANK_STEP of the leaf rank for this chunk. Together
         * with {@code cleanPaths}, used to determine whether a leaf can be sent or must wait.
         */
        final Set<Long> someDirtyPaths = ConcurrentHashMap.newKeySet();

        /**
         * Queue of internal node paths to send to the teacher for this chunk. Initially
         * populated with the chunk's seed internals, then extended via dirty drill-down.
         */
        final PathRanges internals = new PathRanges();

        /**
         * Creates a fully-initialized chunk state with its initial internals already seeded.
         *
         * @param chunkRootPath    the root path of this chunk
         * @param chunkLastRank    the leaf rank of this chunk
         * @param oldFirstLeafPath the first leaf path of the old range (teacher's leaf path range)
         * @param oldLastLeafPath  the last leaf path of the old range (teacher's leaf path range)
         */
        ChunkState(
                final long chunkRootPath,
                final int chunkLastRank,
                final long oldFirstLeafPath,
                final long oldLastLeafPath) {
            this.chunkRootPath = chunkRootPath;
            this.chunkLastRank = chunkLastRank;
            final int chunkRootRank = MerklePathUtils.getRank(chunkRootPath);
            this.chunkLastLeafPath =
                    MerklePathUtils.getRightGrandChildPath(chunkRootPath, chunkLastRank - chunkRootRank);

            final int chunkHeight = chunkLastRank - chunkRootRank;
            final int skipRanks = seedRankOffset(chunkHeight);
            this.chunkFirstCheckedRank = chunkRootRank + skipRanks;
            final long firstPath = MerklePathUtils.getLeftGrandChildPath(chunkRootPath, skipRanks);
            final long lastPath = MerklePathUtils.getRightGrandChildPath(chunkRootPath, skipRanks);
            // Seed an internal only if part of its leaf subtree is within the old range. If its
            // leaves are entirely before oldFirstLeafPath or after oldLastLeafPath they are sent
            // dirty by position (fast path) and this internal's response is never consulted.
            addInternals(firstPath, lastPath, Long.MAX_VALUE, oldFirstLeafPath, oldLastLeafPath);
        }

        /**
         * Queues internals from {@code first} to {@code last} at the same rank, except those after
         * {@code lastInternal} and those whose leaves are all outside the old leaf range. Leaf ranges of
         * consecutive internals are consecutive too, so the queued internals are consecutive, and are
         * queued as a single range.
         */
        void addInternals(
                final long first,
                final long last,
                final long lastInternal,
                final long oldFirstLeafPath,
                final long oldLastLeafPath) {
            long from = first;
            while ((from <= last)
                    && ((from > lastInternal)
                            || allLeavesOutsideOldRange(from, chunkLastRank, oldFirstLeafPath, oldLastLeafPath))) {
                from++;
            }
            long to = Math.min(last, lastInternal);
            while ((to >= from) && allLeavesOutsideOldRange(to, chunkLastRank, oldFirstLeafPath, oldLastLeafPath)) {
                to--;
            }
            if (from <= to) {
                internals.add(from, to);
            }
        }
    }

    // ═══════════════════════════════════════════════════════════════════════
    // Global (tree-level) state — not per-chunk
    // ═══════════════════════════════════════════════════════════════════════

    /**
     * When the number of nodes is low, it doesn't make sense to use chunks, just send all
     * leaves without any internal nodes.
     */
    private volatile boolean simpleMode = false;

    private volatile long oldFirstLeafPath;
    private volatile long oldLastLeafPath;
    private volatile long firstLeafPath;
    private volatile long lastLeafPath;

    /** The rank of the first leaf path (teacher's leaf path range) */
    private volatile int firstLeafRank;
    /**
     * The rank of the last leaf path (teacher's leaf path range). It may be equal to
     * firstLeafRank or firstLeafRank + 1.
     */
    private volatile int lastLeafRank;

    /** The rank of chunk root nodes. Same for all chunks. */
    private volatile int chunkRootRank;

    /**
     * Leaf path tracker. Leaf requests are sent to the teacher in ascending path order.
     * When {@link #getNextLeafPathToSend()} is called, it checks a leaf at this current
     * path. If the leaf is clean (has a clean parent), the current path is increased to
     * skip all clean leaves. If the leaf has a dirty parent in someDirtyPaths, it's sent
     * to the teacher. Otherwise, no leaf requests are sent, and this traversal order is
     * queried again later. When this current leaf path reaches lastLeafPath + 1, no more
     * requests are sent to the teacher.
     */
    private final AtomicLong currentLeafPath = new AtomicLong();

    /**
     * Active chunk(s). Head = the current chunk whose leaves are being processed.
     * Subsequent entries are pre-fetched chunks whose internals have been seeded
     * but whose leaf phase has not started yet. Empty in simple mode.
     */
    private final Deque<ChunkState> activeChunks = new ConcurrentLinkedDeque<>();

    /**
     * Active chunks by their root paths, to find the chunk of an internal node response without scanning
     * {@link #activeChunks}, which may hold hundreds of pre-fetched chunks. Root paths of active chunks are
     * unique, see {@link #crossesRankBoundary}. Always updated together with {@link #activeChunks}, see
     * {@link #addChunk} and {@link #pollCurrentChunk}.
     */
    private final Map<Long, ChunkState> chunksByRoot = new ConcurrentHashMap<>();

    /**
     * Adds a chunk to the end of {@link #activeChunks}. The chunk is added to {@link #chunksByRoot} first,
     * so responses for its internals always find it.
     */
    private void addChunk(final ChunkState chunk) {
        final ChunkState previous = chunksByRoot.put(chunk.chunkRootPath, chunk);
        assert previous == null : "Duplicate active chunk root " + chunk.chunkRootPath;
        activeChunks.addLast(chunk);
    }

    /**
     * Removes the current chunk from the head of {@link #activeChunks}.
     */
    private void pollCurrentChunk() {
        final ChunkState chunk = activeChunks.pollFirst();
        if (chunk != null) {
            chunksByRoot.remove(chunk.chunkRootPath, chunk);
        }
    }

    /**
     * Set to {@code true} when the current chunk's leaf phase stalls (parent status unknown);
     * cleared to {@code false} only inside {@link #getNextLeafPathToSend()}, when a leaf becomes
     * sendable or the chunk completes.
     *
     * <p>Read by {@link #getNextInternalPathToSend()} to gate access to pre-fetched chunks'
     * internals. The current chunk's own internals (including dirty drill-down) always have
     * priority; pre-fetched chunks' internals are returned only while this flag is {@code true}.
     *
     * <p>Priority is soft, not immediate: the sender exhausts {@link #getNextInternalPathToSend()}
     * before it calls {@link #getNextLeafPathToSend()}, and only the latter clears this flag. So
     * once the current chunk's own internals are drained, the sender returns <em>every</em>
     * pre-fetched internal currently queued before the next leaf call clears the flag — not just
     * one. Current-chunk leaves therefore regain priority only after that queued pre-fetch backlog
     * drains. Leaf FIFO order is unaffected (leaves are still produced in ascending order); internal
     * send order is unconstrained, so this is a throughput/latency trade-off, not a correctness issue.
     *
     * <p>Concurrency: a stale {@code true} lets the sender drain the queued pre-fetch internals
     * before the flag clears; a stale {@code false} skips pre-fetch for one internal check and is
     * re-set on the next {@link #getNextLeafPathToSend()}. Both are benign.
     */
    private volatile boolean currentChunkStalled = false;

    @Override
    public void start(
            final long oldFirstLeafPath,
            final long oldLastLeafPath,
            final long firstLeafPath,
            final long lastLeafPath) {
        this.oldFirstLeafPath = oldFirstLeafPath;
        this.oldLastLeafPath = oldLastLeafPath;
        this.firstLeafPath = firstLeafPath;
        this.lastLeafPath = lastLeafPath;

        currentLeafPath.set(firstLeafPath);

        firstLeafRank = MerklePathUtils.getRank(firstLeafPath);
        lastLeafRank = MerklePathUtils.getRank(lastLeafPath);

        if (firstLeafRank < 10) {
            simpleMode = true;
        } else {
            chunkRootRank = Math.max(1, lastLeafRank - DEFAULT_CHUNK_HEIGHT);
            final long startingLeaf = Math.max(firstLeafPath, oldFirstLeafPath);
            final int chunkLastRank = MerklePathUtils.getRank(startingLeaf);
            final long chunkRootPath = MerklePathUtils.getGrandParentPath(startingLeaf, chunkLastRank - chunkRootRank);
            addChunk(new ChunkState(chunkRootPath, chunkLastRank, oldFirstLeafPath, oldLastLeafPath));
            chunks.increment();

            // Tree geometry. Together with traversal statistics (see getStatistics()), it's enough to
            // estimate the dirty leaf fraction and how many requests were spent at every rank
            logger.info(
                    RECONNECT.getMarker(),
                    "Pull start: learner leaves=[{}, {}], teacher leaves=[{}, {}], chunk root rank={}, "
                            + "bottom gap={}, seed ranks: {} (leaf rank {} chunks), {} (leaf rank {} chunks)",
                    oldFirstLeafPath,
                    oldLastLeafPath,
                    firstLeafPath,
                    lastLeafPath,
                    chunkRootRank,
                    BOTTOM_GAP,
                    chunkRootRank + seedRankOffset(firstLeafRank - chunkRootRank),
                    firstLeafRank,
                    chunkRootRank + seedRankOffset(lastLeafRank - chunkRootRank),
                    lastLeafRank);
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>Example: {@code chunks=64, outOfRangeLeaves=6020576, staleInternals=0; leaf rank 29:
     * leaves=192910932, cleanLeaves=158307125, internals by distance to leaf rank (total/clean)=[11=..., 8=...,
     * 5=..., 2=...]; leaf rank 28: ...}. Leaf rank statistics are reported for the last leaf rank first.
     */
    @Override
    public String getStatistics() {
        if (simpleMode) {
            return "simple mode";
        }
        final StringBuilder sb = new StringBuilder();
        sb.append("chunks=").append(chunks.sum());
        sb.append(", outOfRangeLeaves=").append(outOfRangeLeaves.sum());
        sb.append(", staleInternals=").append(staleInternals.sum());
        sb.append("; ");
        lastLeafRankStats.appendTo(sb, lastLeafRank);
        if (firstLeafRank != lastLeafRank) {
            sb.append("; ");
            firstLeafRankStats.appendTo(sb, firstLeafRank);
        }
        return sb.toString();
    }

    /**
     * {@inheritDoc}
     *
     * <p>Reports the number of active chunks (the current chunk plus pre-fetched ones) and the total sizes of
     * their state, which is kept until each chunk's leaves are processed: internals not sent yet, clean
     * internals, and dirty internals near the leaf rank. Example: {@code activeChunks=3, queuedInternals=120,
     * cleanPaths=5321, someDirtyPaths=874}. Counting queued internals takes time proportional to their number,
     * the other sizes are cheap.
     */
    @Override
    public String getStatus() {
        if (simpleMode) {
            return "";
        }
        int chunkCount = 0;
        long queuedInternals = 0;
        long cleanPathCount = 0;
        long someDirtyPathCount = 0;
        for (final ChunkState chunk : activeChunks) {
            chunkCount++;
            queuedInternals += chunk.internals.size();
            cleanPathCount += chunk.cleanPaths.size();
            someDirtyPathCount += chunk.someDirtyPaths.size();
        }
        return "activeChunks=" + chunkCount
                + ", queuedInternals=" + queuedInternals
                + ", cleanPaths=" + cleanPathCount
                + ", someDirtyPaths=" + someDirtyPathCount;
    }

    private LeafRankStats statsForLeafRank(final int leafRank) {
        return (leafRank == lastLeafRank) ? lastLeafRankStats : firstLeafRankStats;
    }

    private void recordLeafResponse(final long path, final boolean isClean) {
        if ((path < oldFirstLeafPath) || (path > oldLastLeafPath)) {
            outOfRangeLeaves.increment();
            return;
        }
        final LeafRankStats stats = statsForLeafRank(MerklePathUtils.getRank(path));
        stats.leaves.increment();
        if (isClean) {
            stats.cleanLeaves.increment();
        }
    }

    private void recordInternalResponse(final ChunkState chunk, final int rank, final boolean isClean) {
        final int distance = chunk.chunkLastRank - rank;
        if ((distance < 0) || (distance >= MAX_RANK_DISTANCE)) {
            return;
        }
        final LeafRankStats stats = statsForLeafRank(chunk.chunkLastRank);
        stats.internals[distance].increment();
        if (isClean) {
            stats.cleanInternals[distance].increment();
        }
    }

    /**
     * Finds the active chunk whose subtree contains the given internal path.
     *
     * @param path an internal node path; its rank must be greater than {@code chunkRootRank}
     * @return the owning {@link ChunkState}, or {@code null} if no active chunk owns the path
     *         (its chunk was already completed and popped — a benign race with in-flight responses)
     * @throws IllegalStateException if {@code path} is at or above the chunk root rank
     */
    @Nullable
    private ChunkState findOwningChunk(final long path) {
        final int rank = MerklePathUtils.getRank(path);
        if (rank <= chunkRootRank) {
            throw new IllegalStateException("Path " + path + " (rank " + rank + ") is at or above chunk root rank "
                    + chunkRootRank + " — not part of any chunk's subtree");
        }
        final long ancestor = MerklePathUtils.getGrandParentPath(path, rank - chunkRootRank);
        final ChunkState chunk = chunksByRoot.get(ancestor);
        if (chunk != null) {
            return chunk;
        }

        // No active chunk owns this path. Reachable only for INTERNAL responses (nodeReceived
        // returns early for leaves before findOwningChunk), and it is safe:
        //
        // A chunk completes via clean-skip — skipCleanPaths resolves its remaining leaves without
        // sending them and WITHOUT waiting on the internals it already requested. So a chunk can be
        // complete and popped while some of its internal responses are still in flight; response
        // reordering under load widens this window.
        //
        // Discarding is correct: a late internal response only writes cleanPaths/someDirtyPaths,
        // which gate FUTURE leaf sends for this chunk. A popped chunk has none, so the write is
        // inert. Returning null (vs. throwing) is what keeps this race from killing reconnect.
        logger.trace(
                RECONNECT.getMarker(),
                "Ignoring stale nodeReceived for path {} (rank {}): owning chunk already popped " + "(activeChunks={})",
                path,
                rank,
                activeChunks.size());
        return null;
    }

    @Override
    public void nodeReceived(final long path, final boolean isClean) {
        if (path == 0) {
            return;
        }
        final boolean isLeaf = path >= firstLeafPath;
        assert isLeaf || !simpleMode : "No internal responses are expected in the simple mode";
        if (isLeaf) {
            recordLeafResponse(path, isClean);
            return;
        }
        final ChunkState chunk = findOwningChunk(path);
        if (chunk == null) {
            staleInternals.increment();
            return; // stale response for a completed chunk
        }
        final int rank = MerklePathUtils.getRank(path);
        recordInternalResponse(chunk, rank, isClean);
        if (isClean) {
            chunk.cleanPaths.add(path);
        } else if (rank >= chunk.chunkLastRank - RANK_STEP) {
            chunk.someDirtyPaths.add(path);
        } else {
            final long left = MerklePathUtils.getLeftGrandChildPath(path, RANK_STEP);
            final long right = MerklePathUtils.getRightGrandChildPath(path, RANK_STEP);
            final long lastChunkInternal =
                    Math.min(firstLeafPath - 1, MerklePathUtils.getParentPath(chunk.chunkLastLeafPath));
            // Also skip drill-down children whose subtree is entirely outside the old range —
            // a dirty internal straddling a boundary produces children on both sides, and the
            // out-of-range ones classify only fast-path leaves.
            chunk.addInternals(left, right, lastChunkInternal, oldFirstLeafPath, oldLastLeafPath);
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>Takes a single path via {@link #getNextInternalPathsToSend(long[], int, int)}, which the learner uses.
     */
    @Override
    public long getNextInternalPathToSend() {
        final long[] path = new long[1];
        final int count = getNextInternalPathsToSend(path, 0, 1);
        return (count > 0) ? path[0] : count;
    }

    /**
     * {@inheritDoc}
     *
     * <p>Paths are taken from the chunks' internal queues a range at a time, see {@link PathRanges}. Never
     * returns {@link #PATH_NOT_AVAILABLE_YET}: when there are no internal paths, the learner proceeds to leaves.
     */
    @Override
    public int getNextInternalPathsToSend(final long[] paths, final int from, final int max) {
        if (simpleMode) {
            return (int) MerklePathUtils.INVALID_PATH;
        }
        long leafPath = currentLeafPath.get();
        if ((leafPath < oldFirstLeafPath) || (leafPath > oldLastLeafPath)) {
            // Proceed to leaves
            return (int) MerklePathUtils.INVALID_PATH;
        }
        // The current chunk's own internals are always sent first, regardless of currentChunkStalled.
        // This is not just stall handling: on chunk entry (and right after promotion) the flag is false
        // but no leaf can yet be classified clean/dirty — the chunk's seeded internals must go out and be
        // answered before getNextLeafPathToSend can make progress. This queue also carries dirty
        // drill-down children (added by nodeReceived), which confirm the next band of leaves and so must
        // precede leaf sends to keep the pipeline full. Sending leaves ahead of these would force an
        // unnecessary stall per chunk.
        int count = 0;
        final ChunkState current = activeChunks.peekFirst();
        if (current != null) {
            count = current.internals.poll(paths, from, max);
        }
        // Pre-fetched chunks' internals: returned only while the current chunk's leaf phase is
        // stalled. The flag is cleared only in getNextLeafPathToSend(), and the sender exhausts this
        // method before calling that one — so once the current chunk's own internals are drained,
        // every queued pre-fetch internal is returned before the next leaf call clears the flag, not
        // just one. Current-chunk leaves regain priority only after that backlog drains. Harmless:
        // internal send order is unconstrained and leaf FIFO order is unaffected.
        if ((count < max) && currentChunkStalled) {
            for (final ChunkState chunk : activeChunks) {
                count += chunk.internals.poll(paths, from + count, max - count);
                if (count == max) {
                    break;
                }
            }
        }
        // Zero paths: proceed to leaves
        return (count > 0) ? count : (int) MerklePathUtils.INVALID_PATH;
    }

    @Override
    public long getNextLeafPathToSend() {
        long leafPath = currentLeafPath.get();
        if (leafPath > lastLeafPath) {
            // Processing is over, this method must return INVALID_PATH
            return MerklePathUtils.INVALID_PATH;
        }
        if (simpleMode) {
            currentLeafPath.set(leafPath + 1);
            return leafPath;
        }
        if ((leafPath < oldFirstLeafPath) || (leafPath > oldLastLeafPath)) {
            // Leaves before or after the old path range are all known to be dirty
            currentLeafPath.set(leafPath + 1);
            return leafPath;
        }
        final ChunkState chunk = activeChunks.peekFirst();
        assert chunk != null : "activeChunks must not be empty outside simpleMode";
        // Skip all clean leaf paths starting from the current path
        leafPath = skipCleanPaths(chunk, leafPath);
        if (leafPath == MerklePathUtils.INVALID_PATH) {
            // The current chunk is finished because skipCleanPaths skipped all its remaining
            // leaves as clean (INVALID_PATH) — it completes WITHOUT sending those leaves and
            // WITHOUT waiting on the internals that would have classified them, so this chunk's
            // seeded/drill-down internal requests may still be unanswered and in flight. (This is
            // the all-clean-skip completion; a chunk that finishes by sending its last leaf has,
            // by contrast, already received that leaf's governing internal responses.) Pop the
            // chunk now — for both the last-chunk (return) and promote paths — and advance the
            // popped-rightmost watermark, so a late in-flight internal response for this chunk is
            // recognized as stale by findOwningChunk (returns null → discarded) rather than
            // triggering its "no owning chunk" IllegalStateException. Response reordering under
            // load makes such late arrivals routine, not exceptional.
            pollCurrentChunk();

            leafPath = chunk.chunkLastLeafPath + 1;
            if (leafPath > lastLeafPath) {
                // This was the last chunk. Advance past the end so the next call terminates at the
                // top-of-method guard (the deque is now empty).
                currentLeafPath.set(leafPath);
                return MerklePathUtils.INVALID_PATH;
            }
            // Current chunk complete; its leaf stall (if any) is over.
            currentChunkStalled = false;
            if (activeChunks.isEmpty()) {
                // No pre-fetched chunk available — compute the next one.
                final ChunkState next = computeNextChunk(chunk);
                assert next != null : "computeNextChunk returned null despite leafPath <= lastLeafPath";
                addChunk(next);
            }
            currentLeafPath.set(leafPath);
            // Proceed to internal nodes of the new chunk
            return PATH_NOT_AVAILABLE_YET;
        }
        // leafPath is not clean: either dirty (a parent is in someDirtyPaths) or unknown.
        if (!hasDirtyParentWithinRankStep(chunk, leafPath)) {
            // Neither clean nor dirty. Parent status unknown — stall, and seed the next chunk's
            // internals so the wire stays busy while we wait for the current chunk's responses.
            currentChunkStalled = true;
            seedNextPrefetchChunk();
            currentLeafPath.set(leafPath);
            return PATH_NOT_AVAILABLE_YET;
        }
        // Leaf has a dirty parent — send it. End any active stall.
        currentChunkStalled = false;
        currentLeafPath.set(leafPath + 1);
        return leafPath;
    }

    // ═══════════════════════════════════════════════════════════════════════
    // Chunk computation and pre-fetch helpers
    // ═══════════════════════════════════════════════════════════════════════

    /**
     * Returns {@code true} if the chunk immediately following {@code lastChunk} crosses the
     * rank-change boundary — i.e., incrementing the chunk root path
     * ({@code lastChunk.chunkRootPath + 1}) lands at a rank higher than {@code chunkRootRank}.
     * This happens exactly once per traversal, where chunks transition from
     * {@code firstLeafRank} to {@code lastLeafRank}.
     *
     * <p>At that boundary, {@link #computeNextChunk} wraps the incremented root back via
     * {@code getParentPath()} to a root path already used by the pre-boundary chunk. During
     * promotion that is safe (the pre-boundary chunk has already been popped). During
     * pre-fetch it is not: if both chunks are live in {@link #activeChunks} simultaneously,
     * {@link #findOwningChunk} — which routes by {@code chunkRootPath} — would match the
     * earlier chunk and misroute the post-boundary chunk's responses, stalling it
     * indefinitely. Pre-fetch therefore must not seed across this boundary.
     */
    private boolean crossesRankBoundary(final ChunkState lastChunk) {
        return MerklePathUtils.getRank(lastChunk.chunkRootPath + 1) != chunkRootRank;
    }

    /**
     * Computes the {@link ChunkState} for the chunk immediately following the given chunk.
     * Handles the rank-change boundary where chunks transition from {@code firstLeafRank}
     * to {@code lastLeafRank}. Returns {@code null} if the tree has no more chunks
     * (i.e., {@code lastChunk} already covers the last leaf path).
     */
    @Nullable
    private ChunkState computeNextChunk(final ChunkState lastChunk) {
        if (lastChunk.chunkLastLeafPath + 1 > lastLeafPath) {
            return null;
        }
        long nextChunkRootPath = lastChunk.chunkRootPath + 1;
        int nextChunkLastRank = lastChunk.chunkLastRank;
        if (crossesRankBoundary(lastChunk)) {
            assert MerklePathUtils.getRank(nextChunkRootPath) == chunkRootRank + 1;
            nextChunkRootPath = MerklePathUtils.getParentPath(nextChunkRootPath);
            assert lastChunk.chunkLastRank == firstLeafRank;
            nextChunkLastRank = lastLeafRank;
        }
        chunks.increment();
        return new ChunkState(nextChunkRootPath, nextChunkLastRank, oldFirstLeafPath, oldLastLeafPath);
    }

    /**
     * Seeds one pre-fetch chunk at the tail of the deque, if there are more chunks to process within
     * the old leaf range and the next chunk does not cross the rank-change boundary.
     *
     * <p>At most one chunk is seeded per invocation: seeding allocates a {@link ChunkState} and
     * inserts its initial internals ({@code 2^seedRankOffset} entries) under the view's sync lock, so
     * seeding several at once would hold that lock proportionally longer and block other senders.
     * Sender threads cycle back quickly, so a subsequent stall seeds the subsequent chunk if still
     * warranted. Pre-fetch is unbounded — sustained stalls grow the deque one chunk per stall.
     *
     * <p>Two gates apply here that promotion does not need:
     * <ul>
     *   <li>The next chunk's leaves must not be entirely past {@code oldLastLeafPath} — such leaves are
     *       sent immediately as dirty without internal queries, so pre-fetching their internals would
     *       waste bandwidth.</li>
     *   <li>The next chunk must not cross the rank-change boundary (see {@link #crossesRankBoundary}) —
     *       seeding across it would place two chunks with the same root path in the deque and misroute
     *       responses.</li>
     * </ul>
     */
    private void seedNextPrefetchChunk() {
        final ChunkState lastInDeque = activeChunks.peekLast();
        assert lastInDeque != null : "activeChunks must not be empty when seeding pre-fetch";
        if (lastInDeque.chunkLastLeafPath + 1 > oldLastLeafPath) {
            return;
        }
        if (crossesRankBoundary(lastInDeque)) {
            return;
        }
        final ChunkState prefetched = computeNextChunk(lastInDeque);
        if (prefetched != null) {
            addChunk(prefetched);
        }
    }

    // ═══════════════════════════════════════════════════════════════════════
    // Clean path optimization
    // ═══════════════════════════════════════════════════════════════════════

    /**
     * Skip all clean paths starting from the given path at the same rank, up until the limit. If
     * all paths are clean up to and including the limit, MerklePathUtils.INVALID_PATH is returned.
     *
     * <p>The limit is clamped to {@code lastLeafPath}. For the final chunk in the traversal,
     * {@code chunk.chunkLastLeafPath} is the rightmost descendant of the chunk root at the leaf
     * rank by pure path geometry and may exceed the tree's real {@code lastLeafPath} (see the
     * {@code chunkLastLeafPath} field javadoc).
     */
    private long skipCleanPaths(final ChunkState chunk, long path) {
        final long limit = Math.min(chunk.chunkLastLeafPath, lastLeafPath);
        long result = skipCleanPath(chunk, path);
        while ((result < limit) && (result != path)) {
            path = result;
            result = skipCleanPath(chunk, path);
        }
        return (result <= limit) ? result : MerklePathUtils.INVALID_PATH;
    }

    /**
     * For a given path, find its highest parent path in cleanPaths. If such a parent exists,
     * skip all paths at the original path's rank in the parent sub-tree and return the first
     * path after that. If no clean parent is found, the original path is returned.
     */
    private long skipCleanPath(final ChunkState chunk, final long path) {
        assert path > 0;
        final int rank = MerklePathUtils.getRank(path);
        long parent = MerklePathUtils.getParentPath(path);
        int parentRank = rank - 1;
        long cleanParent = MerklePathUtils.INVALID_PATH;
        while (parentRank >= chunk.chunkFirstCheckedRank) {
            if (chunk.cleanPaths.contains(parent)) {
                cleanParent = parent;
                break;
            }
            parent = MerklePathUtils.getParentPath(parent);
            parentRank--;
        }
        final long result;
        if (cleanParent == MerklePathUtils.INVALID_PATH) {
            // no clean parent found
            result = path;
        } else {
            result = MerklePathUtils.getRightGrandChildPath(cleanParent, rank - parentRank) + 1;
        }
        assert result >= path;
        return result;
    }

    /**
     * Returns {@code true} if any of the {@code RANK_STEP} ancestors immediately above the
     * given leaf path — its parent, grandparent, and so on up to {@code RANK_STEP} ranks —
     * is in the chunk's {@code someDirtyPaths}. The leaf itself is not checked.
     *
     * <p>This mirrors the dirty drill-down bound: when a dirty internal is found, its
     * grandchildren {@code RANK_STEP} ranks below are queued (see {@link #nodeReceived}),
     * so a leaf is known to be dirty exactly when one of its nearest {@code RANK_STEP}
     * ancestors is a confirmed-dirty internal.
     */
    private boolean hasDirtyParentWithinRankStep(final ChunkState chunk, final long leafPath) {
        long parentPath = MerklePathUtils.getParentPath(leafPath);
        for (int i = 0; i < RANK_STEP; i++) {
            if (chunk.someDirtyPaths.contains(parentPath)) {
                return true;
            }
            parentPath = MerklePathUtils.getParentPath(parentPath);
        }
        return false;
    }

    /**
     * Returns {@code true} if every leaf beneath {@code internalPath} lies entirely outside the old
     * leaf range {@code [oldFirstLeafPath, oldLastLeafPath]} — all such leaves are sent dirty by
     * position via the fast path in {@link #getNextLeafPathToSend()} and never trigger an internal
     * query, so the teacher's response for this internal is never consulted and requesting it only
     * wastes bandwidth.
     *
     * <p>Makes explicit an assumption the traversal already relies on: leaves before
     * {@code oldFirstLeafPath} or after {@code oldLastLeafPath} are resolved purely by position.
     *
     * <p>Conservative: skips an internal only when its ENTIRE subtree is on one side of the old range.
     * A straddling internal is kept, so this can never drop an internal needed to classify a leaf.
     *
     * @param internalPath an internal node path within a chunk
     * @param leafRank     the leaf rank of the chunk containing this internal ({@code chunkLastRank})
     */
    private static boolean allLeavesOutsideOldRange(
            final long internalPath, final int leafRank, final long oldFirstLeafPath, final long oldLastLeafPath) {
        final int ranksToLeaf = leafRank - MerklePathUtils.getRank(internalPath);
        if (ranksToLeaf < 0) {
            return false; // at or below the leaf rank — geometry does not apply; keep it
        }
        final long leftmostLeaf = MerklePathUtils.getLeftGrandChildPath(internalPath, ranksToLeaf);
        final long rightmostLeaf = MerklePathUtils.getRightGrandChildPath(internalPath, ranksToLeaf);
        return (leftmostLeaf > oldLastLeafPath) || (rightmostLeaf < oldFirstLeafPath);
    }
}
