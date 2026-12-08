// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.internal.reconnect;

import com.hedera.pbj.runtime.ProtoWriterTools;
import com.hedera.pbj.runtime.io.WritableSequentialData;
import com.hedera.pbj.runtime.io.buffer.BufferedData;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.virtualmap.MerklePathUtils;
import com.swirlds.virtualmap.datasource.VirtualLeafBytes;
import com.swirlds.virtualmap.sync.streams.AsyncOutputStream;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;

/**
 * Used during the synchronization protocol to send data needed to reconstruct a single virtual node.
 *
 * <p>The teacher sends one response for every {@link PullVirtualTreeRequest} received from the
 * learner. Every response includes a path followed by the response kind, which tells if the node is clean
 * (node hash on the teacher starts with the hash prefix sent by the learner), or not, and what follows. If the path is the root
 * path, the response also includes first and last leaf paths. If the path corresponds to a dirty leaf
 * node, a {@link VirtualLeafBytes} for the node is included.
 *
 * <p>Layout:
 *
 * <pre>
 * varint path           unsigned
 * byte   kind           KIND_DIRTY_INTERNAL, KIND_CLEAN, KIND_DIRTY_LEAF or KIND_DIRTY_LEAF_WITHOUT_VALUE
 * long   firstLeafPath  only for the root path. 8 bytes, since it's -1 for an empty tree
 * long   lastLeafPath   only for the root path. 8 bytes, since it's -1 for an empty tree
 * varint keyLength      only for dirty leaves, unsigned
 * bytes  key            only for dirty leaves, keyLength bytes
 * bytes  value          only for KIND_DIRTY_LEAF, the rest of the message
 * </pre>
 *
 * <p>This isn't a protobuf message, there are no field tags. Both nodes in a reconnect run the same version,
 * so the layout doesn't need to evolve, and every message is framed with its length (see
 * {@link AsyncOutputStream}), so the value length is known without a field of its own.
 */
public record PullVirtualTreeResponse(
        long path, boolean isClean, long firstLeafPath, long lastLeafPath, VirtualLeafBytes<?> leafData) {

    /** The node is a dirty internal node, including the root. No leaf data follows. */
    static final int KIND_DIRTY_INTERNAL = 0;

    /** The node is clean. No leaf data follows. */
    static final int KIND_CLEAN = 1;

    /** The node is a dirty leaf. Its key follows, then its value, which is the rest of the message. */
    static final int KIND_DIRTY_LEAF = 2;

    /** The node is a dirty leaf without a value. Only its key follows. */
    static final int KIND_DIRTY_LEAF_WITHOUT_VALUE = 3;

    /**
     * Constructs a response with all fields.
     *
     * @param path the virtual node path
     * @param isClean whether the node hash matches on teacher and learner
     * @param firstLeafPath the first leaf path (only meaningful for root responses)
     * @param lastLeafPath the last leaf path (only meaningful for root responses)
     * @param leafData the leaf data for dirty leaf nodes, or null
     */
    public PullVirtualTreeResponse(
            final long path,
            final boolean isClean,
            final long firstLeafPath,
            final long lastLeafPath,
            @Nullable final VirtualLeafBytes<?> leafData) {
        this.path = path;
        this.isClean = isClean;
        this.firstLeafPath = firstLeafPath;
        this.lastLeafPath = lastLeafPath;
        this.leafData = leafData;
        assert (leafData == null) || (leafData.path() == path) : "leafData.path() != path";
        assert !isClean || (leafData == null) : "a clean node has no leaf data";
    }

    /**
     * Computes the serialized size in bytes.
     *
     * @return the number of bytes this message will occupy when serialized
     */
    public int getSizeInBytes() {
        int size = ProtoWriterTools.sizeOfVarInt64(path) + 1;
        if (path == MerklePathUtils.ROOT_PATH) {
            size += 2 * Long.BYTES;
        }
        if (leafData != null) {
            final long keyLength = leafData.keyBytes().length();
            size += ProtoWriterTools.sizeOfVarInt64(keyLength) + Math.toIntExact(keyLength);
            final Bytes valueBytes = leafData.valueBytes();
            if (valueBytes != null) {
                size += Math.toIntExact(valueBytes.length());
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
        final Bytes valueBytes = (leafData != null) ? leafData.valueBytes() : null;
        final int kind;
        if (isClean) {
            kind = KIND_CLEAN;
        } else if (leafData == null) {
            kind = KIND_DIRTY_INTERNAL;
        } else {
            kind = (valueBytes != null) ? KIND_DIRTY_LEAF : KIND_DIRTY_LEAF_WITHOUT_VALUE;
        }
        out.writeVarLong(path, false);
        out.writeByte((byte) kind);
        if (path == MerklePathUtils.ROOT_PATH) {
            out.writeLong(firstLeafPath);
            out.writeLong(lastLeafPath);
        }
        if (leafData != null) {
            final Bytes keyBytes = leafData.keyBytes();
            out.writeVarLong(keyBytes.length(), false);
            out.writeBytes(keyBytes);
            if (valueBytes != null) {
                out.writeBytes(valueBytes);
            }
        }
    }

    /**
     * Reads a response from the given buffer. The value is the rest of the response, so the buffer must hold exactly
     * one response, up to its limit. A buffer is used rather than any sequential data, since a stream may not know
     * where the message ends.
     *
     * @param in the buffer to read from, which holds exactly one response
     * @return the parsed response
     * @throws IllegalArgumentException if the data isn't a valid response
     */
    @NonNull
    public static PullVirtualTreeResponse parseFrom(@NonNull final BufferedData in) {
        final long path = in.readVarLong(false);
        final int kind = in.readUnsignedByte();
        if (kind > KIND_DIRTY_LEAF_WITHOUT_VALUE) {
            throw new IllegalArgumentException("Wrong response kind: " + kind + ", path=" + path);
        }
        long firstLeafPath = 0;
        long lastLeafPath = 0;
        if (path == MerklePathUtils.ROOT_PATH) {
            firstLeafPath = in.readLong();
            lastLeafPath = in.readLong();
        }
        VirtualLeafBytes<?> leafData = null;
        if ((kind == KIND_DIRTY_LEAF) || (kind == KIND_DIRTY_LEAF_WITHOUT_VALUE)) {
            final long keyLength = in.readVarLong(false);
            if ((keyLength < 0) || (keyLength > in.remaining())) {
                throw new IllegalArgumentException("Wrong key length: " + keyLength + ", path=" + path);
            }
            final Bytes keyBytes = in.readBytes((int) keyLength);
            final Bytes valueBytes = (kind == KIND_DIRTY_LEAF) ? in.readBytes(Math.toIntExact(in.remaining())) : null;
            leafData = new VirtualLeafBytes<>(path, keyBytes, valueBytes);
        }
        if (in.hasRemaining()) {
            throw new IllegalArgumentException("Unexpected " + in.remaining() + " bytes at the end, path=" + path);
        }
        return new PullVirtualTreeResponse(path, kind == KIND_CLEAN, firstLeafPath, lastLeafPath, leafData);
    }
}
