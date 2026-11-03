// SPDX-License-Identifier: Apache-2.0
package com.swirlds.metrics.impl;

import static com.swirlds.metrics.api.Metric.ValueType.VALUE;

import com.swirlds.base.utility.ToStringBuilder;
import com.swirlds.metrics.api.LongAccumulator;
import com.swirlds.metrics.api.snapshot.Snapshot.SnapshotEntry;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongBinaryOperator;
import java.util.function.LongSupplier;

/**
 * Platform-implementation of {@link LongAccumulator}
 */
public class DefaultLongAccumulator extends AbstractMetric implements LongAccumulator {

    private final AtomicLong container;
    private final LongBinaryOperator accumulator;
    private final LongSupplier initializer;

    /**
     * Used instead of {@link #container} when the accumulator is {@link LongAccumulator#SUM} and the value starts
     * from zero, which is the case for the counters that are updated on every transaction. A {@link LongAdder}
     * spreads the updates of different threads over several cells, where every update of the single
     * {@code AtomicLong} is a compare-and-set that threads keep retrying against each other. Null otherwise.
     */
    private final LongAdder adder;

    public DefaultLongAccumulator(@NonNull final Config config) {
        super(config);
        final long initialValue = config.getInitialValue();
        final LongSupplier configInitializer = config.getInitializer();

        this.accumulator = config.getAccumulator();
        this.initializer = configInitializer != null ? configInitializer : () -> initialValue;
        if (accumulator == SUM && configInitializer == null && initialValue == 0L) {
            this.adder = new LongAdder();
            this.container = null;
        } else {
            this.adder = null;
            this.container = new AtomicLong(this.initializer.getAsLong());
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public long getInitialValue() {
        return initializer.getAsLong();
    }

    /**
     * {@inheritDoc}
     */
    @NonNull
    @Override
    public List<SnapshotEntry> takeSnapshot() {
        // sumThenReset() swaps every cell out atomically, so an update that races with it is counted in this
        // snapshot or in the next one, never lost
        final long value = adder != null ? adder.sumThenReset() : container.getAndSet(initializer.getAsLong());
        return List.of(new SnapshotEntry(VALUE, value));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public long get() {
        return adder != null ? adder.sum() : container.get();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void update(final long other) {
        if (adder != null) {
            adder.add(other);
        } else {
            container.accumulateAndGet(other, accumulator);
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void reset() {
        if (adder != null) {
            adder.reset();
        } else {
            container.set(initializer.getAsLong());
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public String toString() {
        return new ToStringBuilder(this)
                .appendSuper(super.toString())
                .append("value", get())
                .toString();
    }
}
