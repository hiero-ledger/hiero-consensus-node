// SPDX-License-Identifier: Apache-2.0
package org.hiero.base.utility;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;

import org.junit.jupiter.api.Test;

class ArrayUtilsTest {

    @Test
    void concatBytes() {
        final byte[] first = {1, 2};
        final byte[] second = {3};
        assertArrayEquals(new byte[] {1, 2, 3}, ArrayUtils.concat(first, second));
        assertArrayEquals(new byte[] {3}, ArrayUtils.concat(new byte[0], second));
        assertNotSame(first, ArrayUtils.concat(first, new byte[0]));
    }

    @Test
    void concatObjectsKeepsComponentType() {
        final CharSequence[] first = new String[] {"a"};
        final CharSequence[] result = ArrayUtils.concat(first, new CharSequence[] {"b", "c"});
        assertArrayEquals(new String[] {"a", "b", "c"}, result);
        assertEquals(String[].class, result.getClass());
    }

    @Test
    void appendElement() {
        final String[] original = {"a", "b"};
        final String[] result = ArrayUtils.append(original, "c");
        assertArrayEquals(new String[] {"a", "b", "c"}, result);
        assertArrayEquals(new String[] {"a", "b"}, original);
        assertArrayEquals(new String[] {null}, ArrayUtils.append(new String[0], null));
    }
}
