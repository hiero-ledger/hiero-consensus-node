// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.internal.reconnect;

import static org.hiero.base.crypto.test.fixtures.CryptoRandomUtils.randomHash;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.hedera.pbj.runtime.ProtoWriterTools;
import com.hedera.pbj.runtime.io.buffer.BufferedData;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.virtualmap.MerklePathUtils;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import org.hiero.base.crypto.Cryptography;
import org.hiero.base.crypto.Hash;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class PullVirtualTreeRequestTest {

    private static final int PREFIX_LENGTH = 16;
    private static final int FULL_HASH_LENGTH = Cryptography.DEFAULT_DIGEST_TYPE.digestLength();

    /** Paths 87 to 91. */
    private static final NodeRange RANGE = new NodeRange(87, 5);

    private static List<Hash> randomHashes(final Random random, final int count) {
        final List<Hash> hashes = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            hashes.add(randomHash(random, Cryptography.DEFAULT_DIGEST_TYPE));
        }
        return hashes;
    }

    private static PullVirtualTreeRequest single(final long path, final Hash hash, final int prefixLength) {
        return new PullVirtualTreeRequest(new NodeRange(path), List.of(hash), prefixLength);
    }

    private static byte[] write(final PullVirtualTreeRequest request) {
        final byte[] bytes = new byte[request.getSizeInBytes()];
        final BufferedData out = BufferedData.wrap(bytes);
        request.writeTo(out);
        assertEquals(bytes.length, out.position());
        return bytes;
    }

    private static PullVirtualTreeRequest roundTrip(final PullVirtualTreeRequest request) {
        return PullVirtualTreeRequest.parseFrom(BufferedData.wrap(write(request)));
    }

    @Test
    @DisplayName("Round-trip serialization of a single node")
    void roundTripSingle() {
        final Hash hash = randomHash(new Random(), Cryptography.DEFAULT_DIGEST_TYPE);
        final PullVirtualTreeRequest original = single(42, hash, PREFIX_LENGTH);
        assertEquals(PREFIX_LENGTH, original.hashPrefixLength());
        assertEquals(hash.getBytes().slice(0, PREFIX_LENGTH), original.hashPrefixes());

        final PullVirtualTreeRequest deserialized = roundTrip(original);

        assertEquals(original, deserialized);
        assertEquals(new NodeRange(42), deserialized.range());
        assertEquals(PREFIX_LENGTH, deserialized.hashPrefixLength());
        assertTrue(deserialized.matches(0, hash));
    }

    @Test
    @DisplayName("Round-trip serialization of a range: every node's prefix is compared with its own hash")
    void roundTripRange() {
        final List<Hash> hashes = randomHashes(new Random(), RANGE.count());
        final PullVirtualTreeRequest original = new PullVirtualTreeRequest(RANGE, hashes, PREFIX_LENGTH);

        final PullVirtualTreeRequest deserialized = roundTrip(original);

        assertEquals(original, deserialized);
        assertEquals(RANGE, deserialized.range());
        assertEquals(PREFIX_LENGTH, deserialized.hashPrefixLength());
        for (int i = 0; i < hashes.size(); i++) {
            for (int j = 0; j < hashes.size(); j++) {
                assertEquals(i == j, deserialized.matches(i, hashes.get(j)), "index=" + i + ", hash=" + j);
            }
        }
    }

    @Test
    @DisplayName("Round-trip serialization for root path")
    void roundTripRootPath() {
        final Hash hash = randomHash(new Random(), Cryptography.DEFAULT_DIGEST_TYPE);
        final PullVirtualTreeRequest deserialized = roundTrip(single(MerklePathUtils.ROOT_PATH, hash, PREFIX_LENGTH));

        assertEquals(new NodeRange(MerklePathUtils.ROOT_PATH), deserialized.range());
        assertTrue(deserialized.matches(0, hash));
    }

    @Test
    @DisplayName("A single node request carries the path, the count and one prefix")
    void singleSize() {
        final PullVirtualTreeRequest request =
                single(1, randomHash(new Random(), Cryptography.DEFAULT_DIGEST_TYPE), PREFIX_LENGTH);

        // path and count: tag and 1-byte varint each; prefixes: tag, length and the prefix bytes
        assertEquals(2 + 2 + 2 + PREFIX_LENGTH, request.getSizeInBytes());
        assertEquals(request.getSizeInBytes(), write(request).length);
    }

    @Test
    @DisplayName("A range request carries the path, the count and a prefix for every node")
    void rangeSize() {
        final PullVirtualTreeRequest request =
                new PullVirtualTreeRequest(RANGE, randomHashes(new Random(), RANGE.count()), PREFIX_LENGTH);

        // path and count: tag and 1-byte varint each; prefixes: tag, length and 5 prefixes
        assertEquals(2 + 2 + 2 + 5 * PREFIX_LENGTH, request.getSizeInBytes());
        assertEquals(request.getSizeInBytes(), write(request).length);
    }

    @Test
    @DisplayName("A hash matches if and only if its prefix is the same")
    void matches() {
        final Random random = new Random();
        final Hash hash = randomHash(random, Cryptography.DEFAULT_DIGEST_TYPE);
        final PullVirtualTreeRequest request = single(5, hash, PREFIX_LENGTH);

        assertTrue(request.matches(0, hash));
        assertTrue(request.matches(0, new Hash(hash.copyToByteArray(), Cryptography.DEFAULT_DIGEST_TYPE)));
        assertFalse(request.matches(0, randomHash(random, Cryptography.DEFAULT_DIGEST_TYPE)));

        // A difference in the prefix is a mismatch
        final byte[] prefixChanged = hash.copyToByteArray();
        prefixChanged[PREFIX_LENGTH - 1] ^= 1;
        assertFalse(request.matches(0, new Hash(prefixChanged, Cryptography.DEFAULT_DIGEST_TYPE)));

        // A difference after the prefix isn't seen
        final byte[] suffixChanged = hash.copyToByteArray();
        suffixChanged[PREFIX_LENGTH] ^= 1;
        assertTrue(request.matches(0, new Hash(suffixChanged, Cryptography.DEFAULT_DIGEST_TYPE)));
    }

    @Test
    @DisplayName("Every byte of every prefix is compared, in 8-byte steps and in the remaining bytes")
    void everyPrefixByteCompared() {
        final List<Hash> hashes = randomHashes(new Random(), RANGE.count());
        for (final int length : new int[] {1, 8, 12, 16, 20, FULL_HASH_LENGTH}) {
            final PullVirtualTreeRequest request = new PullVirtualTreeRequest(RANGE, hashes, length);
            for (int index = 0; index < hashes.size(); index++) {
                for (int i = 0; i < FULL_HASH_LENGTH; i++) {
                    final byte[] changed = hashes.get(index).copyToByteArray();
                    changed[i] ^= 1;
                    assertEquals(
                            i >= length,
                            request.matches(index, new Hash(changed, Cryptography.DEFAULT_DIGEST_TYPE)),
                            "length=" + length + ", index=" + index + ", changed byte=" + i);
                }
            }
        }
    }

    @Test
    @DisplayName("A null hash on the learner matches only a null hash on the teacher")
    void nullHashMatches() {
        final PullVirtualTreeRequest request = single(7, Cryptography.NULL_HASH, PREFIX_LENGTH);
        assertTrue(request.matches(0, Cryptography.NULL_HASH));
        assertFalse(request.matches(0, randomHash(new Random(), Cryptography.DEFAULT_DIGEST_TYPE)));
    }

    @Test
    @DisplayName("A prefix from 1 byte to a full hash is parsed and compared with the beginning of the hash")
    void anyPrefixLength() {
        final List<Hash> hashes = randomHashes(new Random(), 2);
        for (final int length : new int[] {1, 20, FULL_HASH_LENGTH}) {
            final byte[] prefixes = new byte[2 * length];
            hashes.get(0).getBytes().getBytes(0, prefixes, 0, length);
            hashes.get(1).getBytes().getBytes(0, prefixes, length, length);
            // paths 3 and 4
            final PullVirtualTreeRequest request = PullVirtualTreeRequest.parseFrom(requestBytes(3, 2, prefixes));
            assertEquals(new NodeRange(3, 2), request.range());
            assertEquals(length, request.hashPrefixLength());
            assertTrue(request.matches(0, hashes.get(0)));
            assertTrue(request.matches(1, hashes.get(1)));
        }
    }

    @ParameterizedTest
    // A full hash is 48 bytes, so 97 bytes can't be split in two, and 98 bytes are 49 per node
    @ValueSource(ints = {0, 1, 97, 98})
    @DisplayName("Parsing rejects prefixes that can't be split between the nodes, or are longer than a hash")
    void wrongPrefixesLength(final int prefixesLength) {
        // paths 3 and 4
        final BufferedData in = requestBytes(3, 2, new byte[prefixesLength]);
        assertThrows(IllegalArgumentException.class, () -> PullVirtualTreeRequest.parseFrom(in));
    }

    @ParameterizedTest
    @CsvSource({
        // more than 8 nodes
        "3, 9",
        // a uint32 count above the largest int, parsed as negative
        "3, -1",
        // the largest uint64, parsed as -1
        "-1, 1",
        // the second path, or the last one, is beyond the largest long
        "9223372036854775807, 2",
        "9223372036854775806, 5"
    })
    @DisplayName("Parsing rejects a wrong count, or a path that isn't a non-negative long")
    void wrongRange(final long path, final int count) {
        final BufferedData in = requestBytes(path, count, new byte[PREFIX_LENGTH * Math.abs(count)]);
        assertThrows(IllegalArgumentException.class, () -> PullVirtualTreeRequest.parseFrom(in));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                // no count
                "0803" + "1A01FF",
                // no hash prefixes
                "0803" + "1001",
                // a fixed64 path
                "090300000000000000" + "1A01FF",
                // a hash prefixes length beyond the end
                "0803" + "1A02FF",
                // a fixed32 count
                "0803" + "1503000000" + "1A02FFFF",
                // an unknown field
                "0803" + "1A01FF" + "2801"
            })
    @DisplayName("Parsing rejects malformed requests")
    void malformedRequestRejected(final String hex) {
        final BufferedData in = BufferedData.wrap(HexFormat.of().parseHex(hex));
        assertThrows(IllegalArgumentException.class, () -> PullVirtualTreeRequest.parseFrom(in));
    }

    @Test
    @DisplayName("Round-trip serialization with full hashes")
    void roundTripFullHash() {
        final List<Hash> hashes = randomHashes(new Random(), RANGE.count());
        final PullVirtualTreeRequest original = new PullVirtualTreeRequest(RANGE, hashes, FULL_HASH_LENGTH);

        final PullVirtualTreeRequest deserialized = roundTrip(original);

        assertEquals(FULL_HASH_LENGTH, deserialized.hashPrefixLength());
        for (int i = 0; i < hashes.size(); i++) {
            assertEquals(
                    hashes.get(i).getBytes(),
                    deserialized.hashPrefixes().slice((long) i * FULL_HASH_LENGTH, FULL_HASH_LENGTH));
        }
        // A prefix length beyond the hash length sends full hashes
        assertEquals(original, new PullVirtualTreeRequest(RANGE, hashes, FULL_HASH_LENGTH + 10));
    }

    @Test
    @DisplayName("A full hash matches only the same hash, even if only the last byte differs")
    void fullHashMatches() {
        final Hash hash = randomHash(new Random(), Cryptography.DEFAULT_DIGEST_TYPE);
        final PullVirtualTreeRequest request = single(5, hash, FULL_HASH_LENGTH);

        assertTrue(request.matches(0, new Hash(hash.copyToByteArray(), Cryptography.DEFAULT_DIGEST_TYPE)));

        final byte[] lastByteChanged = hash.copyToByteArray();
        lastByteChanged[lastByteChanged.length - 1] ^= 1;
        assertFalse(request.matches(0, new Hash(lastByteChanged, Cryptography.DEFAULT_DIGEST_TYPE)));
    }

    @Test
    @DisplayName("An empty range, or prefixes that can't be split between the nodes from 1 byte to a full hash, are "
            + "rejected")
    void wrongPrefixes() {
        final NodeRange single = new NodeRange(1);
        assertThrows(IllegalArgumentException.class, () -> new PullVirtualTreeRequest(single, Bytes.EMPTY));
        assertThrows(
                IllegalArgumentException.class,
                () -> new PullVirtualTreeRequest(single, Bytes.wrap(new byte[FULL_HASH_LENGTH + 1])));
        // 5 nodes, 16 bytes
        assertThrows(
                IllegalArgumentException.class,
                () -> new PullVirtualTreeRequest(RANGE, Bytes.wrap(new byte[PREFIX_LENGTH])));
        assertThrows(
                IllegalArgumentException.class,
                () -> new PullVirtualTreeRequest(new NodeRange(1, 0), Bytes.wrap(new byte[PREFIX_LENGTH])));
        // The prefix length is the prefixes length divided by the number of nodes
        assertEquals(
                PREFIX_LENGTH,
                new PullVirtualTreeRequest(RANGE, Bytes.wrap(new byte[RANGE.count() * PREFIX_LENGTH]))
                        .hashPrefixLength());
    }

    @Test
    @DisplayName("The learner gives a hash for every node of the range")
    void wrongNumberOfHashes() {
        final List<Hash> hashes = randomHashes(new Random(), RANGE.count() - 1);
        assertThrows(IllegalArgumentException.class, () -> new PullVirtualTreeRequest(RANGE, hashes, PREFIX_LENGTH));
    }

    @ParameterizedTest
    @CsvSource({
        "1, 1",
        "127, 1",
        "128, 2",
        "16383, 2",
        "16384, 3",
        "34359738367, 5",
        "34359738368, 6",
        "9223372036854775807, 9"
    })
    @DisplayName("Path is a varint, as long as the path needs")
    void pathIsVarint(final long path, final int pathSize) {
        final Hash hash = randomHash(new Random(), Cryptography.DEFAULT_DIGEST_TYPE);
        final byte[] bytes = write(single(path, hash, PREFIX_LENGTH));
        // path: tag and varint; count: tag and 1-byte varint; prefixes: tag, length and the prefix bytes
        assertEquals(1 + pathSize + 2 + 2 + PREFIX_LENGTH, bytes.length);

        final PullVirtualTreeRequest deserialized = PullVirtualTreeRequest.parseFrom(BufferedData.wrap(bytes));
        assertEquals(path, deserialized.range().firstPath());
        assertTrue(deserialized.matches(0, hash));
    }

    @Test
    @DisplayName("A request is the path and the count as varints, then the prefixes as one bytes field")
    void layout() {
        final List<Hash> hashes = randomHashes(new Random(), 2);
        final byte[] prefixes = new byte[2 * PREFIX_LENGTH];
        hashes.get(0).getBytes().getBytes(0, prefixes, 0, PREFIX_LENGTH);
        hashes.get(1).getBytes().getBytes(0, prefixes, PREFIX_LENGTH, PREFIX_LENGTH);

        // path 300 = 0b10_0101100: the low 7 bits with the continuation bit, then the rest; count 2; prefixes: 32
        // bytes
        assertArrayEquals(
                concat("08AC02" + "1002" + "1A20", prefixes),
                write(new PullVirtualTreeRequest(new NodeRange(300, 2), hashes, PREFIX_LENGTH)));
        // count 1 is written too
        final byte[] prefix = hashes.get(0).getBytes().slice(0, PREFIX_LENGTH).toByteArray();
        assertArrayEquals(concat("08AC02" + "1001" + "1A10", prefix), write(single(300, hashes.get(0), PREFIX_LENGTH)));
        // the root path is the protobuf default 0, which isn't written
        assertArrayEquals(
                concat("1001" + "1A10", prefix),
                write(single(MerklePathUtils.ROOT_PATH, hashes.get(0), PREFIX_LENGTH)));
    }

    private static byte[] concat(final String hex, final byte[] bytes) {
        final byte[] header = HexFormat.of().parseHex(hex);
        final byte[] result = new byte[header.length + bytes.length];
        System.arraycopy(header, 0, result, 0, header.length);
        System.arraycopy(bytes, 0, result, header.length, bytes.length);
        return result;
    }

    /**
     * Writes a request with the given fields. A 0 field isn't written, as in a real request.
     */
    private static BufferedData requestBytes(final long path, final int count, final byte[] prefixes) {
        final BufferedData out = BufferedData.allocate(32 + prefixes.length);
        ProtoWriterTools.writeLong(out, PullVirtualTreeRequest.FIELD_PULLREQUEST_PATH, path);
        ProtoWriterTools.writeInteger(out, PullVirtualTreeRequest.FIELD_PULLREQUEST_COUNT, count);
        ReconnectProto.writeDelimited(
                out, PullVirtualTreeRequest.FIELD_PULLREQUEST_HASH_PREFIXES, Bytes.wrap(prefixes));
        out.flip();
        return out;
    }
}
