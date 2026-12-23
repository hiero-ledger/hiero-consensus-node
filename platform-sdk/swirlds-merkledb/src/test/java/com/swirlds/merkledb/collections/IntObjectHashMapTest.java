// SPDX-License-Identifier: Apache-2.0
package com.swirlds.merkledb.collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class IntObjectHashMapTest {

    @Test
    void emptyMap() {
        final IntObjectHashMap<String> map = new IntObjectHashMap<>();
        assertTrue(map.isEmpty());
        assertEquals(0, map.size());
        assertNull(map.get(0));
        assertNull(map.get(42));
        map.forEach((k, v) -> {
            throw new AssertionError("no entries expected");
        });
    }

    @Test
    void getIfAbsentPutCallsSupplierOnlyOnce() {
        final IntObjectHashMap<String> map = new IntObjectHashMap<>();
        final AtomicInteger calls = new AtomicInteger();
        final String first = map.getIfAbsentPut(7, () -> "seven" + calls.incrementAndGet());
        final String second = map.getIfAbsentPut(7, () -> "seven" + calls.incrementAndGet());
        assertSame(first, second);
        assertEquals("seven1", first);
        assertEquals(1, calls.get());
        assertEquals(1, map.size());
        assertSame(first, map.get(7));
    }

    @Test
    void zeroNegativeAndExtremeKeys() {
        final IntObjectHashMap<Integer> map = new IntObjectHashMap<>(0);
        final int[] keys = {0, -1, 1, Integer.MIN_VALUE, Integer.MAX_VALUE};
        for (final int key : keys) {
            map.getIfAbsentPut(key, () -> key);
        }
        assertEquals(keys.length, map.size());
        for (final int key : keys) {
            assertEquals(key, map.get(key));
        }
    }

    @Test
    void matchesHashMapAcrossGrowth() {
        final IntObjectHashMap<Integer> map = new IntObjectHashMap<>();
        final Map<Integer, Integer> expected = new HashMap<>();
        final Random random = new Random(1234);
        for (int i = 0; i < 100_000; i++) {
            // a narrow key range gives repeated keys, the whole int range gives negative and large keys
            final int key = (i % 2 == 0) ? random.nextInt(50_000) : random.nextInt();
            final int value = i;
            final Integer actual = map.getIfAbsentPut(key, () -> value);
            final Integer previous = expected.putIfAbsent(key, value);
            assertEquals(previous == null ? value : previous, actual);
        }
        assertEquals(expected.size(), map.size());
        expected.forEach((k, v) -> assertEquals(v, map.get(k)));

        final Map<Integer, Integer> iterated = new HashMap<>();
        map.forEach((k, v) -> assertNull(iterated.put(k, v), "key iterated twice: " + k));
        assertEquals(expected, iterated);
    }

    @Test
    void keysThatDifferOnlyInTheirHighBits() {
        // without mixing the key bits, all these keys would start probing at the same slot
        final IntObjectHashMap<Integer> map = new IntObjectHashMap<>();
        final int count = 2_000;
        for (int i = 0; i < count; i++) {
            final int key = i << 20;
            map.getIfAbsentPut(key, () -> key);
        }
        assertEquals(count, map.size());
        for (int i = 0; i < count; i++) {
            assertEquals(i << 20, map.get(i << 20));
        }
        assertNull(map.get(count << 20));
    }

    @Test
    void denseKeysAcrossGrowth() {
        // consecutive keys, like the bucket indexes of a flush that touches most buckets
        final IntObjectHashMap<Integer> map = new IntObjectHashMap<>(1);
        final int count = 100_000;
        for (int key = 0; key < count; key++) {
            final int value = key;
            assertEquals(value, map.getIfAbsentPut(key, () -> value));
        }
        assertEquals(count, map.size());
        for (int key = 0; key < count; key++) {
            assertEquals(key, map.get(key));
        }
        assertNull(map.get(count));
        assertNull(map.get(-1));
    }

    @Test
    void zeroKeyIsCountedAndIterated() {
        final IntObjectHashMap<String> map = new IntObjectHashMap<>();
        map.getIfAbsentPut(0, () -> "zero");
        map.getIfAbsentPut(5, () -> "five");
        assertEquals(2, map.size());
        final Map<Integer, String> iterated = new HashMap<>();
        map.forEach(iterated::put);
        assertEquals(Map.of(0, "zero", 5, "five"), iterated);
        assertThrows(NullPointerException.class, () -> new IntObjectHashMap<String>().getIfAbsentPut(0, () -> null));
    }

    @Test
    void rejectsInvalidArguments() {
        assertThrows(IllegalArgumentException.class, () -> new IntObjectHashMap<>(-1));
        assertThrows(IllegalArgumentException.class, () -> new IntObjectHashMap<>(IntObjectHashMap.MAX_ENTRIES + 1));
        assertThrows(IllegalArgumentException.class, () -> new IntObjectHashMap<>(Integer.MAX_VALUE));
        final IntObjectHashMap<String> map = new IntObjectHashMap<>();
        assertThrows(NullPointerException.class, () -> map.getIfAbsentPut(1, () -> null));
        assertEquals(0, map.size());
        assertThrows(NullPointerException.class, () -> map.forEach(null));
    }
}
