// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.internal.reconnect;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.hedera.pbj.runtime.io.buffer.BufferedData;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.virtualmap.MerklePathUtils;
import com.swirlds.virtualmap.datasource.VirtualLeafBytes;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class PullVirtualTreeResponseTest {

    /** A node passed to {@link PullVirtualTreeResponse.NodeConsumer}. */
    private record Node(long path, boolean isClean, VirtualLeafBytes<?> leafData) {}

    private static List<Node> nodes(final PullVirtualTreeResponse response) {
        final List<Node> nodes = new ArrayList<>();
        response.forEachNode((path, isClean, leafData) -> nodes.add(new Node(path, isClean, leafData)));
        return nodes;
    }

    private static VirtualLeafBytes<?> leaf(final long path, final String key, final String value) {
        return new VirtualLeafBytes<>(
                path, Bytes.wrap(key.getBytes()), (value == null) ? null : Bytes.wrap(value.getBytes()));
    }

    private static byte[] write(final PullVirtualTreeResponse response) {
        final byte[] bytes = new byte[response.getSizeInBytes()];
        final BufferedData out = BufferedData.wrap(bytes);
        response.writeTo(out);
        assertEquals(bytes.length, out.position());
        return bytes;
    }

    private static PullVirtualTreeResponse roundTrip(final PullVirtualTreeResponse response) {
        return PullVirtualTreeResponse.parseFrom(BufferedData.wrap(write(response)));
    }

    @Test
    @DisplayName("Round-trip: root response with leaf path range")
    void roundTripRootResponse() {
        final PullVirtualTreeResponse deserialized =
                roundTrip(PullVirtualTreeResponse.single(MerklePathUtils.ROOT_PATH, false, 10, 99, null));

        assertTrue(deserialized.isRoot());
        assertEquals(10, deserialized.firstLeafPath());
        assertEquals(99, deserialized.lastLeafPath());
        assertEquals(List.of(new Node(MerklePathUtils.ROOT_PATH, false, null)), nodes(deserialized));
    }

    @Test
    @DisplayName("Round-trip: clean root response")
    void roundTripCleanRootResponse() {
        final PullVirtualTreeResponse deserialized =
                roundTrip(PullVirtualTreeResponse.single(MerklePathUtils.ROOT_PATH, true, 5, 20, null));

        assertTrue(deserialized.isRoot());
        assertEquals(5, deserialized.firstLeafPath());
        assertEquals(20, deserialized.lastLeafPath());
        assertEquals(List.of(new Node(MerklePathUtils.ROOT_PATH, true, null)), nodes(deserialized));
    }

    @Test
    @DisplayName("Round-trip: single internal nodes, without leaf path range")
    void roundTripSingleInternal() {
        for (final boolean isClean : new boolean[] {true, false}) {
            final PullVirtualTreeResponse deserialized =
                    roundTrip(PullVirtualTreeResponse.single(3, isClean, -1, -1, null));

            assertFalse(deserialized.isRoot());
            assertEquals(0, deserialized.firstLeafPath());
            assertEquals(0, deserialized.lastLeafPath());
            assertEquals(List.of(new Node(3, isClean, null)), nodes(deserialized));
        }
    }

    @Test
    @DisplayName("Round-trip: a range of internal nodes")
    void roundTripInternalRange() {
        // Paths 31 to 38. Paths 34, 35 and 38 are dirty
        final NodeRange range = new NodeRange(31, 8);
        final PullVirtualTreeResponse deserialized =
                roundTrip(new PullVirtualTreeResponse(range, 0b1001_1000, 0, 0, List.of()));

        assertEquals(range, deserialized.range());
        assertEquals(
                List.of(
                        new Node(31, true, null),
                        new Node(32, true, null),
                        new Node(33, true, null),
                        new Node(34, false, null),
                        new Node(35, false, null),
                        new Node(36, true, null),
                        new Node(37, true, null),
                        new Node(38, false, null)),
                nodes(deserialized));
    }

    @Test
    @DisplayName("Round-trip: a range of leaves, clean and dirty, with and without values")
    void roundTripLeafRange() {
        // Paths 32 to 38. Paths 32, 34, 35 and 38 are dirty
        final NodeRange range = new NodeRange(32, 7);
        final VirtualLeafBytes<?> leaf32 = leaf(32, "key32", "value32");
        final VirtualLeafBytes<?> leaf34 = leaf(34, "key34", null);
        final VirtualLeafBytes<?> leaf35 = leaf(35, "key35", "");
        final VirtualLeafBytes<?> leaf38 = leaf(38, "key38", "value38");
        final PullVirtualTreeResponse deserialized = roundTrip(
                new PullVirtualTreeResponse(range, 0b0100_1101, 0, 0, List.of(leaf32, leaf34, leaf35, leaf38)));

        assertEquals(range, deserialized.range());
        assertEquals(0b0100_1101, deserialized.dirtyMask());
        assertEquals(
                List.of(
                        new Node(32, false, leaf32),
                        new Node(33, true, null),
                        new Node(34, false, leaf34),
                        new Node(35, false, leaf35),
                        new Node(36, true, null),
                        new Node(37, true, null),
                        new Node(38, false, leaf38)),
                nodes(deserialized));
        assertNull(deserialized.leaves().get(1).valueBytes());
        assertEquals(Bytes.EMPTY, deserialized.leaves().get(2).valueBytes());
    }

    @Test
    @DisplayName("Only the root response carries the leaf paths")
    void onlyRootHasLeafPaths() {
        // root path isn't written; count 1; first leaf path 1; last leaf path 100
        assertArrayEquals(
                HexFormat.of().parseHex("1001" + "2001" + "2864"),
                write(PullVirtualTreeResponse.single(MerklePathUtils.ROOT_PATH, true, 1, 100, null)));
        // path 5, count 1, and no leaf paths
        assertArrayEquals(
                HexFormat.of().parseHex("0805" + "1001"), write(PullVirtualTreeResponse.single(5, true, 1, 100, null)));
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

        final PullVirtualTreeResponse deserialized =
                roundTrip(PullVirtualTreeResponse.single(100, false, -1, -1, leafData));

        assertEquals(key, deserialized.leaves().getFirst().keyBytes());
        assertEquals(value, deserialized.leaves().getFirst().valueBytes());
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
        final byte[] bytes = write(PullVirtualTreeResponse.single(path, true, -1, -1, null));
        // path: tag and varint; count: tag and 1-byte varint. A clean node has no other fields
        assertEquals(1 + pathSize + 2, bytes.length);

        final PullVirtualTreeResponse deserialized = PullVirtualTreeResponse.parseFrom(BufferedData.wrap(bytes));
        assertEquals(List.of(new Node(path, true, null)), nodes(deserialized));
    }

    @ParameterizedTest
    @ValueSource(longs = {-1, 1, 3_600_013_870L, 7_200_027_740L, Long.MAX_VALUE})
    @DisplayName("Leaf paths in the root response round-trip, including the empty tree's -1")
    void rootLeafPathsRoundTrip(final long leafPath) {
        final PullVirtualTreeResponse deserialized =
                roundTrip(PullVirtualTreeResponse.single(MerklePathUtils.ROOT_PATH, false, leafPath, leafPath, null));
        assertEquals(leafPath, deserialized.firstLeafPath());
        assertEquals(leafPath, deserialized.lastLeafPath());
    }

    @Test
    @DisplayName("A response has a dirty mask within the range, and no leaves or a leaf for every dirty node")
    void wrongResponseRejected() {
        // Paths 5 and 6
        final NodeRange range = new NodeRange(5, 2);
        // The dirty mask has a node that isn't in the range
        assertThrows(IllegalArgumentException.class, () -> new PullVirtualTreeResponse(range, 0b100, 0, 0, List.of()));
        // Fewer leaves than dirty nodes
        assertThrows(
                IllegalArgumentException.class,
                () -> new PullVirtualTreeResponse(range, 0b11, 0, 0, List.of(leaf(5, "k", "v"))));
        // A leaf for a clean node
        assertThrows(
                IllegalArgumentException.class,
                () -> new PullVirtualTreeResponse(range, 0b10, 0, 0, List.of(leaf(5, "k", "v"))));
        // A leaf that isn't in the range
        assertThrows(
                IllegalArgumentException.class,
                () -> new PullVirtualTreeResponse(range, 0b01, 0, 0, List.of(leaf(7, "k", "v"))));
        // Leaves out of order
        assertThrows(
                IllegalArgumentException.class,
                () -> new PullVirtualTreeResponse(range, 0b11, 0, 0, List.of(leaf(6, "k", "v"), leaf(5, "k", "v"))));
    }

    @Test
    @DisplayName("A response is the range, the mask of dirty nodes, the leaf paths for the root, then the leaves")
    void layout() {
        // path 300: tag and 2-byte varint; count 1. A clean single node has nothing else
        assertArrayEquals(
                HexFormat.of().parseHex("08AC02" + "1001"),
                write(PullVirtualTreeResponse.single(300, true, -1, -1, null)));
        // path 5; count: paths 5 and 6; dirty mask: path 6; a 6-byte leaf with key "k" and value "v"
        assertArrayEquals(
                HexFormat.of().parseHex("0805" + "1002" + "1802" + "3206" + "0A016B" + "120176"),
                write(new PullVirtualTreeResponse(new NodeRange(5, 2), 0b10, -1, -1, List.of(leaf(6, "k", "v")))));
        // a fully clean range has no dirty mask
        assertArrayEquals(
                HexFormat.of().parseHex("0805" + "1002"),
                write(new PullVirtualTreeResponse(new NodeRange(5, 2), 0, -1, -1, List.of())));
        // a dirty leaf without a value has no value field
        assertArrayEquals(
                HexFormat.of().parseHex("0807" + "1001" + "1801" + "3203" + "0A016B"),
                write(PullVirtualTreeResponse.single(7, false, -1, -1, leaf(7, "k", null))));
        // root path isn't written; count 1; dirty mask; leaf paths -1 as the largest uint64, 10-byte varints
        assertArrayEquals(
                HexFormat.of()
                        .parseHex("1001" + "1801" + "20" + "FFFFFFFFFFFFFFFFFF01" + "28" + "FFFFFFFFFFFFFFFFFF01"),
                write(PullVirtualTreeResponse.single(MerklePathUtils.ROOT_PATH, false, -1, -1, null)));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                // no count
                "0805",
                // more than 8 nodes
                "0805" + "1009",
                // a uint32 count above the largest int, parsed as negative
                "0805" + "10FFFFFFFF0F",
                // the largest uint64 path, parsed as -1
                "08" + "FFFFFFFFFFFFFFFFFF01" + "1001",
                // the second path is beyond the largest long
                "08" + "FFFFFFFFFFFFFFFF7F" + "1002",
                // dirty mask beyond the nodes
                "0805" + "1001" + "1802",
                "0805" + "1002" + "1804",
                // leaf data, but no dirty node
                "0805" + "1001" + "3203" + "0A016B",
                // two dirty nodes, but one leaf
                "0805" + "1002" + "1803" + "3203" + "0A016B",
                // a leaf without a key
                "0805" + "1001" + "1801" + "3203" + "120176",
                // a key longer than the leaf
                "0805" + "1001" + "1801" + "3203" + "0A056B",
                // a leaf longer than the response
                "0805" + "1001" + "1801" + "3209" + "0A016B",
                // an unknown leaf field
                "0805" + "1001" + "1801" + "3205" + "0A016B" + "1801",
                // an unknown field
                "0805" + "1001" + "4801",
                // a fixed64 path
                "09" + "0500000000000000" + "1001"
            })
    @DisplayName("Parsing rejects malformed responses")
    void malformedResponseRejected(final String hex) {
        final BufferedData in = BufferedData.wrap(HexFormat.of().parseHex(hex));
        assertThrows(IllegalArgumentException.class, () -> PullVirtualTreeResponse.parseFrom(in));
    }
}
