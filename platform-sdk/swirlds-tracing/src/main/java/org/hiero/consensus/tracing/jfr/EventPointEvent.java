// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.tracing.jfr;

import jdk.jfr.Description;
import jdk.jfr.Label;
import jdk.jfr.Name;

/** An event journey point. */
@Name(EventPointEvent.NAME)
@Label("Event Trace Point")
@Description("An event journey point")
final class EventPointEvent extends TracePointEvent {
    static final String NAME = "org.hiero.consensus.tracing.EventPoint";
}
