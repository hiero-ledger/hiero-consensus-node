// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.internal.reconnect;

import com.hedera.pbj.runtime.ProtoWriterTools;
import com.hedera.pbj.runtime.io.WritableSequentialData;
import com.hedera.pbj.runtime.io.buffer.BufferedData;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.virtualmap.sync.streams.AsyncOutputStream;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.Objects;
import org.hiero.base.crypto.Cryptography;
import org.hiero.base.crypto.Hash;

/**
 * Used during the synchronization protocol to send data needed to reconstruct a single virtual node.
 *
 * <p>On the learner side, a request is created with a path and the hash of the node at that path in the
 * old learner tree (if exists), then sent to the teacher. On the teacher side, requests are deserialized
 * from the stream, and for every request a response is sent back to the learner.
 *
 * <p>The request carries a prefix of the learner's hash. The teacher uses the hash only to decide whether
 * the node differs, and compares the prefix with the beginning of its own hash, whatever the prefix length
 * is. The learner chooses the length: a configured prefix length normally, and full hashes when an earlier
 * reconnect from the same state wasn't accepted. If a prefix ever matched for different hashes, the learner
 * would keep a stale subtree, and the reconnected state would fail validation against the teacher's signed
 * root hash, so a wrong state is never accepted. Parsing accepts a prefix of 1 byte up to a full hash.
 *
 * <p>Layout:
 *
 * <pre>
 * varint path        unsigned
 * bytes  hashPrefix  the rest of the message
 * </pre>
 *
 * <p>This isn't a protobuf message, there are no field tags or lengths. Both nodes in a reconnect run the same
 * version, so the layout doesn't need to evolve, and every message is framed with its length (see
 * {@link AsyncOutputStream}), so the prefix length is known without a field of its own.
 *
 * @param path virtual node path
 * @param hashBytes the virtual node hash on the learner, or its prefix. Only the first {@code hashPrefixLength}
 *     bytes are sent, so the learner can pass a full hash without copying it. If a node with the given path does
 *     not exist on the learner (path is outside of range), {@link Cryptography#NULL_HASH} is used
 * @param hashPrefixLength the number of leading bytes of {@code hashBytes} the request carries
 */
public record PullVirtualTreeRequest(long path, @NonNull Bytes hashBytes, int hashPrefixLength) {

    /** The longest hash prefix accepted from the learner, which is a full hash. */
    static final int MAX_HASH_PREFIX_LENGTH = Cryptography.DEFAULT_DIGEST_TYPE.digestLength();

    /**
     * Creates a request.
     *
     * @param path the virtual node path
     * @param hashBytes the hash, or its prefix
     * @param hashPrefixLength the number of leading bytes of {@code hashBytes} the request carries
     */
    public PullVirtualTreeRequest {
        Objects.requireNonNull(hashBytes, "hashBytes");
        if ((hashPrefixLength < 0) || (hashPrefixLength > hashBytes.length())) {
            throw new IllegalArgumentException(
                    "Hash prefix length " + hashPrefixLength + " is out of range [0, " + hashBytes.length() + "]");
        }
    }

    /**
     * This constructor is used by the learner to send requests to the teacher.
     *
     * @param path the virtual node path
     * @param hash the virtual node hash on the learner
     * @param hashPrefixLength the number of leading hash bytes to send. If it isn't less than the hash length,
     *     the full hash is sent
     */
    public PullVirtualTreeRequest(final long path, @NonNull final Hash hash, final int hashPrefixLength) {
        this(path, hash.getBytes(), (int)
                Math.min(hashPrefixLength, hash.getBytes().length()));
    }

    /**
     * Checks whether the hash prefix in this request matches the given hash.
     *
     * @param hash the hash to compare with, usually the teacher's hash of the node at this request's path
     * @return true if the hash prefix in this request is equal to the given hash's bytes of the same length. A
     *     prefix longer than the hash never matches
     */
    public boolean matches(@NonNull final Hash hash) {
        final Bytes other = hash.getBytes();
        if (other.length() < hashPrefixLength) {
            return false;
        }
        // Compare 8 bytes at a time, then the rest byte by byte
        int i = 0;
        for (; i + Long.BYTES <= hashPrefixLength; i += Long.BYTES) {
            if (other.getLong(i) != hashBytes.getLong(i)) {
                return false;
            }
        }
        for (; i < hashPrefixLength; i++) {
            if (other.getByte(i) != hashBytes.getByte(i)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Computes the serialized size in bytes.
     *
     * @return the number of bytes this message will occupy when serialized
     */
    public int getSizeInBytes() {
        return ProtoWriterTools.sizeOfVarInt64(path) + hashPrefixLength;
    }

    /**
     * Writes this request to the given sequential data.
     *
     * @param out the sequential data to write to
     */
    public void writeTo(@NonNull final WritableSequentialData out) {
        out.writeVarLong(path, false);
        // Only a part of hashBytes is written
        hashBytes.writeTo(out, 0, hashPrefixLength);
    }

    /**
     * Reads a request from the given buffer. The hash prefix is the rest of the request, so the buffer must hold
     * exactly one request, up to its limit. A buffer is used rather than any sequential data, since a stream may not
     * know where the message ends.
     *
     * @param in the buffer to read from, which holds exactly one request
     * @return the parsed request
     * @throws IllegalArgumentException if the data isn't a valid request
     */
    @NonNull
    public static PullVirtualTreeRequest parseFrom(@NonNull final BufferedData in) {
        final long path = in.readVarLong(false);
        final long prefixLength = in.remaining();
        // Our learner never sends an empty prefix, which would match every hash, or one longer than a hash
        if ((prefixLength == 0) || (prefixLength > MAX_HASH_PREFIX_LENGTH)) {
            throw new IllegalArgumentException("Wrong hash prefix length: " + prefixLength + ", path=" + path);
        }
        final Bytes hashPrefix = in.readBytes((int) prefixLength);
        return new PullVirtualTreeRequest(path, hashPrefix, (int) prefixLength);
    }
}
