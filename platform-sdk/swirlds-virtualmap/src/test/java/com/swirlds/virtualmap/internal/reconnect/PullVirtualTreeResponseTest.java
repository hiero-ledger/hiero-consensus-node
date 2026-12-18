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
    @DisplayName("Round-trip: internal nodes, clean and dirty")
    void roundTripInternalNodes() {
        final long[] paths = {31, 33, 34, 35, 37, 38};
        // 34, 35 and 38 are dirty
        final PullVirtualTreeResponse deserialized =
                roundTrip(new PullVirtualTreeResponse(paths, 0b10_1100, 0, 0, List.of()));

        assertArrayEquals(paths, deserialized.paths());
        assertEquals(
                List.of(
                        new Node(31, true, null),
                        new Node(33, true, null),
                        new Node(34, false, null),
                        new Node(35, false, null),
                        new Node(37, true, null),
                        new Node(38, false, null)),
                nodes(deserialized));
    }

    @Test
    @DisplayName("Round-trip: leaves, clean and dirty, with and without values")
    void roundTripLeaves() {
        final long[] paths = {32, 33, 34, 35, 36, 37, 38};
        final VirtualLeafBytes<?> leaf32 = leaf(32, "key32", "value32");
        final VirtualLeafBytes<?> leaf34 = leaf(34, "key34", null);
        final VirtualLeafBytes<?> leaf35 = leaf(35, "key35", "");
        final VirtualLeafBytes<?> leaf38 = leaf(38, "key38", "value38");
        final PullVirtualTreeResponse deserialized = roundTrip(
                new PullVirtualTreeResponse(paths, 0b100_1101, 0, 0, List.of(leaf32, leaf34, leaf35, leaf38)));

        assertArrayEquals(paths, deserialized.paths());
        assertEquals(0b100_1101, deserialized.dirtyMask());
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
    @DisplayName("Round-trip: the largest number of nodes, all dirty")
    void roundTripMostNodes() {
        final long[] paths = new long[PullVirtualTreeRequest.MAX_PATHS];
        for (int i = 0; i < paths.length; i++) {
            paths[i] = 1000 - i;
        }
        final PullVirtualTreeResponse deserialized = roundTrip(new PullVirtualTreeResponse(paths, -1, 0, 0, List.of()));

        assertArrayEquals(paths, deserialized.paths());
        assertEquals(-1, deserialized.dirtyMask());
        assertTrue(nodes(deserialized).stream().noneMatch(Node::isClean));
    }

    @Test
    @DisplayName("Only the root response carries the leaf paths")
    void onlyRootHasLeafPaths() {
        // root path isn't written; first leaf path 1; last leaf path 100
        assertArrayEquals(
                HexFormat.of().parseHex("2001" + "2864"),
                write(PullVirtualTreeResponse.single(MerklePathUtils.ROOT_PATH, true, 1, 100, null)));
        // path 5, and no leaf paths
        assertArrayEquals(
                HexFormat.of().parseHex("0805"), write(PullVirtualTreeResponse.single(5, true, 1, 100, null)));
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
        // path: tag and varint. A clean node has no other fields
        assertEquals(1 + pathSize, bytes.length);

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
    @DisplayName("A response has a dirty mask within the paths, and no leaves or a leaf for every dirty node")
    void wrongResponseRejected() {
        final long[] paths = {5, 6};
        // The dirty mask has a node beyond the paths
        assertThrows(IllegalArgumentException.class, () -> new PullVirtualTreeResponse(paths, 0b100, 0, 0, List.of()));
        // Fewer leaves than dirty nodes
        assertThrows(
                IllegalArgumentException.class,
                () -> new PullVirtualTreeResponse(paths, 0b11, 0, 0, List.of(leaf(5, "k", "v"))));
        // A leaf for a clean node
        assertThrows(
                IllegalArgumentException.class,
                () -> new PullVirtualTreeResponse(paths, 0b10, 0, 0, List.of(leaf(5, "k", "v"))));
        // Leaves out of order
        assertThrows(
                IllegalArgumentException.class,
                () -> new PullVirtualTreeResponse(paths, 0b11, 0, 0, List.of(leaf(6, "k", "v"), leaf(5, "k", "v"))));
        // No paths, or a negative one
        assertThrows(
                IllegalArgumentException.class, () -> new PullVirtualTreeResponse(new long[0], 0, 0, 0, List.of()));
        assertThrows(
                IllegalArgumentException.class, () -> new PullVirtualTreeResponse(new long[] {-5}, 0, 0, 0, List.of()));
    }

    @Test
    @DisplayName("A response is the paths, the mask of dirty nodes, the leaf paths for the root, then the leaves")
    void layout() {
        // path 300: tag and 2-byte varint. A clean single node has nothing else
        assertArrayEquals(
                HexFormat.of().parseHex("08AC02"), write(PullVirtualTreeResponse.single(300, true, -1, -1, null)));
        // path 5; path deltas: +1 as zigzag varint 2; dirty mask: path 6; a 6-byte leaf with key "k" and value "v"
        assertArrayEquals(
                HexFormat.of().parseHex("0805" + "120102" + "1802" + "3206" + "0A016B" + "120176"),
                write(new PullVirtualTreeResponse(new long[] {5, 6}, 0b10, -1, -1, List.of(leaf(6, "k", "v")))));
        // clean nodes have no dirty mask
        assertArrayEquals(
                HexFormat.of().parseHex("0805" + "120102"),
                write(new PullVirtualTreeResponse(new long[] {5, 6}, 0, -1, -1, List.of())));
        // a dirty leaf without a value has no value field
        assertArrayEquals(
                HexFormat.of().parseHex("0807" + "1801" + "3203" + "0A016B"),
                write(PullVirtualTreeResponse.single(7, false, -1, -1, leaf(7, "k", null))));
        // root path isn't written; dirty mask; leaf paths -1 as the largest uint64, 10-byte varints
        assertArrayEquals(
                HexFormat.of().parseHex("1801" + "20" + "FFFFFFFFFFFFFFFFFF01" + "28" + "FFFFFFFFFFFFFFFFFF01"),
                write(PullVirtualTreeResponse.single(MerklePathUtils.ROOT_PATH, false, -1, -1, null)));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                // dirty mask beyond the paths
                "0805" + "1802",
                // a leaf, but no dirty node
                "0805" + "3203" + "0A016B",
                // two dirty nodes, but one leaf
                "0805" + "120102" + "1803" + "3203" + "0A016B",
                // a leaf without a key
                "0805" + "1801" + "3203" + "120176",
                // a key longer than the leaf
                "0805" + "1801" + "3203" + "0A056B",
                // a leaf longer than the response
                "0805" + "1801" + "3209" + "0A016B",
                // an unknown leaf field
                "0805" + "1801" + "3205" + "0A016B" + "1801",
                // an unknown field
                "0805" + "4801",
                // a fixed64 path
                "09" + "0500000000000000",
                // path deltas that aren't packed
                "0805" + "1002",
                // a negative path: 5 - 9
                "0805" + "120111"
            })
    @DisplayName("Parsing rejects malformed responses")
    void malformedResponseRejected(final String hex) {
        final BufferedData in = BufferedData.wrap(HexFormat.of().parseHex(hex));
        assertThrows(IllegalArgumentException.class, () -> PullVirtualTreeResponse.parseFrom(in));
    }
}
