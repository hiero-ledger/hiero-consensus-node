// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.internal.reconnect;

import static com.hedera.pbj.runtime.ProtoParserTools.readUint32;
import static com.hedera.pbj.runtime.ProtoParserTools.readUint64;
import static com.hedera.pbj.runtime.ProtoWriterTools.sizeOfDelimited;
import static com.hedera.pbj.runtime.ProtoWriterTools.sizeOfInteger;
import static com.hedera.pbj.runtime.ProtoWriterTools.sizeOfLong;
import static com.hedera.pbj.runtime.ProtoWriterTools.writeInteger;
import static com.hedera.pbj.runtime.ProtoWriterTools.writeLong;
import static com.hedera.pbj.runtime.ProtoWriterTools.writeTag;

import com.hedera.pbj.runtime.FieldDefinition;
import com.hedera.pbj.runtime.FieldType;
import com.hedera.pbj.runtime.ProtoParserTools;
import com.hedera.pbj.runtime.io.ReadableSequentialData;
import com.hedera.pbj.runtime.io.WritableSequentialData;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.virtualmap.MerklePathUtils;
import com.swirlds.virtualmap.datasource.VirtualLeafBytes;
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
 * <p>Most nodes are clean, so a clean node is the default and takes no bits: the response only tells the dirty
 * nodes, in two masks. Dirty leaves are in {@code leafMask}, and their data follows. Other dirty nodes, internal
 * nodes including the root, are in {@code dirtyInternalMask}. The masks use the bits of {@link NodeGroup#mask()},
 * and a fully clean group sends neither. A null value is sent without the value field, and an empty value as an
 * empty field. The leaf paths of the root response are -1 for an empty tree, sent as the largest uint64.
 *
 * <p>Protobuf schema:
 *
 * <pre>
 * message PullVirtualTreeResponse {
 *     uint64 path = 1;                    // see NodeGroup.path()
 *     uint32 depth = 2;                   // see NodeGroup.depth()
 *     uint32 mask = 3;                    // see NodeGroup.mask(). Not sent for depth 0, where it's 1
 *     uint32 dirtyInternalMask = 4;       // dirty nodes without leaf data, a subset of mask
 *     uint32 leafMask = 5;                // dirty leaves, a subset of mask
 *     optional uint64 firstLeafPath = 6;  // only for the root
 *     optional uint64 lastLeafPath = 7;   // only for the root
 *     repeated Leaf leaves = 8;           // a leaf for every bit in leafMask, in path order
 * }
 *
 * message Leaf {
 *     bytes keyBytes = 1;
 *     optional bytes valueBytes = 2;
 * }
 * </pre>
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

    static final FieldDefinition FIELD_PULLRESPONSE_PATH = new FieldDefinition("path", FieldType.UINT64, false, 1);
    static final FieldDefinition FIELD_PULLRESPONSE_DEPTH = new FieldDefinition("depth", FieldType.UINT32, false, 2);
    static final FieldDefinition FIELD_PULLRESPONSE_MASK = new FieldDefinition("mask", FieldType.UINT32, false, 3);
    static final FieldDefinition FIELD_PULLRESPONSE_DIRTY_INTERNAL_MASK =
            new FieldDefinition("dirtyInternalMask", FieldType.UINT32, false, 4);
    static final FieldDefinition FIELD_PULLRESPONSE_LEAF_MASK =
            new FieldDefinition("leafMask", FieldType.UINT32, false, 5);
    static final FieldDefinition FIELD_PULLRESPONSE_FIRST_LEAF_PATH =
            new FieldDefinition("firstLeafPath", FieldType.UINT64, false, false, false, 6);
    static final FieldDefinition FIELD_PULLRESPONSE_LAST_LEAF_PATH =
            new FieldDefinition("lastLeafPath", FieldType.UINT64, false, false, false, 7);
    static final FieldDefinition FIELD_PULLRESPONSE_LEAVES = new FieldDefinition("leaves", FieldType.MESSAGE, true, 8);

    static final FieldDefinition FIELD_LEAF_KEY_BYTES = new FieldDefinition("keyBytes", FieldType.BYTES, false, 1);
    static final FieldDefinition FIELD_LEAF_VALUE_BYTES = new FieldDefinition("valueBytes", FieldType.BYTES, false, 2);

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
     * Returns the dirty leaves, in {@link NodeGroup#mask()} bits.
     */
    private int leafMask() {
        final long firstPath = group.firstPath();
        int leafMask = 0;
        for (final VirtualLeafBytes<?> leaf : leaves) {
            leafMask |= 1 << (leaf.path() - firstPath);
        }
        return leafMask;
    }

    /**
     * Returns the size of a leaf message, without its tag and length.
     */
    private static int leafSize(final VirtualLeafBytes<?> leaf) {
        int size = sizeOfDelimited(
                FIELD_LEAF_KEY_BYTES, Math.toIntExact(leaf.keyBytes().length()));
        final Bytes valueBytes = leaf.valueBytes();
        if (valueBytes != null) {
            size += sizeOfDelimited(FIELD_LEAF_VALUE_BYTES, Math.toIntExact(valueBytes.length()));
        }
        return size;
    }

    /**
     * Computes the serialized size in bytes.
     *
     * @return the number of bytes this message will occupy when serialized
     */
    public int getSizeInBytes() {
        final int leafMask = leafMask();
        int size = sizeOfLong(FIELD_PULLRESPONSE_PATH, group.path())
                + sizeOfInteger(FIELD_PULLRESPONSE_DEPTH, group.depth())
                + sizeOfInteger(FIELD_PULLRESPONSE_MASK, ReconnectProto.maskField(group))
                + sizeOfInteger(FIELD_PULLRESPONSE_DIRTY_INTERNAL_MASK, group.mask() & ~cleanMask & ~leafMask)
                + sizeOfInteger(FIELD_PULLRESPONSE_LEAF_MASK, leafMask);
        if (isRoot()) {
            size += sizeOfLong(FIELD_PULLRESPONSE_FIRST_LEAF_PATH, firstLeafPath);
            size += sizeOfLong(FIELD_PULLRESPONSE_LAST_LEAF_PATH, lastLeafPath);
        }
        for (final VirtualLeafBytes<?> leaf : leaves) {
            size += sizeOfDelimited(FIELD_PULLRESPONSE_LEAVES, leafSize(leaf));
        }
        return size;
    }

    /**
     * Writes this response to the given sequential data.
     *
     * @param out the sequential data to write to
     */
    public void writeTo(@NonNull final WritableSequentialData out) {
        final int leafMask = leafMask();
        writeLong(out, FIELD_PULLRESPONSE_PATH, group.path());
        writeInteger(out, FIELD_PULLRESPONSE_DEPTH, group.depth());
        writeInteger(out, FIELD_PULLRESPONSE_MASK, ReconnectProto.maskField(group));
        writeInteger(out, FIELD_PULLRESPONSE_DIRTY_INTERNAL_MASK, group.mask() & ~cleanMask & ~leafMask);
        writeInteger(out, FIELD_PULLRESPONSE_LEAF_MASK, leafMask);
        if (isRoot()) {
            writeLong(out, FIELD_PULLRESPONSE_FIRST_LEAF_PATH, firstLeafPath);
            writeLong(out, FIELD_PULLRESPONSE_LAST_LEAF_PATH, lastLeafPath);
        }
        for (final VirtualLeafBytes<?> leaf : leaves) {
            writeTag(out, FIELD_PULLRESPONSE_LEAVES);
            out.writeVarInt(leafSize(leaf), false);
            ReconnectProto.writeDelimited(out, FIELD_LEAF_KEY_BYTES, leaf.keyBytes());
            // A null value has no field. An empty value is written, to tell it from null
            final Bytes valueBytes = leaf.valueBytes();
            if (valueBytes != null) {
                ReconnectProto.writeDelimited(out, FIELD_LEAF_VALUE_BYTES, valueBytes);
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
        long path = 0;
        int depth = 0;
        int mask = 0;
        int dirtyInternalMask = 0;
        int leafMask = 0;
        long firstLeafPath = 0;
        long lastLeafPath = 0;
        // Leaf keys and values, in path order. Their paths are known from leafMask, which may come after them
        final List<Bytes> keys = new ArrayList<>();
        final List<Bytes> values = new ArrayList<>();

        while (in.hasRemaining()) {
            final int tag = in.readVarInt(false);
            final int number = tag >>> ProtoParserTools.TAG_FIELD_OFFSET;
            if (number == FIELD_PULLRESPONSE_PATH.number()) {
                ReconnectProto.checkWireType(tag, FIELD_PULLRESPONSE_PATH);
                path = readUint64(in);
            } else if (number == FIELD_PULLRESPONSE_DEPTH.number()) {
                ReconnectProto.checkWireType(tag, FIELD_PULLRESPONSE_DEPTH);
                depth = readUint32(in);
            } else if (number == FIELD_PULLRESPONSE_MASK.number()) {
                ReconnectProto.checkWireType(tag, FIELD_PULLRESPONSE_MASK);
                mask = readUint32(in);
            } else if (number == FIELD_PULLRESPONSE_DIRTY_INTERNAL_MASK.number()) {
                ReconnectProto.checkWireType(tag, FIELD_PULLRESPONSE_DIRTY_INTERNAL_MASK);
                dirtyInternalMask = readUint32(in);
            } else if (number == FIELD_PULLRESPONSE_LEAF_MASK.number()) {
                ReconnectProto.checkWireType(tag, FIELD_PULLRESPONSE_LEAF_MASK);
                leafMask = readUint32(in);
            } else if (number == FIELD_PULLRESPONSE_FIRST_LEAF_PATH.number()) {
                ReconnectProto.checkWireType(tag, FIELD_PULLRESPONSE_FIRST_LEAF_PATH);
                firstLeafPath = readUint64(in);
            } else if (number == FIELD_PULLRESPONSE_LAST_LEAF_PATH.number()) {
                ReconnectProto.checkWireType(tag, FIELD_PULLRESPONSE_LAST_LEAF_PATH);
                lastLeafPath = readUint64(in);
            } else if (number == FIELD_PULLRESPONSE_LEAVES.number()) {
                ReconnectProto.checkWireType(tag, FIELD_PULLRESPONSE_LEAVES);
                readLeaf(in, keys, values);
            } else {
                throw new IllegalArgumentException("Unknown field: " + tag);
            }
        }

        final NodeGroup group = ReconnectProto.group(path, depth, mask);
        if ((((dirtyInternalMask | leafMask) & ~group.mask()) != 0)
                || ((dirtyInternalMask & leafMask) != 0)
                || (Integer.bitCount(leafMask) != keys.size())) {
            throw new IllegalArgumentException("Wrong dirty internal mask " + dirtyInternalMask + " or leaf mask "
                    + leafMask + " for mask " + group.mask() + " and " + keys.size() + " leaves, path=" + path);
        }
        final List<VirtualLeafBytes<?>> leaves = new ArrayList<>(keys.size());
        final long firstPath = group.firstPath();
        for (int bit = 0; bit < (1 << group.depth()); bit++) {
            if ((leafMask & (1 << bit)) != 0) {
                final int i = leaves.size();
                leaves.add(new VirtualLeafBytes<>(firstPath + bit, keys.get(i), values.get(i)));
            }
        }
        final int cleanMask = group.mask() & ~(dirtyInternalMask | leafMask);
        return new PullVirtualTreeResponse(group, cleanMask, firstLeafPath, lastLeafPath, leaves);
    }

    /**
     * Reads a leaf message, and adds its key and value, or null if the value field is missing, to the lists.
     */
    private static void readLeaf(final ReadableSequentialData in, final List<Bytes> keys, final List<Bytes> values) {
        final int length = ReconnectProto.readLength(in, FIELD_PULLRESPONSE_LEAVES);
        final long limit = in.limit();
        in.limit(in.position() + length);
        Bytes keyBytes = null;
        Bytes valueBytes = null;
        while (in.hasRemaining()) {
            final int tag = in.readVarInt(false);
            final int number = tag >>> ProtoParserTools.TAG_FIELD_OFFSET;
            if (number == FIELD_LEAF_KEY_BYTES.number()) {
                ReconnectProto.checkWireType(tag, FIELD_LEAF_KEY_BYTES);
                keyBytes = ReconnectProto.readDelimited(in, FIELD_LEAF_KEY_BYTES);
            } else if (number == FIELD_LEAF_VALUE_BYTES.number()) {
                ReconnectProto.checkWireType(tag, FIELD_LEAF_VALUE_BYTES);
                valueBytes = ReconnectProto.readDelimited(in, FIELD_LEAF_VALUE_BYTES);
            } else {
                throw new IllegalArgumentException("Unknown leaf field: " + tag);
            }
        }
        in.limit(limit);
        if (keyBytes == null) {
            throw new IllegalArgumentException("Missing leaf key");
        }
        keys.add(keyBytes);
        values.add(valueBytes);
    }
}
