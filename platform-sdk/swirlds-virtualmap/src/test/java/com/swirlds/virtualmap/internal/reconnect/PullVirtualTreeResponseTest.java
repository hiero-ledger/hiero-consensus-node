// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.internal.reconnect;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.hedera.pbj.runtime.ProtoConstants;
import com.hedera.pbj.runtime.ProtoParserTools;
import com.hedera.pbj.runtime.io.buffer.BufferedData;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.virtualmap.MerklePathUtils;
import com.swirlds.virtualmap.datasource.VirtualLeafBytes;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class PullVirtualTreeResponseTest {

    @Test
    @DisplayName("Round-trip: root response with leaf path range")
    void roundTripRootResponse() {
        final PullVirtualTreeResponse original =
                new PullVirtualTreeResponse(MerklePathUtils.ROOT_PATH, false, 10, 99, null);

        final byte[] bytes = new byte[original.getSizeInBytes()];
        original.writeTo(BufferedData.wrap(bytes));

        final PullVirtualTreeResponse deserialized = PullVirtualTreeResponse.parseFrom(BufferedData.wrap(bytes));

        assertNotNull(deserialized);
        assertEquals(MerklePathUtils.ROOT_PATH, deserialized.path());
        assertFalse(deserialized.isClean());
        assertEquals(10, deserialized.firstLeafPath());
        assertEquals(99, deserialized.lastLeafPath());
        assertNull(deserialized.leafData());
    }

    @Test
    @DisplayName("Round-trip: clean root response")
    void roundTripCleanRootResponse() {
        final PullVirtualTreeResponse original =
                new PullVirtualTreeResponse(MerklePathUtils.ROOT_PATH, true, 5, 20, null);

        final byte[] bytes = new byte[original.getSizeInBytes()];
        original.writeTo(BufferedData.wrap(bytes));

        final PullVirtualTreeResponse deserialized = PullVirtualTreeResponse.parseFrom(BufferedData.wrap(bytes));

        assertNotNull(deserialized);
        assertTrue(deserialized.isClean());
        assertEquals(5, deserialized.firstLeafPath());
        assertEquals(20, deserialized.lastLeafPath());
    }

    @Test
    @DisplayName("Round-trip: clean internal node (no leaf data, no path range)")
    void roundTripCleanInternal() {
        final PullVirtualTreeResponse original = new PullVirtualTreeResponse(3, true, -1, -1, null);

        final byte[] bytes = new byte[original.getSizeInBytes()];
        original.writeTo(BufferedData.wrap(bytes));

        final PullVirtualTreeResponse deserialized = PullVirtualTreeResponse.parseFrom(BufferedData.wrap(bytes));

        assertNotNull(deserialized);
        assertEquals(3, deserialized.path());
        assertTrue(deserialized.isClean());
        assertEquals(0, deserialized.firstLeafPath());
        assertEquals(0, deserialized.lastLeafPath());
        assertNull(deserialized.leafData());
    }

    @Test
    @DisplayName("Round-trip: dirty internal node (no leaf data)")
    void roundTripDirtyInternal() {
        final PullVirtualTreeResponse original = new PullVirtualTreeResponse(2, false, -1, -1, null);

        final byte[] bytes = new byte[original.getSizeInBytes()];
        original.writeTo(BufferedData.wrap(bytes));

        final PullVirtualTreeResponse deserialized = PullVirtualTreeResponse.parseFrom(BufferedData.wrap(bytes));

        assertNotNull(deserialized);
        assertEquals(2, deserialized.path());
        assertFalse(deserialized.isClean());
        assertNull(deserialized.leafData());
    }

    @Test
    @DisplayName("Round-trip: dirty leaf with key and value")
    void roundTripDirtyLeafWithKeyAndValue() {
        final Bytes key = Bytes.wrap("test-key".getBytes());
        final Bytes value = Bytes.wrap("test-value".getBytes());
        final VirtualLeafBytes<?> leafData = new VirtualLeafBytes<>(15, key, value);

        final PullVirtualTreeResponse original = new PullVirtualTreeResponse(15, false, -1, -1, leafData);

        final byte[] bytes = new byte[original.getSizeInBytes()];
        original.writeTo(BufferedData.wrap(bytes));

        final PullVirtualTreeResponse deserialized = PullVirtualTreeResponse.parseFrom(BufferedData.wrap(bytes));

        assertNotNull(deserialized);
        assertEquals(15, deserialized.path());
        assertFalse(deserialized.isClean());
        assertNotNull(deserialized.leafData());
        assertEquals(key, deserialized.leafData().keyBytes());
        assertEquals(value, deserialized.leafData().valueBytes());
    }

    @Test
    @DisplayName("Round-trip: dirty leaf with key and empty value")
    void roundTripDirtyLeafWithEmptyValue() {
        final Bytes key = Bytes.wrap("some-key".getBytes());
        final VirtualLeafBytes<?> leafData = new VirtualLeafBytes<>(25, key, Bytes.EMPTY);

        final PullVirtualTreeResponse original = new PullVirtualTreeResponse(25, false, -1, -1, leafData);

        final byte[] bytes = new byte[original.getSizeInBytes()];
        original.writeTo(BufferedData.wrap(bytes));

        final PullVirtualTreeResponse deserialized = PullVirtualTreeResponse.parseFrom(BufferedData.wrap(bytes));

        assertNotNull(deserialized);
        assertNotNull(deserialized.leafData());
        assertEquals(key, deserialized.leafData().keyBytes());
        assertEquals(Bytes.EMPTY, deserialized.leafData().valueBytes());
    }

    @Test
    @DisplayName("Round-trip: dirty leaf without a value")
    void roundTripDirtyLeafWithoutValue() {
        final Bytes key = Bytes.wrap("some-key".getBytes());
        final PullVirtualTreeResponse original =
                new PullVirtualTreeResponse(25, false, -1, -1, new VirtualLeafBytes<>(25, key, null));

        final byte[] bytes = new byte[original.getSizeInBytes()];
        original.writeTo(BufferedData.wrap(bytes));

        final PullVirtualTreeResponse deserialized = PullVirtualTreeResponse.parseFrom(BufferedData.wrap(bytes));

        assertNotNull(deserialized.leafData());
        assertEquals(key, deserialized.leafData().keyBytes());
        assertNull(deserialized.leafData().valueBytes());
    }

    @Test
    @DisplayName("Round-trip: clean leaf (no leaf data sent)")
    void roundTripCleanLeaf() {
        final PullVirtualTreeResponse original = new PullVirtualTreeResponse(50, true, -1, -1, null);

        final byte[] bytes = new byte[original.getSizeInBytes()];
        original.writeTo(BufferedData.wrap(bytes));

        final PullVirtualTreeResponse deserialized = PullVirtualTreeResponse.parseFrom(BufferedData.wrap(bytes));

        assertNotNull(deserialized);
        assertEquals(50, deserialized.path());
        assertTrue(deserialized.isClean());
        assertNull(deserialized.leafData());
    }

    @Test
    @DisplayName("getSizeInBytes matches actual serialized size for all variants")
    void sizeMatchesActualOutput() {
        final PullVirtualTreeResponse[] variants = {
            // Root
            new PullVirtualTreeResponse(MerklePathUtils.ROOT_PATH, true, 1, 100, null),
            // Clean internal
            new PullVirtualTreeResponse(5, true, -1, -1, null),
            // Dirty internal
            new PullVirtualTreeResponse(3, false, -1, -1, null),
            // Dirty leaf with data
            new PullVirtualTreeResponse(
                    10,
                    false,
                    -1,
                    -1,
                    new VirtualLeafBytes<>(10, Bytes.wrap("k".getBytes()), Bytes.wrap("v".getBytes())))
        };

        for (final PullVirtualTreeResponse response : variants) {
            final byte[] buf = new byte[response.getSizeInBytes()];
            final BufferedData out = BufferedData.wrap(buf);
            response.writeTo(out);
            assertEquals(
                    response.getSizeInBytes(),
                    out.position(),
                    "Size mismatch for response with path=" + response.path());
        }
    }

    @Test
    @DisplayName("Root response is larger than non-root due to leaf path fields")
    void rootResponseLargerThanNonRoot() {
        final PullVirtualTreeResponse root = new PullVirtualTreeResponse(MerklePathUtils.ROOT_PATH, true, 1, 100, null);
        final PullVirtualTreeResponse nonRoot = new PullVirtualTreeResponse(5, true, -1, -1, null);

        // Root includes two extra leaf path fields
        assertTrue(root.getSizeInBytes() > nonRoot.getSizeInBytes());
    }

    @Test
    @DisplayName("Large key and value bytes round-trip correctly")
    void largeKeyAndValue() {
        final byte[] largeKeyBytes = new byte[4096];
        final byte[] largeValueBytes = new byte[8192];
        for (int i = 0; i < largeKeyBytes.length; i++) {
            largeKeyBytes[i] = (byte) (i & 0xFF);
        }
        for (int i = 0; i < largeValueBytes.length; i++) {
            largeValueBytes[i] = (byte) ((i * 3) & 0xFF);
        }
        final Bytes key = Bytes.wrap(largeKeyBytes);
        final Bytes value = Bytes.wrap(largeValueBytes);
        final VirtualLeafBytes<?> leafData = new VirtualLeafBytes<>(100, key, value);

        final PullVirtualTreeResponse original = new PullVirtualTreeResponse(100, false, -1, -1, leafData);

        final byte[] bytes = new byte[original.getSizeInBytes()];
        original.writeTo(BufferedData.wrap(bytes));

        final PullVirtualTreeResponse deserialized = PullVirtualTreeResponse.parseFrom(BufferedData.wrap(bytes));

        assertNotNull(deserialized);
        assertNotNull(deserialized.leafData());
        assertEquals(key, deserialized.leafData().keyBytes());
        assertEquals(value, deserialized.leafData().valueBytes());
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
        final PullVirtualTreeResponse original = new PullVirtualTreeResponse(path, true, -1, -1, null);

        final byte[] bytes = new byte[original.getSizeInBytes()];
        final BufferedData out = BufferedData.wrap(bytes);
        original.writeTo(out);
        assertEquals(bytes.length, out.position());
        // path: tag + varint; a clean node has no other fields
        assertEquals(1 + pathSize, bytes.length);

        final PullVirtualTreeResponse deserialized = PullVirtualTreeResponse.parseFrom(BufferedData.wrap(bytes));
        assertEquals(path, deserialized.path());
        assertTrue(deserialized.isClean());
    }

    @ParameterizedTest
    @ValueSource(longs = {-1, 1, 3_600_013_870L, 7_200_027_740L, Long.MAX_VALUE})
    @DisplayName("Leaf paths in the root response round-trip, including the empty tree's -1")
    void rootLeafPathsRoundTrip(final long leafPath) {
        final PullVirtualTreeResponse original =
                new PullVirtualTreeResponse(MerklePathUtils.ROOT_PATH, false, leafPath, leafPath, null);

        final byte[] bytes = new byte[original.getSizeInBytes()];
        final BufferedData out = BufferedData.wrap(bytes);
        original.writeTo(out);
        assertEquals(bytes.length, out.position());

        final PullVirtualTreeResponse deserialized = PullVirtualTreeResponse.parseFrom(BufferedData.wrap(bytes));
        assertEquals(leafPath, deserialized.firstLeafPath());
        assertEquals(leafPath, deserialized.lastLeafPath());
    }

    @Test
    @DisplayName("Only a dirty node without leaf data carries the dirty flag")
    void dirtyFlagOnlyWithoutLeafData() {
        // path 5: tag + 1-byte varint
        final int pathSize = 2;
        assertEquals(pathSize, new PullVirtualTreeResponse(5, true, -1, -1, null).getSizeInBytes());
        // the flag: tag + 1 byte
        assertEquals(pathSize + 2, new PullVirtualTreeResponse(5, false, -1, -1, null).getSizeInBytes());
        // key "k" and value "v": tag + length + 1 byte each, no flag
        final VirtualLeafBytes<?> leaf =
                new VirtualLeafBytes<>(5, Bytes.wrap("k".getBytes()), Bytes.wrap("v".getBytes()));
        final PullVirtualTreeResponse dirtyLeaf = new PullVirtualTreeResponse(5, false, -1, -1, leaf);
        assertEquals(pathSize + 3 + 3, dirtyLeaf.getSizeInBytes());

        final byte[] bytes = new byte[dirtyLeaf.getSizeInBytes()];
        dirtyLeaf.writeTo(BufferedData.wrap(bytes));
        assertFalse(PullVirtualTreeResponse.parseFrom(BufferedData.wrap(bytes)).isClean());
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 3, 4})
    @DisplayName("A fixed64 path field is rejected")
    void fixed64PathRejected(final int fieldNumber) {
        final BufferedData in = BufferedData.allocate(1 + Long.BYTES);
        in.writeVarInt(
                (fieldNumber << ProtoParserTools.TAG_FIELD_OFFSET) | ProtoConstants.WIRE_TYPE_FIXED_64_BIT.ordinal(),
                false);
        in.writeLong(42);
        in.flip();
        assertThrows(IllegalArgumentException.class, () -> PullVirtualTreeResponse.parseFrom(in));
    }
}
