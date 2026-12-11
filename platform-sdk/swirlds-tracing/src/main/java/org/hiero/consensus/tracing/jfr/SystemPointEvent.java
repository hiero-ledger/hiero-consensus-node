// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.tracing.jfr;

import jdk.jfr.Description;
import jdk.jfr.Label;
import jdk.jfr.Name;

/** A change of a process-wide state machine; selfId is the new state's ordinal. */
@Name(SystemPointEvent.NAME)
@Label("System Trace Point")
@Description("A change of a process-wide state machine; selfId is the new state's ordinal")
final class SystemPointEvent extends TracePointEvent {
    static final String NAME = "org.hiero.consensus.tracing.SystemPoint";
}
