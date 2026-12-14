// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.tracing.jfr;

import jdk.jfr.Category;
import jdk.jfr.Description;
import jdk.jfr.Event;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.Period;
import jdk.jfr.StackTrace;

/**
 * One entry of the point code-to-name dictionary. A full set, one event per registered
 * {@link org.hiero.consensus.tracing.Point} (built-in and application-defined), is written at the end of every chunk,
 * so each recording explains its own point codes.
 */
@Name(PointNameEvent.NAME)
@Label("Trace Point Name")
@Description("Maps a trace point code to its name and kind")
@Category({"Hiero", "Consensus Tracing"})
@Period("endChunk")
@StackTrace(false)
final class PointNameEvent extends Event {
    static final String NAME = "org.hiero.consensus.tracing.PointName";

    @Label("Point")
    byte point;

    @Label("Name")
    String name;

    @Label("Kind")
    String kind;
}
