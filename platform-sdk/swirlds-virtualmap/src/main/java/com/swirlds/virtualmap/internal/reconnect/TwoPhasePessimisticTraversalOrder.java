// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.internal.reconnect;

import static com.swirlds.virtualmap.MerklePathUtils.ROOT_PATH;

import com.swirlds.virtualmap.MerklePathUtils;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.util.Deque;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Virtual node traversal policy to traverse the virtual tree bottom-up. It contains two phases,
 * the first includes internal nodes, the second is for leaves.
 *
 * <p>The first phase. At the leaf parent rank (the rank of the first leaf path, minus 1) all
 * internal nodes are split into chunks. Every chunk has a start rank (leaf parent rank, or
 * first leaf rank for the part of the tree on top of the last rank leaves) and width (number
 * of internal nodes in the chunk at its rank). For every chunk, its starting path is sent first,
 * this is the first path at chunk's rank.
 *
 * <p>When a response for an internal node is received from the teacher: if the node is clean,
 * and it's the left child, a request for its parent node is sent. If the parent is clean and
 * left, a request is sent for the grand parent, and so on. If the node is dirty, the next
 * request for this chunk is sent at its starting rank again, skipping all nodes in clear
 * sub-trees.
 *
 * <p>Since responses are received independently of requests, it may happen that a request
 * for every chunk are sent, but no responses are there yet. In this case, this class makes a
 * pessimistic assumption that the previously sent path is dirty, and proceeds to the next
 * path at chunk's starting rank. It may result in redundant nodes sent (a clean node is sent
 * before a response for one of its clean parents is received), but it increases overall
 * throughput.
 *
 * <p>The second phase starts when requests for all internal nodes in all chunks have been
 * sent (but responses may not have been recorded). At this phase, all leaves are traversed
 * from the first leaf path to the last leaf path, skipping paths with clean parents. At
 * this step some clean leaves may be sent redundantly, too.
 */
public class TwoPhasePessimisticTraversalOrder implements NodeTraversalOrder {

    private volatile long reconnectFirstLeafPath;
    private volatile long reconnectLastLeafPath;

    private final Set<Long> cleanNodes = ConcurrentHashMap.newKeySet();

    // Number of parent node chunks processed in parallel in phase 1
    private int chunkCount;

    // The rank of top-most nodes in every chunk. For example, if chunks are started at
    // rank 20, and there are 512 chunks, it means chunk height is 11, and chunk stop
    // rank is 9. Top-most paths of all chunks are at rank 9
    private int chunksStopRank;

    // Start ranks for every chunk. A chunk may start at first leaf rank or first leaf rank - 1
    private AtomicReferenceArray<Integer> chunkStartRanks;

    // Start path for every chunk. This path is on the chunk's start rank
    private AtomicReferenceArray<Long> chunkStartPaths;

    // Chunk width, i.e. number of paths in the chunk, at the chunk's start rank
    private AtomicReferenceArray<Long> chunkWidths;

    // For every chunk, a list of paths to check next. Initially this is a starting
    // path for every chunk. Then this list may contain clean nodes' parents. If for a chunk
    // this list is not empty, paths from the list are sent before "pessimistic" paths
    // for this chunk
    private final Deque<Long> internalsToCheck = new ConcurrentLinkedDeque<>();

    // Used during phase 2
    private long lastLeafPath = MerklePathUtils.INVALID_PATH;

    public TwoPhasePessimisticTraversalOrder() {}

    @Override
    public void start(
            final long oldFirstLeafPath,
            final long oldLastLeafPath,
            final long firstLeafPath,
            final long lastLeafPath) {
        this.reconnectFirstLeafPath = firstLeafPath;
        this.reconnectLastLeafPath = lastLeafPath;

        final int leafParentRank = MerklePathUtils.getRank(firstLeafPath) - 1;
        if (leafParentRank < 14) {
            chunkCount = 0;
            return; // no phase 1, just iterate over all leaves
        }

        // Higher the stop rank, less the number of chunks
        chunksStopRank = Math.max(leafParentRank / 2, 12);
        chunkCount = 1 << chunksStopRank;
        // Height of chunks starting from leaf parent rank. Chunks starting from first leaf rank
        // will be of minChunkHeight + 1 height
        final int minChunkHeight = leafParentRank - chunksStopRank;

        final long firstPathInLeafParentRank = MerklePathUtils.getLeftGrandChildPath(0, leafParentRank);

        chunkStartPaths = new AtomicReferenceArray<>(chunkCount);
        chunkWidths = new AtomicReferenceArray<>(chunkCount);
        chunkStartRanks = new AtomicReferenceArray<>(chunkCount);
        for (int i = 0; i < chunkCount; i++) {
            final long p = firstPathInLeafParentRank + ((long) i << minChunkHeight);
            final int startRank;
            final long startPath;
            final long chunkWidth;
            if (MerklePathUtils.getLeftChildPath(p) + (2L << minChunkHeight) <= reconnectFirstLeafPath) {
                startRank = leafParentRank + 1;
                startPath = MerklePathUtils.getLeftChildPath(p);
                chunkWidth = 2L << minChunkHeight;
            } else {
                startRank = leafParentRank;
                startPath = p;
                chunkWidth = 1L << minChunkHeight;
            }
            chunkStartPaths.set(i, startPath);
            chunkStartRanks.set(i, startRank);
            chunkWidths.set(i, chunkWidth);
            internalsToCheck.add(chunkStartPaths.get(i));
        }
    }

    @Override
    public void nodeReceived(final long path, final boolean isClean) {
        final boolean isLeaf = path >= reconnectFirstLeafPath;
        if (!isLeaf) {
            if (path != 0) {
                assert chunkCount > 0;
                final int chunk = getPathChunk(path);
                if (isClean) {
                    cleanNodes.add(path);
                    // Keep cleanNodes lean. If a parent is clean, its children are clean, too, no
                    // need to keep them in the set
                    cleanNodes.remove(MerklePathUtils.getLeftChildPath(path));
                    cleanNodes.remove(MerklePathUtils.getRightChildPath(path));
                    // If clean and left, add the parent to the list of paths to check
                    if ((path != MerklePathUtils.INVALID_PATH) && MerklePathUtils.isLeft(path)) {
                        internalsToCheck.addFirst(MerklePathUtils.getParentPath(path));
                    }
                } else {
                    // At the chunk start rank, every other path (i.e. all right paths) are skipped by
                    // default. If a left sibling is clean, there is no need to check the right sibling,
                    // as a request for the parent will be sent anyway. However, if the left sibling
                    // is dirty, the right sibling may be either dirty, or clean, so a request for it
                    // should be sent
                    final int chunkStartRank = chunkStartRanks.get(chunk);
                    final int pathRank = MerklePathUtils.getRank(path);
                    if ((pathRank == chunkStartRank) && MerklePathUtils.isLeft(path)) {
                        internalsToCheck.addLast(path + 1);
                    }
                }
            }
        }
    }

    @Override
    @Nullable
    public NodeRange getNextInternalRangeToSend() {
        final long path = getNextInternalPath();
        return (path == MerklePathUtils.INVALID_PATH) ? NOT_AVAILABLE_YET : new NodeRange(path);
    }

    @Override
    @Nullable
    public NodeRange getNextLeafRangeToSend() {
        final long path = getNextLeafPath();
        if (path == MerklePathUtils.INVALID_PATH) {
            return null;
        }
        return (path == PATH_NOT_AVAILABLE_YET) ? NOT_AVAILABLE_YET : new NodeRange(path);
    }

    private long getNextInternalPath() {
        while (true) {
            final Long pathToCheck = internalsToCheck.pollFirst();
            if (pathToCheck == null) {
                break;
            }
            if (hasCleanParent(pathToCheck)) {
                continue;
            }
            final int pathRank = MerklePathUtils.getRank(pathToCheck);
            final int chunk = getPathChunk(pathToCheck);
            if ((pathRank == chunkStartRanks.get(chunk)) && MerklePathUtils.isLeft(pathToCheck)) {
                // Pessimistic path
                long next = skipCleanPaths(pathToCheck + 2, getLastChunkPath(chunk));
                if (next != MerklePathUtils.INVALID_PATH) {
                    internalsToCheck.addLast(next);
                }
            }
            return pathToCheck;
        }
        return MerklePathUtils.INVALID_PATH;
    }

    private long getNextLeafPath() {
        long path = lastLeafPath == MerklePathUtils.INVALID_PATH ? reconnectFirstLeafPath : lastLeafPath + 1;
        if ((path > reconnectLastLeafPath) || (reconnectFirstLeafPath < 0)) {
            return MerklePathUtils.INVALID_PATH;
        }
        long result = skipCleanPaths(path, reconnectLastLeafPath);
        if (result == MerklePathUtils.INVALID_PATH) {
            // No more leaf paths to send. Set lastLeafPath to reconnectLastLeafPath + 1, so
            // all subsequent calls to this method return INVALID_PATH
            lastLeafPath = reconnectLastLeafPath + 1;
        } else {
            assert result >= reconnectFirstLeafPath;
            lastLeafPath = result;
        }
        return result;
    }

    private int getPathChunk(long path) {
        int rank = MerklePathUtils.getRank(path);
        if (rank < chunksStopRank) {
            // This may happen if the whole chunk is clean
            path = MerklePathUtils.getLeftGrandChildPath(path, chunksStopRank - rank);
            rank = chunksStopRank;
        }
        final long pathAtTopRank = MerklePathUtils.getGrandParentPath(path, rank - chunksStopRank);
        return (int) (pathAtTopRank - MerklePathUtils.getLeftGrandChildPath(0, chunksStopRank));
    }

    private long getLastChunkPath(final int chunk) {
        return chunkStartPaths.get(chunk) + chunkWidths.get(chunk) - 1;
    }

    private boolean hasCleanParent(final long path) {
        long parent = MerklePathUtils.getParentPath(path);
        boolean clean = false;
        while ((parent > 0) && !clean) {
            clean = cleanNodes.contains(parent);
            parent = MerklePathUtils.getParentPath(parent);
        }
        return clean;
    }

    /**
     * Skip all clean paths starting from the given path at the same rank, un until the limit. If
     * all paths are clean to the very limit, Path.INVALID_PATH is returned
     */
    private long skipCleanPaths(long path, final long limit) {
        long result = skipCleanPaths(path);
        while ((result < limit) && (result != path)) {
            path = result;
            result = skipCleanPaths(path);
        }
        return (result <= limit) ? result : MerklePathUtils.INVALID_PATH;
    }

    /**
     * For a given path, find its highest parent path in cleanNodes. If such a parent exists,
     * skip all paths at the original paths's rank in the parent sub-tree and return the first
     * path after that. If no clean parent is found, the original path is returned
     */
    private long skipCleanPaths(final long path) {
        assert path > 0;
        long parent = MerklePathUtils.getParentPath(path);
        long cleanParent = MerklePathUtils.INVALID_PATH;
        int parentRanksAbove = 1;
        int cleanParentRanksAbove = 1;
        while (parent != ROOT_PATH) {
            if (cleanNodes.contains(parent)) {
                cleanParent = parent;
                cleanParentRanksAbove = parentRanksAbove;
            }
            parentRanksAbove++;
            parent = MerklePathUtils.getParentPath(parent);
        }
        final long result;
        if (cleanParent == MerklePathUtils.INVALID_PATH) {
            // no clean parent found
            result = path;
        } else {
            result = MerklePathUtils.getRightGrandChildPath(cleanParent, cleanParentRanksAbove) + 1;
        }
        assert result >= path;
        return result;
    }
}
