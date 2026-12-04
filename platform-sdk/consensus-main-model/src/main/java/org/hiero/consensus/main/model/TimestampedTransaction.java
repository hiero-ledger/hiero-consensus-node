// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.main.model;

import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.time.Instant;
import java.util.Objects;

/**
 * A transaction along with the timestamp when it was received.
 *
 * @param transaction the transaction data
 * @param receivedTime the time when this transaction was received
 * @param priority whether this transaction was submitted with priority, which puts it into an event ahead of all
 *                 waiting transactions without priority
 * @param traceId an opaque latency-tracer ID for this transaction, or {@code 0} if untracked (e.g.
 * system transactions, test harnesses) — see {@code org.hiero.consensus.tracing.TraceIds}
 */
public record TimestampedTransaction(
        @NonNull Bytes transaction, @NonNull Instant receivedTime, boolean priority, long traceId) {

    /**
     * Constructor that validates inputs.
     *
     * @param transaction the transaction data
     * @param receivedTime the time when this transaction was received
     * @param priority whether this transaction was submitted with priority
     * @param traceId an opaque latency-tracer ID for this transaction, or {@code 0} if untracked
     */
    public TimestampedTransaction {
        Objects.requireNonNull(transaction, "transaction must not be null");
        Objects.requireNonNull(receivedTime, "receivedTime must not be null");
    }

    /**
     * Constructor for an untracked transaction (trace ID {@code 0}).
     *
     * @param transaction the transaction data
     * @param receivedTime the time when this transaction was received
     * @param priority whether this transaction was submitted with priority
     */
    public TimestampedTransaction(
            @NonNull final Bytes transaction, @NonNull final Instant receivedTime, final boolean priority) {
        this(transaction, receivedTime, priority, 0L);
    }

    /**
     * Constructor that defaults priority to false.
     *
     * @param transaction the transaction data
     * @param receivedTime the time when this transaction was received
     * @param traceId an opaque latency-tracer ID for this transaction, or {@code 0} if untracked
     */
    public TimestampedTransaction(
            @NonNull final Bytes transaction, @NonNull final Instant receivedTime, final long traceId) {
        this(transaction, receivedTime, false, traceId);
    }

    /**
     * Constructor that defaults priority to false, for an untracked transaction (trace ID {@code 0}).
     *
     * @param transaction the transaction data
     * @param receivedTime the time when this transaction was received
     */
    public TimestampedTransaction(@NonNull final Bytes transaction, @NonNull final Instant receivedTime) {
        this(transaction, receivedTime, false, 0L);
    }
}
