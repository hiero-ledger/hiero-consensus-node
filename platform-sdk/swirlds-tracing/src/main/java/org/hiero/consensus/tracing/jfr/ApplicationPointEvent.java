// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.tracing.jfr;

import jdk.jfr.Description;
import jdk.jfr.Label;
import jdk.jfr.Name;

/** An application-defined point; see the Trace Point Name events for its name. */
@Name(ApplicationPointEvent.NAME)
@Label("Application Trace Point")
@Description("An application-defined trace point; selfId and parentId are defined by the application")
final class ApplicationPointEvent extends TracePointEvent {
    static final String NAME = "org.hiero.consensus.tracing.ApplicationPoint";
}
