// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.internal.reconnect;

import com.swirlds.virtualmap.MerklePathUtils;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.atomic.LongAdder;

/**
 * A set of node paths in one chunk's subtree, stored as one bitset per rank. Safe for concurrent use.
 *
 * <p>The paths of a subtree at any rank are consecutive: at {@code d} ranks below the chunk root, they are the
 * {@code 2^d} paths from {@code getLeftGrandChildPath(root, d)} on. So a path is stored as one bit, at its offset
 * from the first path of its rank. A rank's bitset is allocated when the first path of that rank is added, and
 * takes {@code 2^d} bits. {@link TopToBottomTraversalOrder} adds paths at a few ranks of a chunk only, so most
 * ranks never get a bitset. The ranks that do are near the chunk's leaves, where a bitset of a whole rank is
 * smaller than a hash set of a small part of it.
 */
final class ChunkPathSet {

    /**
     * The largest supported subtree height. A rank's bitset has {@code 2^height} bits at most, which is
     * {@code 2^(height - 6)} words, so word indices fit in an {@code int}.
     */
    static final int MAX_HEIGHT = 36;

    private final long rootPath;

    private final int rootRank;

    private final int height;

    /** Bitsets by the distance from the chunk root, allocated on first use. */
    private final AtomicReferenceArray<AtomicLongArray> bitsByDistance;

    /** The number of paths in the set. */
    private final LongAdder size = new LongAdder();

    /** The total size of the allocated bitsets, in bytes. */
    private final AtomicLong bitsetBytes = new AtomicLong();

    /**
     * Creates an empty set for paths in the subtree of the given root, down to {@code height} ranks below it.
     *
     * @param rootPath the chunk root path
     * @param height the number of ranks between the chunk root and its lowest rank
     * @throws IllegalArgumentException if the root path is negative, or the height is negative or above
     *     {@link #MAX_HEIGHT}
     */
    ChunkPathSet(final long rootPath, final int height) {
        if (rootPath < 0) {
            throw new IllegalArgumentException("Invalid root path: " + rootPath);
        }
        if ((height < 0) || (height > MAX_HEIGHT)) {
            throw new IllegalArgumentException("Height must be between 0 and " + MAX_HEIGHT + ": " + height);
        }
        this.rootPath = rootPath;
        this.rootRank = MerklePathUtils.getRank(rootPath);
        this.height = height;
        this.bitsByDistance = new AtomicReferenceArray<>(height + 1);
    }

    /**
     * Adds a path to the set.
     *
     * @param path a path in the chunk's subtree, at most {@code height} ranks below the root
     * @return {@code true} if the path wasn't in the set yet
     * @throws IllegalArgumentException if the path isn't in the chunk's subtree, or is too deep
     */
    boolean add(final long path) {
        final int distance = distanceFromRoot(path);
        if (distance < 0) {
            throw outsideSubtree(path);
        }
        final long offset = offsetInRank(path, distance);
        if (offset < 0) {
            throw outsideSubtree(path);
        }
        final AtomicLongArray bits = bitsOrAllocate(distance);
        final long mask = 1L << offset; // only the low 6 bits of the offset count
        final long previous = bits.getAndAccumulate((int) (offset >>> 6), mask, (word, bit) -> word | bit);
        if ((previous & mask) != 0) {
            return false;
        }
        size.increment();
        return true;
    }

    /**
     * Checks whether a path is in the set. Paths outside the chunk's subtree are never in the set.
     *
     * @param path any path
     * @return {@code true} if the path is in the set
     */
    boolean contains(final long path) {
        final int distance = distanceFromRoot(path);
        if (distance < 0) {
            return false;
        }
        final long offset = offsetInRank(path, distance);
        if (offset < 0) {
            return false;
        }
        final AtomicLongArray bits = bitsByDistance.get(distance);
        return (bits != null) && ((bits.get((int) (offset >>> 6)) & (1L << offset)) != 0);
    }

    /**
     * @return the number of paths in the set
     */
    long size() {
        return size.sum();
    }

    /**
     * @return {@code true} if the set has no paths
     */
    boolean isEmpty() {
        return size() == 0;
    }

    /**
     * @return the total size of the bitsets allocated so far, in bytes, without object headers
     */
    long bitsetBytes() {
        return bitsetBytes.get();
    }

    /**
     * Returns the number of ranks between the root and the path, or -1 if the path is above the root or more
     * than {@code height} ranks below it.
     */
    private int distanceFromRoot(final long path) {
        if (path < 0) {
            return -1;
        }
        final int distance = MerklePathUtils.getRank(path) - rootRank;
        return ((distance < 0) || (distance > height)) ? -1 : distance;
    }

    /**
     * Returns the offset of the path from the first path of the chunk's subtree at its rank, or -1 if the path
     * is outside the subtree.
     */
    private long offsetInRank(final long path, final int distance) {
        final long offset = path - MerklePathUtils.getLeftGrandChildPath(rootPath, distance);
        return ((offset < 0) || (offset >= (1L << distance))) ? -1 : offset;
    }

    private IllegalArgumentException outsideSubtree(final long path) {
        return new IllegalArgumentException("Path " + path + " isn't within " + height + " ranks below " + rootPath);
    }

    private AtomicLongArray bitsOrAllocate(final int distance) {
        final AtomicLongArray bits = bitsByDistance.get(distance);
        if (bits != null) {
            return bits;
        }
        // 2^distance bits, at least one word
        final int words = (int) Math.max(1, (1L << distance) >>> 6);
        final AtomicLongArray allocated = new AtomicLongArray(words);
        final AtomicLongArray existing = bitsByDistance.compareAndExchange(distance, null, allocated);
        if (existing != null) {
            // Another thread allocated it first
            return existing;
        }
        bitsetBytes.addAndGet((long) words * Long.BYTES);
        return allocated;
    }
}
