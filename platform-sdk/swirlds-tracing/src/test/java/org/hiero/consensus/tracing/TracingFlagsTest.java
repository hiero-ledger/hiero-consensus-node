// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.tracing;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class TracingFlagsTest {

    @Test
    void parsesTrueCaseInsensitively() {
        assertTrue(TracingFlags.parseEnabled("true"));
        assertTrue(TracingFlags.parseEnabled("TRUE"));
        assertTrue(TracingFlags.parseEnabled("True"));
    }

    @Test
    void anythingElseIsFalse() {
        assertFalse(TracingFlags.parseEnabled("false"));
        assertFalse(TracingFlags.parseEnabled(null));
        assertFalse(TracingFlags.parseEnabled(""));
        assertFalse(TracingFlags.parseEnabled("not-a-boolean"));
    }
}
