// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.internal.reconnect;

import static com.hedera.pbj.runtime.ProtoParserTools.readUint32;
import static com.hedera.pbj.runtime.ProtoParserTools.readUint64;
import static com.hedera.pbj.runtime.ProtoWriterTools.sizeOfDelimited;
import static com.hedera.pbj.runtime.ProtoWriterTools.sizeOfInteger;
import static com.hedera.pbj.runtime.ProtoWriterTools.sizeOfLong;
import static com.hedera.pbj.runtime.ProtoWriterTools.writeInteger;
import static com.hedera.pbj.runtime.ProtoWriterTools.writeLong;

import com.hedera.pbj.runtime.FieldDefinition;
import com.hedera.pbj.runtime.FieldType;
import com.hedera.pbj.runtime.ProtoParserTools;
import com.hedera.pbj.runtime.io.ReadableSequentialData;
import com.hedera.pbj.runtime.io.WritableSequentialData;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.List;
import java.util.Objects;
import org.hiero.base.crypto.Cryptography;
import org.hiero.base.crypto.Hash;

/**
 * Used during the synchronization protocol to request a range of virtual nodes from the teacher, see
 * {@link NodeRange}.
 *
 * <p>On the learner side, a request is created with a node range and the hashes of the range's nodes in the
 * old learner tree (if exist), then sent to the teacher. On the teacher side, requests are deserialized
 * from the stream, and for every request a {@link PullVirtualTreeResponse} for the same range is sent back
 * to the learner.
 *
 * <p>The request carries a prefix of the learner's hash of every node in the range. The teacher uses the hash
 * only to decide whether the node differs, and compares the prefix with the beginning of its own hash, whatever
 * the prefix length is. The learner chooses the length: a configured prefix length normally, and full hashes
 * when an earlier reconnect from the same state wasn't accepted. If a prefix ever matched for different hashes,
 * the learner would keep a stale subtree, and the reconnected state would fail validation against the teacher's
 * signed root hash, so a wrong state is never accepted. Parsing accepts a prefix of 1 byte up to a full hash.
 *
 * <p>Protobuf schema:
 *
 * <pre>
 * message PullVirtualTreeRequest {
 *     uint64 path = 1;         // see NodeRange.firstPath()
 *     uint32 count = 2;        // see NodeRange.count(), from 1 to NodeRange.MAX_SIZE. A missing count is 1
 *     bytes hashPrefixes = 3;  // a hash prefix for every node in the range, in path order
 * }
 * </pre>
 *
 * <p>A single node request has no count field: the count is written as 0, the protobuf default, which isn't put
 * on the wire, and a missing count is read as 1, see {@link ReconnectProto#countField(NodeRange)}.
 *
 * <p>All prefixes in a request have the same length, and the number of nodes is known from the count, so the
 * prefixes are sent as one field. Its length must be divisible by the count: the prefix length is the field
 * length divided by the count.
 *
 * @param range the requested nodes, not empty
 * @param hashPrefixes the hash prefixes of the range's nodes on the learner, in path order, all of the same
 *     length, from 1 byte to a full hash. If a node doesn't exist on the learner (path is outside of range),
 *     {@link Cryptography#NULL_HASH} is used
 */
public record PullVirtualTreeRequest(
        @NonNull NodeRange range, @NonNull Bytes hashPrefixes) {

    static final FieldDefinition FIELD_PULLREQUEST_PATH = new FieldDefinition("path", FieldType.UINT64, false, 1);
    static final FieldDefinition FIELD_PULLREQUEST_COUNT = new FieldDefinition("count", FieldType.UINT32, false, 2);
    static final FieldDefinition FIELD_PULLREQUEST_HASH_PREFIXES =
            new FieldDefinition("hashPrefixes", FieldType.BYTES, false, 3);

    /** The longest hash prefix accepted from the learner, which is a full hash. */
    static final int MAX_HASH_PREFIX_LENGTH = Cryptography.DEFAULT_DIGEST_TYPE.digestLength();

    /**
     * Creates a request.
     *
     * @param range the requested nodes
     * @param hashPrefixes the hash prefixes of the range's nodes, all of the same length
     * @throws IllegalArgumentException if the range is empty, or the prefixes can't be split between the range's
     *     nodes in prefixes from 1 byte to a full hash. The learner never sends an empty prefix, which would match
     *     every hash, or one longer than a hash
     */
    public PullVirtualTreeRequest {
        Objects.requireNonNull(range, "range");
        Objects.requireNonNull(hashPrefixes, "hashPrefixes");
        if (range.isEmpty()) {
            throw new IllegalArgumentException("Empty range: " + range);
        }
        final long prefixesLength = hashPrefixes.length();
        final int nodes = range.count();
        if ((prefixesLength == 0)
                || ((prefixesLength % nodes) != 0)
                || ((prefixesLength / nodes) > MAX_HASH_PREFIX_LENGTH)) {
            throw new IllegalArgumentException(
                    "Wrong hash prefixes length: " + prefixesLength + ", nodes=" + nodes + ", range=" + range);
        }
    }

    /**
     * This constructor is used by the learner to send requests to the teacher.
     *
     * @param range the requested nodes
     * @param hashes the hashes of the range's nodes on the learner, in path order
     * @param hashPrefixLength the number of leading hash bytes to send. If it isn't less than the hash length, full
     *     hashes are sent
     */
    public PullVirtualTreeRequest(
            @NonNull final NodeRange range, @NonNull final List<Hash> hashes, final int hashPrefixLength) {
        this(range, prefixes(range, hashes, hashPrefixLength));
    }

    /**
     * Returns the length of every hash prefix in this request.
     *
     * @return the prefixes length divided by the number of nodes
     */
    public int hashPrefixLength() {
        return (int) (hashPrefixes.length() / range.count());
    }

    private static int prefixLength(final List<Hash> hashes, final int hashPrefixLength) {
        return (int) Math.min(hashPrefixLength, hashes.getFirst().getBytes().length());
    }

    private static Bytes prefixes(final NodeRange range, final List<Hash> hashes, final int hashPrefixLength) {
        if (hashes.size() != range.count()) {
            throw new IllegalArgumentException("Wrong number of hashes: " + hashes.size() + ", nodes=" + range.count());
        }
        final int length = prefixLength(hashes, hashPrefixLength);
        final byte[] prefixes = new byte[hashes.size() * length];
        for (int i = 0; i < hashes.size(); i++) {
            final Bytes hash = hashes.get(i).getBytes();
            if (hash.length() < length) {
                throw new IllegalArgumentException("Hash is shorter than the prefix: " + hash.length());
            }
            hash.getBytes(0, prefixes, i * length, length);
        }
        return Bytes.wrap(prefixes);
    }

    /**
     * Checks whether the hash prefix of a node in this request matches the given hash.
     *
     * @param index the index of the node among the range's nodes, in path order
     * @param hash the hash to compare with, usually the teacher's hash of the node
     * @return true if the node's hash prefix in this request is equal to the given hash's bytes of the same length.
     *     A prefix longer than the hash never matches
     */
    public boolean matches(final int index, @NonNull final Hash hash) {
        final int hashPrefixLength = hashPrefixLength();
        final Bytes other = hash.getBytes();
        if (other.length() < hashPrefixLength) {
            return false;
        }
        final long offset = (long) index * hashPrefixLength;
        // Compare 8 bytes at a time, then the rest byte by byte
        int i = 0;
        for (; i + Long.BYTES <= hashPrefixLength; i += Long.BYTES) {
            if (other.getLong(i) != hashPrefixes.getLong(offset + i)) {
                return false;
            }
        }
        for (; i < hashPrefixLength; i++) {
            if (other.getByte(i) != hashPrefixes.getByte(offset + i)) {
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
        return sizeOfLong(FIELD_PULLREQUEST_PATH, range.firstPath())
                + sizeOfInteger(FIELD_PULLREQUEST_COUNT, ReconnectProto.countField(range))
                + sizeOfDelimited(FIELD_PULLREQUEST_HASH_PREFIXES, Math.toIntExact(hashPrefixes.length()));
    }

    /**
     * Writes this request to the given sequential data.
     *
     * @param out the sequential data to write to
     */
    public void writeTo(@NonNull final WritableSequentialData out) {
        writeLong(out, FIELD_PULLREQUEST_PATH, range.firstPath());
        writeInteger(out, FIELD_PULLREQUEST_COUNT, ReconnectProto.countField(range));
        ReconnectProto.writeDelimited(out, FIELD_PULLREQUEST_HASH_PREFIXES, hashPrefixes);
    }

    /**
     * Reads a request from the given sequential data.
     *
     * @param in sequential data to read from, which holds exactly one request
     * @return the parsed request
     * @throws IllegalArgumentException if the data isn't a valid request
     */
    @NonNull
    public static PullVirtualTreeRequest parseFrom(@NonNull final ReadableSequentialData in) {
        long path = 0;
        int count = 0;
        Bytes hashPrefixes = null;

        while (in.hasRemaining()) {
            final int tag = in.readVarInt(false);
            final int number = tag >>> ProtoParserTools.TAG_FIELD_OFFSET;
            if (number == FIELD_PULLREQUEST_PATH.number()) {
                ReconnectProto.checkWireType(tag, FIELD_PULLREQUEST_PATH);
                path = readUint64(in);
            } else if (number == FIELD_PULLREQUEST_COUNT.number()) {
                ReconnectProto.checkWireType(tag, FIELD_PULLREQUEST_COUNT);
                count = readUint32(in);
            } else if (number == FIELD_PULLREQUEST_HASH_PREFIXES.number()) {
                ReconnectProto.checkWireType(tag, FIELD_PULLREQUEST_HASH_PREFIXES);
                hashPrefixes = ReconnectProto.readDelimited(in, FIELD_PULLREQUEST_HASH_PREFIXES);
            } else {
                throw new IllegalArgumentException("Unknown field: " + tag);
            }
        }

        return new PullVirtualTreeRequest(
                ReconnectProto.range(path, count), (hashPrefixes == null) ? Bytes.EMPTY : hashPrefixes);
    }
}
