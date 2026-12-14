// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.tracing;

import java.util.Locale;

/** Pure string parsing, kept separate from {@link Tracer} so it's testable without touching a static final field. */
final class TracingFlags {

    /** Where trace points go, selected by the {@value Tracer#MODE_PROPERTY} system property. */
    enum Mode {
        /** Tracing disabled: every {@link Tracer} call is a no-op. */
        OFF,
        /** Fixed-size binary records, written by {@link TraceWriter} on its own thread from a {@link TraceRingBuffer}. */
        BINARY,
        /** Custom JFR events, committed directly on the thread that emits the trace point. */
        JFR
    }

    private TracingFlags() {}

    /**
     * Parses the {@value Tracer#MODE_PROPERTY} system property value, case-insensitively. An unset or blank value is
     * {@link Mode#OFF}.
     *
     * @throws IllegalArgumentException if the value is not one of the {@link Mode} names, so that a typo fails at
     *     startup instead of silently producing no trace
     */
    static Mode parseMode(final String propertyValue) {
        if (propertyValue == null || propertyValue.isBlank()) {
            return Mode.OFF;
        }
        try {
            return Mode.valueOf(propertyValue.strip().toUpperCase(Locale.ROOT));
        } catch (final IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "Invalid value for system property " + Tracer.MODE_PROPERTY + ": '" + propertyValue
                            + "', expected one of OFF, BINARY, JFR (case-insensitive)",
                    e);
        }
    }
}
