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
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Used during the synchronization protocol to send the teacher's answer for the nodes of a
 * {@link PullVirtualTreeRequest}.
 *
 * <p>The teacher sends one response for every request received from the learner, for the same nodes in the same
 * order. For every node, the response tells if the node is clean (node hash on the teacher starts with the hash
 * prefix sent by the learner), or dirty. For every dirty leaf, the response includes a {@link VirtualLeafBytes}.
 * The response to the root request also includes the first and last leaf paths.
 *
 * <p>Most nodes are clean, so a clean node is the default: the response only marks the dirty nodes, in a mask with
 * a bit per node. A request is for either leaves only or internal nodes only, so the response has either no leaves,
 * or a leaf for every dirty node. A null value is sent without the value field, and an empty value as an empty
 * field. The leaf paths of the root response are -1 for an empty tree, sent as the largest uint64.
 *
 * <p>Protobuf schema:
 *
 * <pre>
 * message PullVirtualTreeResponse {
 *     uint64 path = 1;                    // the first path, as in the request
 *     repeated sint64 pathDeltas = 2;     // packed, every other path minus the previous one, as in the request
 *     uint32 dirtyMask = 3;               // bit i is set if the i-th node is dirty
 *     optional uint64 firstLeafPath = 4;  // only for the root
 *     optional uint64 lastLeafPath = 5;   // only for the root
 *     repeated Leaf leaves = 6;           // none for internal nodes, or a leaf for every dirty node, in path order
 * }
 *
 * message Leaf {
 *     bytes keyBytes = 1;
 *     optional bytes valueBytes = 2;
 * }
 * </pre>
 *
 * @param paths the node paths, as in the request, which must not be modified
 * @param dirtyMask the dirty nodes: bit {@code i} is set if the node at {@code paths[i]} is dirty
 * @param firstLeafPath the first leaf path on the teacher, only meaningful for the root
 * @param lastLeafPath the last leaf path on the teacher, only meaningful for the root
 * @param leaves the dirty leaves: empty for internal nodes, or a leaf for every dirty node, in the order of the paths
 */
public record PullVirtualTreeResponse(
        @NonNull long[] paths,
        int dirtyMask,
        long firstLeafPath,
        long lastLeafPath,
        @NonNull List<VirtualLeafBytes<?>> leaves) {

    static final FieldDefinition FIELD_PULLRESPONSE_PATH = new FieldDefinition("path", FieldType.UINT64, false, 1);
    static final FieldDefinition FIELD_PULLRESPONSE_PATH_DELTAS =
            new FieldDefinition("pathDeltas", FieldType.SINT64, true, 2);
    static final FieldDefinition FIELD_PULLRESPONSE_DIRTY_MASK =
            new FieldDefinition("dirtyMask", FieldType.UINT32, false, 3);
    static final FieldDefinition FIELD_PULLRESPONSE_FIRST_LEAF_PATH =
            new FieldDefinition("firstLeafPath", FieldType.UINT64, false, false, false, 4);
    static final FieldDefinition FIELD_PULLRESPONSE_LAST_LEAF_PATH =
            new FieldDefinition("lastLeafPath", FieldType.UINT64, false, false, false, 5);
    static final FieldDefinition FIELD_PULLRESPONSE_LEAVES = new FieldDefinition("leaves", FieldType.MESSAGE, true, 6);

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
     * @throws IllegalArgumentException if the paths are wrong, see {@link ReconnectProto#checkPaths(long[])}, the
     *     dirty mask has bits beyond the paths, or the leaves aren't empty and don't match the dirty nodes
     */
    public PullVirtualTreeResponse {
        Objects.requireNonNull(paths, "paths");
        Objects.requireNonNull(leaves, "leaves");
        ReconnectProto.checkPaths(paths);
        if ((paths.length < Integer.SIZE) && ((dirtyMask >>> paths.length) != 0)) {
            throw new IllegalArgumentException(
                    "Dirty mask " + dirtyMask + " has bits beyond " + paths.length + " paths");
        }
        if (!leaves.isEmpty()) {
            if (leaves.size() != Integer.bitCount(dirtyMask)) {
                throw new IllegalArgumentException(
                        leaves.size() + " leaves for " + Integer.bitCount(dirtyMask) + " dirty nodes");
            }
            int leafIndex = 0;
            for (int i = 0; i < paths.length; i++) {
                if (((dirtyMask & (1 << i)) != 0) && (leaves.get(leafIndex++).path() != paths[i])) {
                    throw new IllegalArgumentException("Leaf " + (leafIndex - 1) + " isn't at path " + paths[i]);
                }
            }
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
                new long[] {path},
                isClean ? 0 : 1,
                firstLeafPath,
                lastLeafPath,
                (leafData == null) ? List.of() : List.of(leafData));
    }

    /**
     * Returns whether this is the response to the root request, which includes the first and last leaf paths.
     *
     * @return true if the response is for the root node alone
     */
    public boolean isRoot() {
        return (paths.length == 1) && (paths[0] == MerklePathUtils.ROOT_PATH);
    }

    /**
     * Calls the consumer for every node of the response, in the order of the paths.
     *
     * @param consumer the node consumer
     */
    public void forEachNode(@NonNull final NodeConsumer consumer) {
        int leafIndex = 0;
        for (int i = 0; i < paths.length; i++) {
            final boolean isDirty = (dirtyMask & (1 << i)) != 0;
            final VirtualLeafBytes<?> leafData = (isDirty && !leaves.isEmpty()) ? leaves.get(leafIndex++) : null;
            consumer.accept(paths[i], !isDirty, leafData);
        }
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
        int size = ReconnectProto.sizeOfPaths(FIELD_PULLRESPONSE_PATH, FIELD_PULLRESPONSE_PATH_DELTAS, paths)
                + sizeOfInteger(FIELD_PULLRESPONSE_DIRTY_MASK, dirtyMask);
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
        ReconnectProto.writePaths(out, FIELD_PULLRESPONSE_PATH, FIELD_PULLRESPONSE_PATH_DELTAS, paths);
        writeInteger(out, FIELD_PULLRESPONSE_DIRTY_MASK, dirtyMask);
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
        long[] deltas = new long[0];
        int dirtyMask = 0;
        long firstLeafPath = 0;
        long lastLeafPath = 0;
        // Leaf keys and values, in path order. Their paths are known from the dirty mask, which may come after them
        final List<Bytes> keys = new ArrayList<>();
        final List<Bytes> values = new ArrayList<>();

        while (in.hasRemaining()) {
            final int tag = in.readVarInt(false);
            final int number = tag >>> ProtoParserTools.TAG_FIELD_OFFSET;
            if (number == FIELD_PULLRESPONSE_PATH.number()) {
                ReconnectProto.checkWireType(tag, FIELD_PULLRESPONSE_PATH);
                path = readUint64(in);
            } else if (number == FIELD_PULLRESPONSE_PATH_DELTAS.number()) {
                ReconnectProto.checkWireType(tag, FIELD_PULLRESPONSE_PATH_DELTAS);
                deltas = ReconnectProto.readDeltas(in, FIELD_PULLRESPONSE_PATH_DELTAS);
            } else if (number == FIELD_PULLRESPONSE_DIRTY_MASK.number()) {
                ReconnectProto.checkWireType(tag, FIELD_PULLRESPONSE_DIRTY_MASK);
                dirtyMask = readUint32(in);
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

        final long[] paths = ReconnectProto.paths(path, deltas);
        if (keys.isEmpty()) {
            return new PullVirtualTreeResponse(paths, dirtyMask, firstLeafPath, lastLeafPath, List.of());
        }
        if (keys.size() != Integer.bitCount(dirtyMask)) {
            throw new IllegalArgumentException(keys.size() + " leaves for dirty mask " + dirtyMask + ", path=" + path);
        }
        final List<VirtualLeafBytes<?>> leaves = new ArrayList<>(keys.size());
        for (int i = 0; i < paths.length; i++) {
            if ((dirtyMask & (1 << i)) != 0) {
                final int leafIndex = leaves.size();
                leaves.add(new VirtualLeafBytes<>(paths[i], keys.get(leafIndex), values.get(leafIndex)));
            }
        }
        return new PullVirtualTreeResponse(paths, dirtyMask, firstLeafPath, lastLeafPath, leaves);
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

    @Override
    public boolean equals(final Object other) {
        return (other instanceof PullVirtualTreeResponse that)
                && Arrays.equals(paths, that.paths)
                && (dirtyMask == that.dirtyMask)
                && (firstLeafPath == that.firstLeafPath)
                && (lastLeafPath == that.lastLeafPath)
                && leaves.equals(that.leaves);
    }

    @Override
    public int hashCode() {
        return Objects.hash(Arrays.hashCode(paths), dirtyMask, firstLeafPath, lastLeafPath, leaves);
    }

    @Override
    public String toString() {
        return "PullVirtualTreeResponse[paths=" + Arrays.toString(paths) + ", dirtyMask=" + dirtyMask
                + ", firstLeafPath=" + firstLeafPath + ", lastLeafPath=" + lastLeafPath + ", leaves=" + leaves.size()
                + "]";
    }
}
