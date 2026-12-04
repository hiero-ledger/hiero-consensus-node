// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.tracing;

/** Pure string-to-boolean parsing, kept separate from {@link Tracer} so it's testable without touching a static final field. */
final class TracingFlags {

    private TracingFlags() {}

    static boolean parseEnabled(final String propertyValue) {
        return Boolean.parseBoolean(propertyValue);
    }
}
