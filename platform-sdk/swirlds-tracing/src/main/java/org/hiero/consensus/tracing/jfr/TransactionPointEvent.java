// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.tracing.jfr;

import jdk.jfr.Description;
import jdk.jfr.Label;
import jdk.jfr.Name;

/** A transaction journey point. */
@Name(TransactionPointEvent.NAME)
@Label("Transaction Trace Point")
@Description("A transaction journey point")
final class TransactionPointEvent extends TracePointEvent {
    static final String NAME = "org.hiero.consensus.tracing.TransactionPoint";
}
