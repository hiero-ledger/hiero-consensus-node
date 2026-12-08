// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.internal.reconnect;

import static org.hiero.base.crypto.test.fixtures.CryptoRandomUtils.randomHash;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.hedera.pbj.runtime.ProtoConstants;
import com.hedera.pbj.runtime.ProtoWriterTools;
import com.hedera.pbj.runtime.io.buffer.BufferedData;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.virtualmap.MerklePathUtils;
import java.util.ArrayList;
import java.util.Arrays;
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

    /** Paths that are close to each other, but not all next to each other. */
    private static final long[] PATHS = {87, 88, 90, 91, 93};

    private static List<Hash> randomHashes(final Random random, final int count) {
        final List<Hash> hashes = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            hashes.add(randomHash(random, Cryptography.DEFAULT_DIGEST_TYPE));
        }
        return hashes;
    }

    private static PullVirtualTreeRequest single(final long path, final Hash hash, final int prefixLength) {
        return new PullVirtualTreeRequest(new long[] {path}, List.of(hash), prefixLength);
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
        assertArrayEquals(new long[] {42}, deserialized.paths());
        assertEquals(PREFIX_LENGTH, deserialized.hashPrefixLength());
        assertTrue(deserialized.matches(0, hash));
    }

    @Test
    @DisplayName("Round-trip serialization of several nodes: every node's prefix is compared with its own hash")
    void roundTripSeveral() {
        final List<Hash> hashes = randomHashes(new Random(), PATHS.length);
        final PullVirtualTreeRequest original = new PullVirtualTreeRequest(PATHS, hashes, PREFIX_LENGTH);

        final PullVirtualTreeRequest deserialized = roundTrip(original);

        assertEquals(original, deserialized);
        assertArrayEquals(PATHS, deserialized.paths());
        assertEquals(PREFIX_LENGTH, deserialized.hashPrefixLength());
        for (int i = 0; i < hashes.size(); i++) {
            for (int j = 0; j < hashes.size(); j++) {
                assertEquals(i == j, deserialized.matches(i, hashes.get(j)), "index=" + i + ", hash=" + j);
            }
        }
    }

    @Test
    @DisplayName("Paths in any order round-trip, and the largest number of paths too")
    void roundTripAnyOrder() {
        final Random random = new Random();
        final long[] unordered = {1_000_000, 7, 8, 0, Long.MAX_VALUE, 5};
        assertArrayEquals(
                unordered,
                roundTrip(new PullVirtualTreeRequest(unordered, randomHashes(random, unordered.length), PREFIX_LENGTH))
                        .paths());

        final long[] most = new long[PullVirtualTreeRequest.MAX_PATHS];
        for (int i = 0; i < most.length; i++) {
            most[i] = 100 + 2L * i;
        }
        assertArrayEquals(
                most,
                roundTrip(new PullVirtualTreeRequest(most, randomHashes(random, most.length), PREFIX_LENGTH))
                        .paths());
    }

    @Test
    @DisplayName("Round-trip serialization for root path")
    void roundTripRootPath() {
        final Hash hash = randomHash(new Random(), Cryptography.DEFAULT_DIGEST_TYPE);
        final PullVirtualTreeRequest deserialized = roundTrip(single(MerklePathUtils.ROOT_PATH, hash, PREFIX_LENGTH));

        assertTrue(deserialized.isRoot());
        assertArrayEquals(new long[] {MerklePathUtils.ROOT_PATH}, deserialized.paths());
        assertTrue(deserialized.matches(0, hash));
        assertFalse(single(1, hash, PREFIX_LENGTH).isRoot());
    }

    @Test
    @DisplayName("A single node request carries the path and one prefix")
    void singleSize() {
        final PullVirtualTreeRequest request =
                single(1, randomHash(new Random(), Cryptography.DEFAULT_DIGEST_TYPE), PREFIX_LENGTH);

        // path: tag and 1-byte varint; prefixes: tag, length and the prefix bytes
        assertEquals(2 + 2 + PREFIX_LENGTH, request.getSizeInBytes());
        assertEquals(request.getSizeInBytes(), write(request).length);
    }

    @Test
    @DisplayName("A request for several nodes carries the first path, a byte per other close path, and the prefixes")
    void severalSize() {
        final PullVirtualTreeRequest request =
                new PullVirtualTreeRequest(PATHS, randomHashes(new Random(), PATHS.length), PREFIX_LENGTH);

        // path: tag and 1-byte varint; deltas: tag, length and 4 1-byte varints; prefixes: tag, length and 5 prefixes
        assertEquals(2 + 2 + 4 + 2 + 5 * PREFIX_LENGTH, request.getSizeInBytes());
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
        final List<Hash> hashes = randomHashes(new Random(), PATHS.length);
        for (final int length : new int[] {1, 8, 12, 16, 20, FULL_HASH_LENGTH}) {
            final PullVirtualTreeRequest request = new PullVirtualTreeRequest(PATHS, hashes, length);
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
            final PullVirtualTreeRequest request =
                    PullVirtualTreeRequest.parseFrom(requestBytes(3, new long[] {1}, prefixes));
            assertArrayEquals(new long[] {3, 4}, request.paths());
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
        final BufferedData in = requestBytes(3, new long[] {1}, new byte[prefixesLength]);
        assertThrows(IllegalArgumentException.class, () -> PullVirtualTreeRequest.parseFrom(in));
    }

    @Test
    @DisplayName("Parsing rejects a negative path, a path beyond the largest long, and too many paths")
    void wrongPaths() {
        // 3 - 4 is negative
        final BufferedData negative = requestBytes(3, new long[] {-4}, new byte[2 * PREFIX_LENGTH]);
        assertThrows(IllegalArgumentException.class, () -> PullVirtualTreeRequest.parseFrom(negative));
        // the largest long + 1 overflows
        final BufferedData overflow = requestBytes(Long.MAX_VALUE, new long[] {1}, new byte[2 * PREFIX_LENGTH]);
        assertThrows(IllegalArgumentException.class, () -> PullVirtualTreeRequest.parseFrom(overflow));
        // a uint64 path beyond the largest long
        final BufferedData beyondLong = requestBytes(-1, new long[0], new byte[PREFIX_LENGTH]);
        assertThrows(IllegalArgumentException.class, () -> PullVirtualTreeRequest.parseFrom(beyondLong));
        // one path too many
        final long[] deltas = new long[PullVirtualTreeRequest.MAX_PATHS];
        Arrays.fill(deltas, 1);
        final BufferedData tooMany = requestBytes(3, deltas, new byte[(deltas.length + 1) * PREFIX_LENGTH]);
        assertThrows(IllegalArgumentException.class, () -> PullVirtualTreeRequest.parseFrom(tooMany));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                // no hash prefixes
                "0803",
                // a fixed64 path
                "090300000000000000" + "1A01FF",
                // a hash prefixes length beyond the end
                "0803" + "1A02FF",
                // path deltas that aren't packed
                "0803" + "1002" + "1A02FFFF",
                // a path deltas length beyond the end
                "0803" + "1209" + "02",
                // an unknown field
                "0803" + "1A01FF" + "2001"
            })
    @DisplayName("Parsing rejects malformed requests")
    void malformedRequestRejected(final String hex) {
        final BufferedData in = BufferedData.wrap(HexFormat.of().parseHex(hex));
        assertThrows(IllegalArgumentException.class, () -> PullVirtualTreeRequest.parseFrom(in));
    }

    @Test
    @DisplayName("Round-trip serialization with full hashes")
    void roundTripFullHash() {
        final List<Hash> hashes = randomHashes(new Random(), PATHS.length);
        final PullVirtualTreeRequest original = new PullVirtualTreeRequest(PATHS, hashes, FULL_HASH_LENGTH);

        final PullVirtualTreeRequest deserialized = roundTrip(original);

        assertEquals(FULL_HASH_LENGTH, deserialized.hashPrefixLength());
        for (int i = 0; i < hashes.size(); i++) {
            assertEquals(
                    hashes.get(i).getBytes(),
                    deserialized.hashPrefixes().slice((long) i * FULL_HASH_LENGTH, FULL_HASH_LENGTH));
        }
        // A prefix length beyond the hash length sends full hashes
        assertEquals(original, new PullVirtualTreeRequest(PATHS, hashes, FULL_HASH_LENGTH + 10));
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
    @DisplayName("A prefix length outside 1 to a full hash, or prefixes that don't fit the paths, are rejected")
    void wrongPrefixes() {
        final long[] single = {1};
        assertThrows(IllegalArgumentException.class, () -> new PullVirtualTreeRequest(single, Bytes.EMPTY, 0));
        assertThrows(
                IllegalArgumentException.class,
                () -> new PullVirtualTreeRequest(
                        single, Bytes.wrap(new byte[FULL_HASH_LENGTH + 1]), FULL_HASH_LENGTH + 1));
        assertThrows(
                IllegalArgumentException.class,
                () -> new PullVirtualTreeRequest(PATHS, Bytes.wrap(new byte[PREFIX_LENGTH]), PREFIX_LENGTH));
    }

    @Test
    @DisplayName("A request has from 1 to MAX_PATHS paths, none of them negative")
    void wrongNumberOfPaths() {
        assertThrows(IllegalArgumentException.class, () -> new PullVirtualTreeRequest(new long[0], Bytes.EMPTY, 1));
        final int tooMany = PullVirtualTreeRequest.MAX_PATHS + 1;
        assertThrows(
                IllegalArgumentException.class,
                () -> new PullVirtualTreeRequest(new long[tooMany], Bytes.wrap(new byte[tooMany]), 1));
        assertThrows(
                IllegalArgumentException.class,
                () -> new PullVirtualTreeRequest(new long[] {1, -2}, Bytes.wrap(new byte[2]), 1));
    }

    @Test
    @DisplayName("The learner gives a hash for every path")
    void wrongNumberOfHashes() {
        final List<Hash> hashes = randomHashes(new Random(), PATHS.length - 1);
        assertThrows(IllegalArgumentException.class, () -> new PullVirtualTreeRequest(PATHS, hashes, PREFIX_LENGTH));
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
        // path: tag and varint; prefixes: tag, length and the prefix bytes
        assertEquals(1 + pathSize + 2 + PREFIX_LENGTH, bytes.length);

        final PullVirtualTreeRequest deserialized = PullVirtualTreeRequest.parseFrom(BufferedData.wrap(bytes));
        assertArrayEquals(new long[] {path}, deserialized.paths());
        assertTrue(deserialized.matches(0, hash));
    }

    @Test
    @DisplayName("A request is the first path, the differences to the other paths, then the prefixes")
    void layout() {
        final List<Hash> hashes = randomHashes(new Random(), 3);
        final byte[] prefixes = new byte[3 * PREFIX_LENGTH];
        for (int i = 0; i < 3; i++) {
            hashes.get(i).getBytes().getBytes(0, prefixes, i * PREFIX_LENGTH, PREFIX_LENGTH);
        }

        // path 300 = 0b10_0101100: the low 7 bits with the continuation bit, then the rest; path deltas: +1 and
        // -2 as zigzag varints 2 and 3; prefixes: 48 bytes
        assertArrayEquals(
                concat("08AC02" + "12020203" + "1A30", prefixes),
                write(new PullVirtualTreeRequest(new long[] {300, 301, 299}, hashes, PREFIX_LENGTH)));
        // a single path has no path deltas
        final byte[] prefix = hashes.get(0).getBytes().slice(0, PREFIX_LENGTH).toByteArray();
        assertArrayEquals(concat("08AC02" + "1A10", prefix), write(single(300, hashes.get(0), PREFIX_LENGTH)));
        // the root path isn't written either
        assertArrayEquals(
                concat("1A10", prefix), write(single(MerklePathUtils.ROOT_PATH, hashes.get(0), PREFIX_LENGTH)));
    }

    private static byte[] concat(final String hex, final byte[] bytes) {
        final byte[] header = HexFormat.of().parseHex(hex);
        final byte[] result = new byte[header.length + bytes.length];
        System.arraycopy(header, 0, result, 0, header.length);
        System.arraycopy(bytes, 0, result, header.length, bytes.length);
        return result;
    }

    /**
     * Writes a request with the given fields, whatever their values are. Path deltas aren't written if there are none.
     */
    private static BufferedData requestBytes(final long path, final long[] deltas, final byte[] prefixes) {
        final BufferedData out = BufferedData.allocate(32 + 10 * deltas.length + prefixes.length);
        ProtoWriterTools.writeLong(out, PullVirtualTreeRequest.FIELD_PULLREQUEST_PATH, path);
        if (deltas.length > 0) {
            final BufferedData packed = BufferedData.allocate(10 * deltas.length);
            for (final long delta : deltas) {
                packed.writeVarLong(delta, true);
            }
            packed.flip();
            ProtoWriterTools.writeTag(
                    out, PullVirtualTreeRequest.FIELD_PULLREQUEST_PATH_DELTAS, ProtoConstants.WIRE_TYPE_DELIMITED);
            out.writeVarInt((int) packed.remaining(), false);
            out.writeBytes(packed);
        }
        ReconnectProto.writeDelimited(
                out, PullVirtualTreeRequest.FIELD_PULLREQUEST_HASH_PREFIXES, Bytes.wrap(prefixes));
        out.flip();
        return out;
    }
}
