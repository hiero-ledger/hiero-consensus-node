// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.internal.reconnect;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class NodeRangeTest {

    @Test
    void singleNode() {
        final NodeRange range = new NodeRange(42);
        assertEquals(1, range.count());
        assertEquals(42, range.lastPath());
        assertFalse(range.isEmpty());
    }

    @Test
    void empty() {
        assertTrue(new NodeRange(10, 0).isEmpty());
        assertTrue(NodeTraversalOrder.NOT_AVAILABLE_YET.isEmpty());
    }

    @Test
    void lastPath() {
        assertEquals(94, new NodeRange(87, NodeRange.MAX_SIZE).lastPath());
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, NodeRange.MAX_SIZE + 1})
    void wrongCount(final int count) {
        assertThrows(IllegalArgumentException.class, () -> new NodeRange(10, count));
    }
}
