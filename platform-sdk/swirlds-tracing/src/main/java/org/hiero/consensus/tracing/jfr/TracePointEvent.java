// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.tracing.jfr;

import jdk.jfr.Category;
import jdk.jfr.Description;
import jdk.jfr.Event;
import jdk.jfr.Label;
import jdk.jfr.StackTrace;

/**
 * Fields shared by the trace point events. Being abstract, this class is not itself an event type; each
 * {@link org.hiero.consensus.tracing.Point.Kind} has a concrete subclass so a JFR viewer can filter by kind.
 *
 * <p>The fields mirror the binary record written by {@link org.hiero.consensus.tracing.TraceWriter}, except
 * {@code threadId}: JFR records the committing thread (with its name) for every event on its own.
 */
@Category({"Hiero", "Consensus Tracing"})
@StackTrace(false)
abstract class TracePointEvent extends Event {

    @Label("Self ID")
    @Description("Trace ID of the transaction, event or round, or the new state's ordinal for system points")
    long selfId;

    @Label("Parent ID")
    @Description("Trace ID of the containing entity, a count for some points, or 0")
    long parentId;

    @Label("Point")
    @Description("Point code; see the Trace Point Name events for the code-to-name mapping")
    byte point;

    @Label("Epoch Nanos")
    @Description("Epoch nanoseconds from the tracer clock, comparable across nodes")
    long epochNanos;
}
