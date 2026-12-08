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
    @DisplayName("Round-trip: a group of internal nodes")
    void roundTripInternalGroup() {
        // Grand children of path 3, 3 ranks below: paths 31 to 38. Paths 32 and 36 aren't in the group
        final NodeGroup group = new NodeGroup(3, 3, 0b1101_1101);
        final PullVirtualTreeResponse deserialized =
                roundTrip(new PullVirtualTreeResponse(group, 0b0100_0101, 0, 0, List.of()));

        assertEquals(group, deserialized.group());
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
    @DisplayName("Round-trip: a group of leaves, clean and dirty, with and without values")
    void roundTripLeafGroup() {
        // Grand children of path 3, 3 ranks below: paths 31 to 38
        final NodeGroup group = new NodeGroup(3, 3, 0b1111_1110);
        final VirtualLeafBytes<?> leaf32 = leaf(32, "key32", "value32");
        final VirtualLeafBytes<?> leaf34 = leaf(34, "key34", null);
        final VirtualLeafBytes<?> leaf35 = leaf(35, "key35", "");
        final VirtualLeafBytes<?> leaf38 = leaf(38, "key38", "value38");
        final PullVirtualTreeResponse deserialized = roundTrip(
                new PullVirtualTreeResponse(group, 0b0110_0100, 0, 0, List.of(leaf32, leaf34, leaf35, leaf38)));

        assertEquals(group, deserialized.group());
        assertEquals(0b0110_0100, deserialized.cleanMask());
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
    @DisplayName("Root response is larger than non-root due to leaf path fields")
    void rootResponseLargerThanNonRoot() {
        final PullVirtualTreeResponse root =
                PullVirtualTreeResponse.single(MerklePathUtils.ROOT_PATH, true, 1, 100, null);
        final PullVirtualTreeResponse nonRoot = PullVirtualTreeResponse.single(5, true, -1, -1, null);

        // Root includes two 8-byte leaf paths
        assertEquals(nonRoot.getSizeInBytes() + 16, root.getSizeInBytes());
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
        // path: varint; depth, clean mask and leaf mask: 1 byte each
        assertEquals(pathSize + 3, bytes.length);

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
    @DisplayName("A response has a clean mask within the group, and dirty leaves of the group in path order")
    void wrongResponseRejected() {
        // Children of path 2: paths 5 and 6
        final NodeGroup group = new NodeGroup(2, 1, 0b11);
        // The clean mask has a node that isn't in the group
        assertThrows(IllegalArgumentException.class, () -> new PullVirtualTreeResponse(group, 0b100, 0, 0, List.of()));
        // A leaf that isn't in the group
        assertThrows(
                IllegalArgumentException.class,
                () -> new PullVirtualTreeResponse(group, 0, 0, 0, List.of(leaf(7, "k", "v"))));
        // A clean leaf
        assertThrows(
                IllegalArgumentException.class,
                () -> new PullVirtualTreeResponse(group, 0b01, 0, 0, List.of(leaf(5, "k", "v"))));
        // Leaves out of order
        assertThrows(
                IllegalArgumentException.class,
                () -> new PullVirtualTreeResponse(group, 0, 0, 0, List.of(leaf(6, "k", "v"), leaf(5, "k", "v"))));
    }

    @Test
    @DisplayName("A response is the group, the clean mask, the leaf paths for the root, then the leaf data")
    void layout() {
        // path 300: two varint bytes; depth 0; clean mask; leaf mask
        assertArrayEquals(
                HexFormat.of().parseHex("AC02000100"), write(PullVirtualTreeResponse.single(300, true, -1, -1, null)));
        // path 2; depth 1; mask: both children, paths 5 and 6; clean mask: path 5; leaf mask and value mask:
        // path 6; key length 1; key "k"; value length 1; value "v"
        assertArrayEquals(
                HexFormat.of().parseHex("020103010202016B0176"),
                write(new PullVirtualTreeResponse(
                        new NodeGroup(2, 1, 0b11), 0b01, -1, -1, List.of(leaf(6, "k", "v")))));
        // root path; depth 0; clean mask: dirty; leaf paths as 8-byte longs; leaf mask
        assertArrayEquals(
                HexFormat.of().parseHex("0000" + "00" + "FFFFFFFFFFFFFFFF" + "FFFFFFFFFFFFFFFF" + "00"),
                write(PullVirtualTreeResponse.single(MerklePathUtils.ROOT_PATH, false, -1, -1, null)));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                // depth 4
                "0504FF000000",
                // empty mask
                "0501000000",
                // mask bits beyond the depth
                "0501040000",
                // clean mask beyond the mask
                "0500020000",
                // leaf mask beyond the mask
                "0500000200",
                // a clean leaf
                "0500010100016B",
                // value mask beyond the leaf mask
                "05000001026B",
                // a key longer than the rest of the response
                "050000010005" + "6B",
                // bytes after the response
                "05000100FF",
                // bytes after a leaf without a value
                "0500000100016B76"
            })
    @DisplayName("Parsing rejects malformed responses")
    void malformedResponseRejected(final String hex) {
        final BufferedData in = BufferedData.wrap(HexFormat.of().parseHex(hex));
        assertThrows(IllegalArgumentException.class, () -> PullVirtualTreeResponse.parseFrom(in));
    }
}
