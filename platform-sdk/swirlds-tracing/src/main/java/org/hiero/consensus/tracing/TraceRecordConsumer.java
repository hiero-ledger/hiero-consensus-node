// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.tracing;

/** Receives one drained trace record at a time. Implementations must not block. */
@FunctionalInterface
public interface TraceRecordConsumer {
    void accept(long selfId, long parentId, byte point, long timestampNanos, long threadId);
}
