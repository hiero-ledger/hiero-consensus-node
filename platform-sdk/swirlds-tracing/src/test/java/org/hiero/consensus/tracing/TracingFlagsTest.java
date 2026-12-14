// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.tracing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.hiero.consensus.tracing.TracingFlags.Mode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class TracingFlagsTest {

    @Test
    void unsetOrBlankIsOff() {
        assertEquals(Mode.OFF, TracingFlags.parseMode(null));
        assertEquals(Mode.OFF, TracingFlags.parseMode(""));
        assertEquals(Mode.OFF, TracingFlags.parseMode("   "));
    }

    @Test
    void parsesEachModeCaseInsensitively() {
        assertEquals(Mode.OFF, TracingFlags.parseMode("OFF"));
        assertEquals(Mode.OFF, TracingFlags.parseMode("off"));
        assertEquals(Mode.BINARY, TracingFlags.parseMode("BINARY"));
        assertEquals(Mode.BINARY, TracingFlags.parseMode("binary"));
        assertEquals(Mode.BINARY, TracingFlags.parseMode("Binary"));
        assertEquals(Mode.JFR, TracingFlags.parseMode("JFR"));
        assertEquals(Mode.JFR, TracingFlags.parseMode("jfr"));
        assertEquals(Mode.JFR, TracingFlags.parseMode("Jfr"));
    }

    @Test
    void surroundingWhitespaceIsIgnored() {
        assertEquals(Mode.JFR, TracingFlags.parseMode(" jfr "));
    }

    @ParameterizedTest
    @ValueSource(strings = {"true", "false", "on", "BINAY", "both", "binary,jfr"})
    void anythingElseIsRejected(final String value) {
        final IllegalArgumentException e =
                assertThrows(IllegalArgumentException.class, () -> TracingFlags.parseMode(value));
        assertTrue(e.getMessage().contains(Tracer.MODE_PROPERTY), "message names the property");
        assertTrue(e.getMessage().contains(value), "message shows the bad value");
    }
}
