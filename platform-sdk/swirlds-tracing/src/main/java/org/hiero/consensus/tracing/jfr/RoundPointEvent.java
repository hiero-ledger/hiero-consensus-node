// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.tracing.jfr;

import jdk.jfr.Description;
import jdk.jfr.Label;
import jdk.jfr.Name;

/** A round journey point. */
@Name(RoundPointEvent.NAME)
@Label("Round Trace Point")
@Description("A round journey point")
final class RoundPointEvent extends TracePointEvent {
    static final String NAME = "org.hiero.consensus.tracing.RoundPoint";
}
