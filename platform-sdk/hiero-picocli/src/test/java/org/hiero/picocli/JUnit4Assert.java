// SPDX-License-Identifier: Apache-2.0
package org.hiero.picocli;

import org.junit.jupiter.api.Assertions;

/**
 * JUnit 4 style assertions (message as the first argument) delegating to JUnit 5. Lets the tests copied from
 * upstream picocli keep their original assertion calls unchanged.
 */
final class JUnit4Assert {
    private JUnit4Assert() {}

    static void assertEquals(final Object expected, final Object actual) {
        Assertions.assertEquals(expected, actual);
    }

    static void assertEquals(final String message, final Object expected, final Object actual) {
        Assertions.assertEquals(expected, actual, message);
    }

    static void assertEquals(final long expected, final long actual) {
        Assertions.assertEquals(expected, actual);
    }

    static void assertEquals(final String message, final long expected, final long actual) {
        Assertions.assertEquals(expected, actual, message);
    }

    static void assertEquals(final double expected, final double actual, final double delta) {
        Assertions.assertEquals(expected, actual, delta);
    }

    static void assertEquals(final String message, final double expected, final double actual, final double delta) {
        Assertions.assertEquals(expected, actual, delta, message);
    }

    static void assertArrayEquals(final Object[] expected, final Object[] actual) {
        Assertions.assertArrayEquals(expected, actual);
    }

    static void assertArrayEquals(final String message, final Object[] expected, final Object[] actual) {
        Assertions.assertArrayEquals(expected, actual, message);
    }

    static void assertTrue(final boolean condition) {
        Assertions.assertTrue(condition);
    }

    static void assertTrue(final String message, final boolean condition) {
        Assertions.assertTrue(condition, message);
    }

    static void assertFalse(final boolean condition) {
        Assertions.assertFalse(condition);
    }

    static void assertFalse(final String message, final boolean condition) {
        Assertions.assertFalse(condition, message);
    }

    static void assertNull(final Object actual) {
        Assertions.assertNull(actual);
    }

    static void assertNull(final String message, final Object actual) {
        Assertions.assertNull(actual, message);
    }

    static void assertNotNull(final Object actual) {
        Assertions.assertNotNull(actual);
    }

    static void assertNotNull(final String message, final Object actual) {
        Assertions.assertNotNull(actual, message);
    }

    static void assertSame(final Object expected, final Object actual) {
        Assertions.assertSame(expected, actual);
    }

    static void assertSame(final String message, final Object expected, final Object actual) {
        Assertions.assertSame(expected, actual, message);
    }

    static void fail() {
        Assertions.fail();
    }

    static void fail(final String message) {
        Assertions.fail(message);
    }
}
