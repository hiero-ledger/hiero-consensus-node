// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.internal.reconnect;

import static org.hiero.base.crypto.test.fixtures.CryptoRandomUtils.randomHash;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

    /** 5 of the 8 grand children of path 10, 3 ranks below: paths 87, 88, 90, 91 and 93. */
    private static final NodeGroup GROUP = new NodeGroup(10, 3, 0b0101_1011);

    private static List<Hash> randomHashes(final Random random, final int count) {
        final List<Hash> hashes = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            hashes.add(randomHash(random, Cryptography.DEFAULT_DIGEST_TYPE));
        }
        return hashes;
    }

    private static PullVirtualTreeRequest single(final long path, final Hash hash, final int prefixLength) {
        return new PullVirtualTreeRequest(NodeGroup.single(path), List.of(hash), prefixLength);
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
        assertEquals(NodeGroup.single(42), deserialized.group());
        assertEquals(PREFIX_LENGTH, deserialized.hashPrefixLength());
        assertTrue(deserialized.matches(0, hash));
    }

    @Test
    @DisplayName("Round-trip serialization of a group: every node's prefix is compared with its own hash")
    void roundTripGroup() {
        final List<Hash> hashes = randomHashes(new Random(), GROUP.size());
        final PullVirtualTreeRequest original = new PullVirtualTreeRequest(GROUP, hashes, PREFIX_LENGTH);

        final PullVirtualTreeRequest deserialized = roundTrip(original);

        assertEquals(original, deserialized);
        assertEquals(GROUP, deserialized.group());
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

        assertEquals(NodeGroup.single(MerklePathUtils.ROOT_PATH), deserialized.group());
        assertTrue(deserialized.matches(0, hash));
    }

    @Test
    @DisplayName("A single node request carries the path, the depth and one prefix")
    void singleSize() {
        final PullVirtualTreeRequest request =
                single(1, randomHash(new Random(), Cryptography.DEFAULT_DIGEST_TYPE), PREFIX_LENGTH);

        // path: 1-byte varint; depth: 1 byte; then the prefix bytes
        assertEquals(1 + 1 + PREFIX_LENGTH, request.getSizeInBytes());
    }

    @Test
    @DisplayName("A group request carries the path, the depth, the mask and a prefix for every node")
    void groupSize() {
        final PullVirtualTreeRequest request =
                new PullVirtualTreeRequest(GROUP, randomHashes(new Random(), GROUP.size()), PREFIX_LENGTH);

        // path: 1-byte varint; depth and mask: 1 byte each; then 5 prefixes
        assertEquals(1 + 2 + 5 * PREFIX_LENGTH, request.getSizeInBytes());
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
        final List<Hash> hashes = randomHashes(new Random(), GROUP.size());
        for (final int length : new int[] {1, 8, 12, 16, 20, FULL_HASH_LENGTH}) {
            final PullVirtualTreeRequest request = new PullVirtualTreeRequest(GROUP, hashes, length);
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
            // path 3, depth 1, both children
            final PullVirtualTreeRequest request = PullVirtualTreeRequest.parseFrom(requestBytes("030103", prefixes));
            assertEquals(new NodeGroup(3, 1, 0b11), request.group());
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
        // path 3, depth 1, both children
        final BufferedData in = requestBytes("030103", new byte[prefixesLength]);
        assertThrows(IllegalArgumentException.class, () -> PullVirtualTreeRequest.parseFrom(in));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                // depth 4
                "0304FF",
                // empty mask
                "030100",
                // mask bits beyond the depth
                "030104",
                "030210"
            })
    @DisplayName("Parsing rejects a wrong depth or mask")
    void wrongGroup(final String header) {
        final BufferedData in = requestBytes(header, new byte[PREFIX_LENGTH]);
        assertThrows(IllegalArgumentException.class, () -> PullVirtualTreeRequest.parseFrom(in));
    }

    @Test
    @DisplayName("Round-trip serialization with full hashes")
    void roundTripFullHash() {
        final List<Hash> hashes = randomHashes(new Random(), GROUP.size());
        final PullVirtualTreeRequest original = new PullVirtualTreeRequest(GROUP, hashes, FULL_HASH_LENGTH);

        final PullVirtualTreeRequest deserialized = roundTrip(original);

        assertEquals(FULL_HASH_LENGTH, deserialized.hashPrefixLength());
        for (int i = 0; i < hashes.size(); i++) {
            assertEquals(
                    hashes.get(i).getBytes(),
                    deserialized.hashPrefixes().slice((long) i * FULL_HASH_LENGTH, FULL_HASH_LENGTH));
        }
        // A prefix length beyond the hash length sends full hashes
        assertEquals(original, new PullVirtualTreeRequest(GROUP, hashes, FULL_HASH_LENGTH + 10));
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
    @DisplayName("A prefix length outside 1 to a full hash, or prefixes that don't fit the group, are rejected")
    void wrongPrefixes() {
        final NodeGroup single = NodeGroup.single(1);
        assertThrows(IllegalArgumentException.class, () -> new PullVirtualTreeRequest(single, Bytes.EMPTY, 0));
        assertThrows(
                IllegalArgumentException.class,
                () -> new PullVirtualTreeRequest(
                        single, Bytes.wrap(new byte[FULL_HASH_LENGTH + 1]), FULL_HASH_LENGTH + 1));
        assertThrows(
                IllegalArgumentException.class,
                () -> new PullVirtualTreeRequest(GROUP, Bytes.wrap(new byte[PREFIX_LENGTH]), PREFIX_LENGTH));
    }

    @Test
    @DisplayName("The learner gives a hash for every node of the group")
    void wrongNumberOfHashes() {
        final List<Hash> hashes = randomHashes(new Random(), GROUP.size() - 1);
        assertThrows(IllegalArgumentException.class, () -> new PullVirtualTreeRequest(GROUP, hashes, PREFIX_LENGTH));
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
        // path: varint; depth: 1 byte; then the prefix bytes
        assertEquals(pathSize + 1 + PREFIX_LENGTH, bytes.length);

        final PullVirtualTreeRequest deserialized = PullVirtualTreeRequest.parseFrom(BufferedData.wrap(bytes));
        assertEquals(path, deserialized.group().path());
        assertTrue(deserialized.matches(0, hash));
    }

    @Test
    @DisplayName("A request is the path as a varint, the depth, the mask if the depth isn't 0, then the prefixes")
    void layout() {
        final List<Hash> hashes = randomHashes(new Random(), 2);
        final byte[] prefixes = new byte[2 * PREFIX_LENGTH];
        hashes.get(0).getBytes().getBytes(0, prefixes, 0, PREFIX_LENGTH);
        hashes.get(1).getBytes().getBytes(0, prefixes, PREFIX_LENGTH, PREFIX_LENGTH);

        // 300 = 0b10_0101100: the low 7 bits with the continuation bit, then the rest; depth 3; mask 0x81
        assertArrayEquals(
                concat("AC020381", prefixes),
                write(new PullVirtualTreeRequest(new NodeGroup(300, 3, 0x81), hashes, PREFIX_LENGTH)));
        // depth 0, no mask
        assertArrayEquals(
                concat(
                        "AC0200",
                        hashes.get(0).getBytes().slice(0, PREFIX_LENGTH).toByteArray()),
                write(single(300, hashes.get(0), PREFIX_LENGTH)));
    }

    private static byte[] concat(final String header, final byte[] prefixes) {
        final BufferedData data = requestBytes(header, prefixes);
        return data.readBytes(Math.toIntExact(data.remaining())).toByteArray();
    }

    /**
     * Writes a request with the given header, in hex, and hash prefixes.
     */
    private static BufferedData requestBytes(final String header, final byte[] prefixes) {
        final byte[] headerBytes = HexFormat.of().parseHex(header);
        final BufferedData out = BufferedData.allocate(headerBytes.length + prefixes.length);
        out.writeBytes(headerBytes);
        out.writeBytes(prefixes);
        out.flip();
        return out;
    }
}
