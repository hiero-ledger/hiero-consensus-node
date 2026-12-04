// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.internal.reconnect;

import static org.hiero.base.crypto.test.fixtures.CryptoRandomUtils.randomHash;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.hedera.pbj.runtime.ProtoConstants;
import com.hedera.pbj.runtime.ProtoParserTools;
import com.hedera.pbj.runtime.ProtoWriterTools;
import com.hedera.pbj.runtime.io.buffer.BufferedData;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.virtualmap.MerklePathUtils;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Random;
import org.hiero.base.crypto.Cryptography;
import org.hiero.base.crypto.Hash;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class PullVirtualTreeRequestTest {

    private static final int PREFIX_LENGTH = 16;
    private static final int FULL_HASH_LENGTH = Cryptography.DEFAULT_DIGEST_TYPE.digestLength();

    @Test
    @DisplayName("Round-trip serialization with path and hash")
    void roundTrip() {
        final long path = 42;
        final Hash hash = randomHash(new Random(), Cryptography.DEFAULT_DIGEST_TYPE);
        final PullVirtualTreeRequest original = new PullVirtualTreeRequest(path, hash, PREFIX_LENGTH);
        // The learner's request keeps the full hash without copying it, and writes only its prefix
        assertSame(hash.getBytes(), original.hashBytes());
        assertEquals(PREFIX_LENGTH, original.hashPrefixLength());

        final byte[] bytes = new byte[original.getSizeInBytes()];
        original.writeTo(BufferedData.wrap(bytes));

        final PullVirtualTreeRequest deserialized = PullVirtualTreeRequest.parseFrom(BufferedData.wrap(bytes));

        assertNotNull(deserialized);
        assertEquals(original.path(), deserialized.path());
        assertEquals(PREFIX_LENGTH, deserialized.hashPrefixLength());
        assertEquals(PREFIX_LENGTH, deserialized.hashBytes().length());
        assertArrayEquals(
                hash.getBytes().slice(0, PREFIX_LENGTH).toByteArray(),
                deserialized.hashBytes().toByteArray());
        assertTrue(deserialized.matches(hash));
    }

    @Test
    @DisplayName("Round-trip serialization for root path")
    void roundTripRootPath() {
        final Hash hash = randomHash(new Random(), Cryptography.DEFAULT_DIGEST_TYPE);
        final PullVirtualTreeRequest original =
                new PullVirtualTreeRequest(MerklePathUtils.ROOT_PATH, hash, PREFIX_LENGTH);

        final byte[] bytes = new byte[original.getSizeInBytes()];
        original.writeTo(BufferedData.wrap(bytes));

        final PullVirtualTreeRequest deserialized = PullVirtualTreeRequest.parseFrom(BufferedData.wrap(bytes));

        assertNotNull(deserialized);
        assertEquals(MerklePathUtils.ROOT_PATH, deserialized.path());
        assertEquals(PREFIX_LENGTH, deserialized.hashPrefixLength());
        assertTrue(deserialized.matches(hash));
    }

    @Test
    @DisplayName("getSizeInBytes matches actual serialized size")
    void sizeMatchesActualOutput() {
        final Random random = new Random();
        for (final long path : new long[] {MerklePathUtils.ROOT_PATH, 100}) {
            final PullVirtualTreeRequest request = new PullVirtualTreeRequest(
                    path, randomHash(random, Cryptography.DEFAULT_DIGEST_TYPE), PREFIX_LENGTH);
            final BufferedData out = BufferedData.wrap(new byte[request.getSizeInBytes()]);
            request.writeTo(out);
            assertEquals(request.getSizeInBytes(), out.position());
        }
    }

    @Test
    @DisplayName("Request carries only the hash prefix")
    void sizeWithHashPrefix() {
        final PullVirtualTreeRequest request = new PullVirtualTreeRequest(
                1, randomHash(new Random(), Cryptography.DEFAULT_DIGEST_TYPE), PREFIX_LENGTH);

        // path: tag + 1-byte varint; hash prefix: tag + length + prefix bytes
        assertEquals(1 + 1 + 1 + 1 + PREFIX_LENGTH, request.getSizeInBytes());
    }

    @Test
    @DisplayName("A hash matches if and only if its prefix is the same")
    void matches() {
        final Random random = new Random();
        final Hash hash = randomHash(random, Cryptography.DEFAULT_DIGEST_TYPE);
        final PullVirtualTreeRequest request = new PullVirtualTreeRequest(5, hash, PREFIX_LENGTH);

        assertTrue(request.matches(hash));
        assertTrue(request.matches(new Hash(hash.copyToByteArray(), Cryptography.DEFAULT_DIGEST_TYPE)));
        assertFalse(request.matches(randomHash(random, Cryptography.DEFAULT_DIGEST_TYPE)));

        // A difference in the prefix is a mismatch
        final byte[] prefixChanged = hash.copyToByteArray();
        prefixChanged[PREFIX_LENGTH - 1] ^= 1;
        assertFalse(request.matches(new Hash(prefixChanged, Cryptography.DEFAULT_DIGEST_TYPE)));

        // A difference after the prefix isn't seen
        final byte[] suffixChanged = hash.copyToByteArray();
        suffixChanged[PREFIX_LENGTH] ^= 1;
        assertTrue(request.matches(new Hash(suffixChanged, Cryptography.DEFAULT_DIGEST_TYPE)));
    }

    @Test
    @DisplayName("Every byte of the prefix is compared, in 8-byte steps and in the remaining bytes")
    void everyPrefixByteCompared() {
        final Hash hash = randomHash(new Random(), Cryptography.DEFAULT_DIGEST_TYPE);
        for (final int length : new int[] {8, 12, 16, 20, FULL_HASH_LENGTH}) {
            final PullVirtualTreeRequest request = new PullVirtualTreeRequest(1, hash, length);
            for (int i = 0; i < FULL_HASH_LENGTH; i++) {
                final byte[] changed = hash.copyToByteArray();
                changed[i] ^= 1;
                assertEquals(
                        i >= length,
                        request.matches(new Hash(changed, Cryptography.DEFAULT_DIGEST_TYPE)),
                        "length=" + length + ", changed byte=" + i);
            }
        }
    }

    @Test
    @DisplayName("A null hash on the learner matches only a null hash on the teacher")
    void nullHashMatches() {
        final PullVirtualTreeRequest request = new PullVirtualTreeRequest(7, Cryptography.NULL_HASH, PREFIX_LENGTH);
        assertTrue(request.matches(Cryptography.NULL_HASH));
        assertFalse(request.matches(randomHash(new Random(), Cryptography.DEFAULT_DIGEST_TYPE)));
    }

    @Test
    @DisplayName("Parsing rejects a request without a hash prefix")
    void missingPrefix() {
        final byte[] bytes = new byte[16];
        final BufferedData out = BufferedData.wrap(bytes);
        ProtoWriterTools.writeLong(out, PullVirtualTreeRequest.FIELD_PULLREQUEST_PATH, 3);
        final BufferedData in = BufferedData.wrap(bytes, 0, (int) out.position());

        assertThrows(IllegalArgumentException.class, () -> PullVirtualTreeRequest.parseFrom(in));
    }

    @Test
    @DisplayName("A prefix from 1 byte to a full hash is parsed and compared with the beginning of the hash")
    void anyPrefixLength() {
        final Hash hash = randomHash(new Random(), Cryptography.DEFAULT_DIGEST_TYPE);
        for (final int length : new int[] {1, 20, FULL_HASH_LENGTH}) {
            final Bytes prefix = hash.getBytes().slice(0, length);
            final PullVirtualTreeRequest request = PullVirtualTreeRequest.parseFrom(requestBytes(prefix));
            assertEquals(prefix, request.hashBytes());
            assertEquals(length, request.hashPrefixLength());
            assertTrue(request.matches(hash));
        }
    }

    @Test
    @DisplayName("Parsing rejects an empty prefix and one longer than a hash")
    void wrongPrefixLength() {
        final Hash hash = randomHash(new Random(), Cryptography.DEFAULT_DIGEST_TYPE);
        final byte[] longerThanHash = new byte[FULL_HASH_LENGTH + 1];
        hash.getBytes().writeTo(longerThanHash, 0);
        for (final Bytes prefix : new Bytes[] {Bytes.EMPTY, Bytes.wrap(longerThanHash)}) {
            final BufferedData in = requestBytes(prefix);
            assertThrows(IllegalArgumentException.class, () -> PullVirtualTreeRequest.parseFrom(in));
        }
    }

    @Test
    @DisplayName("A prefix longer than the hash never matches")
    void longerPrefixDoesNotMatch() {
        final Hash hash = randomHash(new Random(), Cryptography.DEFAULT_DIGEST_TYPE);
        final byte[] longerThanHash = new byte[FULL_HASH_LENGTH + 1];
        hash.getBytes().writeTo(longerThanHash, 0);
        final PullVirtualTreeRequest request =
                new PullVirtualTreeRequest(3, Bytes.wrap(longerThanHash), longerThanHash.length);
        assertFalse(request.matches(hash));
    }

    /**
     * Writes a request with path 3 and the given hash prefix.
     */
    private static BufferedData requestBytes(final Bytes prefix) {
        final byte[] bytes = new byte[64];
        final BufferedData out = BufferedData.wrap(bytes);
        ProtoWriterTools.writeLong(out, PullVirtualTreeRequest.FIELD_PULLREQUEST_PATH, 3);
        try {
            ProtoWriterTools.writeBytes(out, PullVirtualTreeRequest.FIELD_PULLREQUEST_HASH_PREFIX, prefix, false);
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
        return BufferedData.wrap(bytes, 0, (int) out.position());
    }

    @Test
    @DisplayName("Round-trip serialization with a full hash")
    void roundTripFullHash() {
        final Hash hash = randomHash(new Random(), Cryptography.DEFAULT_DIGEST_TYPE);
        final PullVirtualTreeRequest original = new PullVirtualTreeRequest(42, hash, FULL_HASH_LENGTH);

        final byte[] bytes = new byte[original.getSizeInBytes()];
        original.writeTo(BufferedData.wrap(bytes));
        final PullVirtualTreeRequest deserialized = PullVirtualTreeRequest.parseFrom(BufferedData.wrap(bytes));

        assertEquals(42, deserialized.path());
        assertArrayEquals(hash.copyToByteArray(), deserialized.hashBytes().toByteArray());
        // path: tag + 1-byte varint; hash: tag + length + hash bytes
        assertEquals(1 + 1 + 1 + 1 + FULL_HASH_LENGTH, original.getSizeInBytes());

        // A prefix length beyond the hash length sends the full hash
        assertEquals(original, new PullVirtualTreeRequest(42, hash, FULL_HASH_LENGTH + 10));
    }

    @Test
    @DisplayName("A full hash matches only the same hash, even if only the last byte differs")
    void fullHashMatches() {
        final Hash hash = randomHash(new Random(), Cryptography.DEFAULT_DIGEST_TYPE);
        final PullVirtualTreeRequest request = new PullVirtualTreeRequest(5, hash, FULL_HASH_LENGTH);

        assertTrue(request.matches(new Hash(hash.copyToByteArray(), Cryptography.DEFAULT_DIGEST_TYPE)));

        final byte[] lastByteChanged = hash.copyToByteArray();
        lastByteChanged[lastByteChanged.length - 1] ^= 1;
        assertFalse(request.matches(new Hash(lastByteChanged, Cryptography.DEFAULT_DIGEST_TYPE)));
    }

    @Test
    @DisplayName("A prefix length outside the hash bytes is rejected")
    void prefixLengthOutOfRange() {
        final Bytes hashBytes =
                randomHash(new Random(), Cryptography.DEFAULT_DIGEST_TYPE).getBytes();
        assertThrows(IllegalArgumentException.class, () -> new PullVirtualTreeRequest(1, hashBytes, -1));
        assertThrows(
                IllegalArgumentException.class, () -> new PullVirtualTreeRequest(1, hashBytes, FULL_HASH_LENGTH + 1));
    }

    @Test
    @DisplayName("Large path value round-trips correctly")
    void largePath() {
        final long largePath = Long.MAX_VALUE - 1;
        final Hash hash = randomHash(new Random(), Cryptography.DEFAULT_DIGEST_TYPE);
        final PullVirtualTreeRequest original = new PullVirtualTreeRequest(largePath, hash, PREFIX_LENGTH);

        final byte[] bytes = new byte[original.getSizeInBytes()];
        original.writeTo(BufferedData.wrap(bytes));

        final PullVirtualTreeRequest deserialized = PullVirtualTreeRequest.parseFrom(BufferedData.wrap(bytes));

        assertEquals(largePath, deserialized.path());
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
        final PullVirtualTreeRequest original = new PullVirtualTreeRequest(path, hash, PREFIX_LENGTH);

        final byte[] bytes = new byte[original.getSizeInBytes()];
        final BufferedData out = BufferedData.wrap(bytes);
        original.writeTo(out);
        assertEquals(bytes.length, out.position());
        // path: tag + varint; hash prefix: tag + length + prefix bytes
        assertEquals(1 + pathSize + 1 + 1 + PREFIX_LENGTH, bytes.length);

        final PullVirtualTreeRequest deserialized = PullVirtualTreeRequest.parseFrom(BufferedData.wrap(bytes));
        assertEquals(path, deserialized.path());
        assertTrue(deserialized.matches(hash));
    }

    @Test
    @DisplayName("The root path isn't written")
    void rootPathNotWritten() {
        final Hash hash = randomHash(new Random(), Cryptography.DEFAULT_DIGEST_TYPE);
        final PullVirtualTreeRequest original =
                new PullVirtualTreeRequest(MerklePathUtils.ROOT_PATH, hash, PREFIX_LENGTH);

        final byte[] bytes = new byte[original.getSizeInBytes()];
        original.writeTo(BufferedData.wrap(bytes));
        assertEquals(1 + 1 + PREFIX_LENGTH, bytes.length);
        assertEquals(
                MerklePathUtils.ROOT_PATH,
                PullVirtualTreeRequest.parseFrom(BufferedData.wrap(bytes)).path());
    }

    @Test
    @DisplayName("A fixed64 path is rejected")
    void fixed64PathRejected() {
        final BufferedData in = BufferedData.allocate(1 + Long.BYTES);
        in.writeVarInt(
                (PullVirtualTreeRequest.FIELD_PULLREQUEST_PATH.number() << ProtoParserTools.TAG_FIELD_OFFSET)
                        | ProtoConstants.WIRE_TYPE_FIXED_64_BIT.ordinal(),
                false);
        in.writeLong(42);
        in.flip();
        assertThrows(IllegalArgumentException.class, () -> PullVirtualTreeRequest.parseFrom(in));
    }
}
