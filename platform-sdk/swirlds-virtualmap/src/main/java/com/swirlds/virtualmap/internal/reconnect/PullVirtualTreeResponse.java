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

/**
 * Used during the synchronization protocol to send data needed to reconstruct a single virtual node.
 *
 * <p>The teacher sends one response for every {@link PullVirtualTreeRequest} received from the
 * learner. Every response includes a path followed by a flag that indicates if the node is clean (node
 * hash on the teacher starts with the hash prefix sent by the learner), or not. If the path is the root
 * path, the response also includes first and last leaf paths. If the path corresponds to a dirty leaf
 * node, a {@link VirtualLeafBytes} for the node is included.
 *
 * <p>Layout:
 *
 * <pre>
 * varint path           unsigned
 * byte   flags          FLAG_CLEAN, FLAG_LEAF, FLAG_VALUE
 * long   firstLeafPath  only for the root path. 8 bytes, since it's -1 for an empty tree
 * long   lastLeafPath   only for the root path. 8 bytes, since it's -1 for an empty tree
 * varint keyLength      only with FLAG_LEAF, unsigned
 * bytes  key            only with FLAG_LEAF, keyLength bytes
 * bytes  value          only with FLAG_VALUE, the rest of the message
 * </pre>
 *
 * <p>This isn't a protobuf message, there are no field tags. Both nodes in a reconnect run the same version,
 * so the layout doesn't need to evolve, and every message is framed with its length (see
 * {@link AsyncOutputStream}), so the value length is known without a field of its own.
 */
public record PullVirtualTreeResponse(
        long path, boolean isClean, long firstLeafPath, long lastLeafPath, VirtualLeafBytes<?> leafData) {

    /** The node is clean. */
    static final int FLAG_CLEAN = 1;

    /** Leaf data follows: a key, and a value if {@link #FLAG_VALUE} is set. */
    static final int FLAG_LEAF = 1 << 1;

    /** The leaf has a value, which is the rest of the message. Set only together with {@link #FLAG_LEAF}. */
    static final int FLAG_VALUE = 1 << 2;

    private static final int ALL_FLAGS = FLAG_CLEAN | FLAG_LEAF | FLAG_VALUE;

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
        int flags = isClean ? FLAG_CLEAN : 0;
        final Bytes valueBytes = (leafData != null) ? leafData.valueBytes() : null;
        if (leafData != null) {
            flags |= FLAG_LEAF;
            if (valueBytes != null) {
                flags |= FLAG_VALUE;
            }
        }
        out.writeVarLong(path, false);
        out.writeByte((byte) flags);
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
     * Reads a response from the given sequential data.
     *
     * @param in sequential data to read from, which holds exactly one response: the value is the rest of the data
     * @return the parsed response
     * @throws IllegalArgumentException if the data isn't a valid response
     */
    @NonNull
    public static PullVirtualTreeResponse parseFrom(@NonNull final ReadableSequentialData in) {
        final long path = in.readVarLong(false);
        final int flags = in.readUnsignedByte();
        if (((flags & ~ALL_FLAGS) != 0) || (((flags & FLAG_VALUE) != 0) && ((flags & FLAG_LEAF) == 0))) {
            throw new IllegalArgumentException("Wrong flags: " + flags + ", path=" + path);
        }
        long firstLeafPath = 0;
        long lastLeafPath = 0;
        if (path == MerklePathUtils.ROOT_PATH) {
            firstLeafPath = in.readLong();
            lastLeafPath = in.readLong();
        }
        VirtualLeafBytes<?> leafData = null;
        if ((flags & FLAG_LEAF) != 0) {
            final long keyLength = in.readVarLong(false);
            if ((keyLength < 0) || (keyLength > in.remaining())) {
                throw new IllegalArgumentException("Wrong key length: " + keyLength + ", path=" + path);
            }
            final Bytes keyBytes = in.readBytes((int) keyLength);
            final Bytes valueBytes = ((flags & FLAG_VALUE) != 0) ? in.readBytes(Math.toIntExact(in.remaining())) : null;
            leafData = new VirtualLeafBytes<>(path, keyBytes, valueBytes);
        }
        if (in.hasRemaining()) {
            throw new IllegalArgumentException("Unexpected " + in.remaining() + " bytes at the end, path=" + path);
        }
        return new PullVirtualTreeResponse(path, (flags & FLAG_CLEAN) != 0, firstLeafPath, lastLeafPath, leafData);
    }
}
