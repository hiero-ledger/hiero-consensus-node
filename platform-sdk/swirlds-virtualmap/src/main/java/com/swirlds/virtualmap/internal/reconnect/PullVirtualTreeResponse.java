// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.internal.reconnect;

import com.hedera.pbj.runtime.ProtoWriterTools;
import com.hedera.pbj.runtime.io.ReadableSequentialData;
import com.hedera.pbj.runtime.io.WritableSequentialData;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.virtualmap.MerklePathUtils;
import com.swirlds.virtualmap.datasource.VirtualLeafBytes;
import com.swirlds.virtualmap.sync.streams.AsyncOutputStream;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Used during the synchronization protocol to send the teacher's answer for a group of virtual nodes, see
 * {@link NodeGroup}.
 *
 * <p>The teacher sends one response for every {@link PullVirtualTreeRequest} received from the learner, for the
 * same group of nodes. For every node, the response tells if the node is clean (node hash on the teacher starts
 * with the hash prefix sent by the learner), or not. For every dirty leaf, the response includes a
 * {@link VirtualLeafBytes}. The response to the root request also includes the first and last leaf paths.
 *
 * <p>Layout:
 *
 * <pre>
 * varint path           unsigned, see {@link NodeGroup#path()}
 * byte   depth          see {@link NodeGroup#depth()}
 * byte   mask           only if depth isn't 0, see {@link NodeGroup#mask()}
 * byte   cleanMask      the clean nodes, a subset of mask
 * long   firstLeafPath  only for the root. 8 bytes, since it's -1 for an empty tree
 * long   lastLeafPath   only for the root. 8 bytes, since it's -1 for an empty tree
 * byte   leafMask       the dirty leaves, whose data follows
 * byte   valueMask      only if leafMask isn't 0: the leaves that have a value, a subset of leafMask
 * then for every leaf in leafMask, in path order:
 *   varint keyLength    unsigned
 *   bytes  key          keyLength bytes
 *   varint valueLength  only if the leaf is in valueMask, unsigned
 *   bytes  value        only if the leaf is in valueMask, valueLength bytes
 * </pre>
 *
 * <p>The masks use the bits of {@link NodeGroup#mask()}. This isn't a protobuf message, there are no field tags.
 * Both nodes in a reconnect run the same version, so the layout doesn't need to evolve, and every message is
 * framed with its length (see {@link AsyncOutputStream}).
 *
 * @param group the nodes the response is for
 * @param cleanMask the clean nodes, in {@link NodeGroup#mask()} bits
 * @param firstLeafPath the first leaf path on the teacher, only meaningful for the root
 * @param lastLeafPath the last leaf path on the teacher, only meaningful for the root
 * @param leaves the dirty leaves of the group, in path order
 */
public record PullVirtualTreeResponse(
        @NonNull NodeGroup group,
        int cleanMask,
        long firstLeafPath,
        long lastLeafPath,
        @NonNull List<VirtualLeafBytes<?>> leaves) {

    /**
     * Receives the nodes of a response, see {@link #forEachNode(NodeConsumer)}.
     */
    @FunctionalInterface
    public interface NodeConsumer {
        /**
         * Receives a node.
         *
         * @param path the node path
         * @param isClean whether the node hash matches on the teacher and the learner
         * @param leafData the leaf data, if the node is a dirty leaf, or null
         */
        void accept(long path, boolean isClean, @Nullable VirtualLeafBytes<?> leafData);
    }

    /**
     * Creates a response.
     *
     * @throws IllegalArgumentException if a clean node isn't in the group, or a leaf isn't a dirty node of the
     *     group, or the leaves aren't in path order
     */
    public PullVirtualTreeResponse {
        Objects.requireNonNull(group, "group");
        Objects.requireNonNull(leaves, "leaves");
        if ((cleanMask & ~group.mask()) != 0) {
            throw new IllegalArgumentException("Clean mask " + cleanMask + " isn't a subset of mask " + group.mask());
        }
        final long firstPath = group.firstPath();
        long previous = -1;
        for (final VirtualLeafBytes<?> leaf : leaves) {
            final long bit = leaf.path() - firstPath;
            if ((bit < 0)
                    || (bit >= (1L << group.depth()))
                    || (((group.mask() & ~cleanMask) & (1 << bit)) == 0)
                    || (leaf.path() <= previous)) {
                throw new IllegalArgumentException("Leaf path " + leaf.path() + " isn't a dirty node of " + group);
            }
            previous = leaf.path();
        }
    }

    /**
     * Creates a response for a single node.
     *
     * @param path the node path
     * @param isClean whether the node hash matches on teacher and learner
     * @param firstLeafPath the first leaf path (only meaningful for root responses)
     * @param lastLeafPath the last leaf path (only meaningful for root responses)
     * @param leafData the leaf data for a dirty leaf, or null
     * @return the response
     */
    public static PullVirtualTreeResponse single(
            final long path,
            final boolean isClean,
            final long firstLeafPath,
            final long lastLeafPath,
            @Nullable final VirtualLeafBytes<?> leafData) {
        return new PullVirtualTreeResponse(
                NodeGroup.single(path),
                isClean ? 1 : 0,
                firstLeafPath,
                lastLeafPath,
                (leafData == null) ? List.of() : List.of(leafData));
    }

    /**
     * Returns whether this is the response to the root request, which includes the first and last leaf paths.
     *
     * @return true if the group is the root node alone
     */
    public boolean isRoot() {
        return (group.path() == MerklePathUtils.ROOT_PATH) && (group.depth() == 0);
    }

    /**
     * Calls the consumer for every node of the group, in path order.
     *
     * @param consumer the node consumer
     */
    public void forEachNode(@NonNull final NodeConsumer consumer) {
        final long firstPath = group.firstPath();
        int leafIndex = 0;
        for (int bit = 0; bit < (1 << group.depth()); bit++) {
            if ((group.mask() & (1 << bit)) == 0) {
                continue;
            }
            final long path = firstPath + bit;
            VirtualLeafBytes<?> leafData = null;
            if ((leafIndex < leaves.size()) && (leaves.get(leafIndex).path() == path)) {
                leafData = leaves.get(leafIndex++);
            }
            consumer.accept(path, (cleanMask & (1 << bit)) != 0, leafData);
        }
    }

    /**
     * Computes the serialized size in bytes.
     *
     * @return the number of bytes this message will occupy when serialized
     */
    public int getSizeInBytes() {
        int size = ProtoWriterTools.sizeOfVarInt64(group.path()) + ((group.depth() == 0) ? 1 : 2);
        size++; // cleanMask
        if (isRoot()) {
            size += 2 * Long.BYTES;
        }
        size++; // leafMask
        if (!leaves.isEmpty()) {
            size++; // valueMask
        }
        for (final VirtualLeafBytes<?> leaf : leaves) {
            final long keyLength = leaf.keyBytes().length();
            size += ProtoWriterTools.sizeOfVarInt64(keyLength) + Math.toIntExact(keyLength);
            final Bytes valueBytes = leaf.valueBytes();
            if (valueBytes != null) {
                size += ProtoWriterTools.sizeOfVarInt64(valueBytes.length()) + Math.toIntExact(valueBytes.length());
            }
        }
        return size;
    }

    /**
     * Writes this response to the given sequential data.
     *
     * @param out the sequential data to write to
     */
    public void writeTo(@NonNull final WritableSequentialData out) {
        out.writeVarLong(group.path(), false);
        out.writeByte((byte) group.depth());
        if (group.depth() != 0) {
            out.writeByte((byte) group.mask());
        }
        out.writeByte((byte) cleanMask);
        if (isRoot()) {
            out.writeLong(firstLeafPath);
            out.writeLong(lastLeafPath);
        }
        final long firstPath = group.firstPath();
        int leafMask = 0;
        int valueMask = 0;
        for (final VirtualLeafBytes<?> leaf : leaves) {
            final int bit = 1 << (leaf.path() - firstPath);
            leafMask |= bit;
            if (leaf.valueBytes() != null) {
                valueMask |= bit;
            }
        }
        out.writeByte((byte) leafMask);
        if (leafMask != 0) {
            out.writeByte((byte) valueMask);
        }
        for (final VirtualLeafBytes<?> leaf : leaves) {
            final Bytes keyBytes = leaf.keyBytes();
            out.writeVarLong(keyBytes.length(), false);
            out.writeBytes(keyBytes);
            final Bytes valueBytes = leaf.valueBytes();
            if (valueBytes != null) {
                out.writeVarLong(valueBytes.length(), false);
                out.writeBytes(valueBytes);
            }
        }
    }

    /**
     * Reads a response from the given sequential data.
     *
     * @param in sequential data to read from, which holds exactly one response
     * @return the parsed response
     * @throws IllegalArgumentException if the data isn't a valid response
     */
    @NonNull
    public static PullVirtualTreeResponse parseFrom(@NonNull final ReadableSequentialData in) {
        final long path = in.readVarLong(false);
        final int depth = in.readUnsignedByte();
        final int mask = (depth == 0) ? 1 : in.readUnsignedByte();
        final NodeGroup group = new NodeGroup(path, depth, mask);
        final int cleanMask = in.readUnsignedByte();
        long firstLeafPath = 0;
        long lastLeafPath = 0;
        if ((path == MerklePathUtils.ROOT_PATH) && (depth == 0)) {
            firstLeafPath = in.readLong();
            lastLeafPath = in.readLong();
        }
        final int leafMask = in.readUnsignedByte();
        final int valueMask = (leafMask == 0) ? 0 : in.readUnsignedByte();
        if (((leafMask & ~mask) != 0) || ((leafMask & cleanMask) != 0) || ((valueMask & ~leafMask) != 0)) {
            throw new IllegalArgumentException("Wrong leaf mask " + leafMask + " or value mask " + valueMask
                    + " for mask " + mask + " and clean mask " + cleanMask + ", path=" + path);
        }
        final List<VirtualLeafBytes<?>> leaves = new ArrayList<>(Integer.bitCount(leafMask));
        final long firstPath = group.firstPath();
        for (int bit = 0; bit < (1 << depth); bit++) {
            if ((leafMask & (1 << bit)) == 0) {
                continue;
            }
            final Bytes keyBytes = readBytes(in, path);
            final Bytes valueBytes = ((valueMask & (1 << bit)) != 0) ? readBytes(in, path) : null;
            leaves.add(new VirtualLeafBytes<>(firstPath + bit, keyBytes, valueBytes));
        }
        if (in.hasRemaining()) {
            throw new IllegalArgumentException("Unexpected " + in.remaining() + " bytes at the end, path=" + path);
        }
        return new PullVirtualTreeResponse(group, cleanMask, firstLeafPath, lastLeafPath, leaves);
    }

    private static Bytes readBytes(final ReadableSequentialData in, final long path) {
        final long length = in.readVarLong(false);
        if ((length < 0) || (length > in.remaining())) {
            throw new IllegalArgumentException("Wrong key or value length: " + length + ", path=" + path);
        }
        return in.readBytes((int) length);
    }
}
