// SPDX-License-Identifier: Apache-2.0
package com.swirlds.metrics.impl.test;

import static com.swirlds.metrics.api.Metric.ValueType.VALUE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.swirlds.metrics.api.IntegerGauge;
import com.swirlds.metrics.api.LongAccumulator;
import com.swirlds.metrics.api.Metric;
import com.swirlds.metrics.api.snapshot.Snapshot.SnapshotEntry;
import com.swirlds.metrics.impl.DefaultIntegerGauge;
import com.swirlds.metrics.impl.DefaultLongAccumulator;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class DefaultLongAccumulatorTest {

    private static final String CATEGORY = "CaTeGoRy";
    private static final String NAME = "NaMe";
    private static final String DESCRIPTION = "DeScRiPtIoN";
    private static final String UNIT = "UnIt";
    private static final String FORMAT = "FoRmAt";

    @Test
    @DisplayName("Constructor should store values")
    void testConstructor() {
        // given
        final LongAccumulator.Config config = new LongAccumulator.Config(CATEGORY, NAME)
                .withDescription(DESCRIPTION)
                .withUnit(UNIT)
                .withFormat(FORMAT)
                .withInitialValue(42L);
        final LongAccumulator accumulator = new DefaultLongAccumulator(config);

        assertEquals(CATEGORY, accumulator.getCategory(), "The category was not set correctly in the constructor");
        assertEquals(NAME, accumulator.getName(), "The name was not set correctly in the constructor");
        assertEquals(
                DESCRIPTION, accumulator.getDescription(), "The description was not set correctly in the constructor");
        assertEquals(UNIT, accumulator.getUnit(), "The unit was not set correctly in the constructor");
        assertEquals(FORMAT, accumulator.getFormat(), "The format was not set correctly in the constructor");
        assertEquals(42L, accumulator.getInitialValue(), "The initial value was not initialized correctly");
        assertEquals(42L, accumulator.get(), "The value was not initialized correctly");
        assertEquals(42L, accumulator.get(VALUE), "The value was not initialized correctly");
        assertThat(accumulator.getValueTypes()).containsExactly(VALUE);
    }

    @Test
    @DisplayName("Test of get() and update()-operation")
    void testGetAndUpdate() {
        // given
        final LongAccumulator.Config config = new LongAccumulator.Config(CATEGORY, NAME)
                .withAccumulator((op1, op2) -> op1 - op2)
                .withInitialValue(2L);
        final LongAccumulator accumulator = new DefaultLongAccumulator(config);

        // when
        accumulator.update(5L);

        // then
        assertEquals(-3L, accumulator.get(), "Value should be -3");
        assertEquals(-3L, accumulator.get(VALUE), "Value should be -3");

        // when
        accumulator.update(3L);

        // then
        assertEquals(-6L, accumulator.get(), "Value should be -6");
        assertEquals(-6L, accumulator.get(VALUE), "Value should be -6");
    }

    @Test
    void testPositiveOverflow() {
        // given
        final LongAccumulator.Config config = new LongAccumulator.Config(CATEGORY, NAME)
                .withAccumulator(Long::sum)
                .withInitialValue(Long.MAX_VALUE);
        final LongAccumulator accumulator = new DefaultLongAccumulator(config);

        // when
        accumulator.update(1L);

        // then
        final long expected = Long.MAX_VALUE + 1L;
        assertEquals(expected, accumulator.get(), "Value should be the same as if a regular long overflows");
    }

    @Test
    void testNegativeOverflow() {
        // given
        final LongAccumulator.Config config = new LongAccumulator.Config(CATEGORY, NAME)
                .withAccumulator(Long::sum)
                .withInitialValue(Long.MIN_VALUE);
        final LongAccumulator accumulator = new DefaultLongAccumulator(config);

        // when
        accumulator.update(-1L);

        // then
        final long expected = Long.MIN_VALUE - 1L;
        assertEquals(expected, accumulator.get(), "Value should be the same as if a regular long overflows");
    }

    @Test
    void testSnapshot() {
        // given
        final LongAccumulator.Config config = new LongAccumulator.Config(CATEGORY, NAME).withInitialValue(2L);
        final DefaultLongAccumulator accumulator = new DefaultLongAccumulator(config);
        accumulator.update(5L);

        // when
        final List<SnapshotEntry> snapshot = accumulator.takeSnapshot();

        // then
        assertEquals(2L, accumulator.get(), "Value should be 2");
        assertEquals(2L, accumulator.get(VALUE), "Value should be 2");
        assertThat(snapshot).containsExactly(new SnapshotEntry(VALUE, 5L));
    }

    @Test
    void testInvalidGets() {
        // given
        final LongAccumulator.Config config = new LongAccumulator.Config(CATEGORY, NAME);
        final LongAccumulator accumulator = new DefaultLongAccumulator(config);

        // then
        assertThrows(
                NullPointerException.class, () -> accumulator.get(null), "Calling get() with null should throw an IAE");
        assertThrows(
                IllegalArgumentException.class,
                () -> accumulator.get(Metric.ValueType.MIN),
                "Calling get() with an unsupported MetricType should throw an IAE");
        assertThrows(
                IllegalArgumentException.class,
                () -> accumulator.get(Metric.ValueType.MAX),
                "Calling get() with an unsupported MetricType should throw an IAE");
        assertThrows(
                IllegalArgumentException.class,
                () -> accumulator.get(Metric.ValueType.STD_DEV),
                "Calling get() with an unsupported MetricType should throw an IAE");
    }

    @Test
    void testReset() {
        // given
        final LongAccumulator.Config config = new LongAccumulator.Config(CATEGORY, NAME);
        final LongAccumulator accumulator = new DefaultLongAccumulator(config);

        // then
        assertThatCode(accumulator::reset).doesNotThrowAnyException();
    }

    @Test
    void testEquals() {
        // given
        final LongAccumulator.Config config = new LongAccumulator.Config(CATEGORY, NAME);
        final LongAccumulator accumulator1 = new DefaultLongAccumulator(config);
        final LongAccumulator accumulator2 = new DefaultLongAccumulator(config);
        accumulator2.update(42L);

        // then
        assertThat(accumulator1)
                .isEqualTo(accumulator2)
                .hasSameHashCodeAs(accumulator2)
                .isNotEqualTo(new DefaultLongAccumulator(new LongAccumulator.Config("Other", NAME)))
                .isNotEqualTo(new DefaultLongAccumulator(new LongAccumulator.Config(CATEGORY, "Other")))
                .isNotEqualTo(new DefaultIntegerGauge(new IntegerGauge.Config(CATEGORY, NAME)));
    }

    @Test
    void testToString() {
        // given
        final LongAccumulator.Config config = new LongAccumulator.Config(CATEGORY, NAME)
                .withDescription(DESCRIPTION)
                .withUnit(UNIT)
                .withFormat(FORMAT)
                .withInitialValue(42L);
        final LongAccumulator accumulator = new DefaultLongAccumulator(config);

        // then
        assertThat(accumulator.toString())
                .contains(CATEGORY, NAME, DESCRIPTION, UNIT, FORMAT, Metric.DataType.INT.toString(), "42");
    }

    @Test
    void testResetValue() {
        // given
        final LongAccumulator.Config config = new LongAccumulator.Config(CATEGORY, NAME);
        final LongAccumulator accumulator = new DefaultLongAccumulator(config);

        // when
        accumulator.update(42L);
        accumulator.reset();

        // then
        assertEquals(0L, accumulator.get(), "Value should be 0");
    }

    @Test
    @DisplayName("A SUM accumulator adds up updates from many threads without losing any, across snapshots")
    void testSumAccumulatorUnderContention() throws Exception {
        final DefaultLongAccumulator accumulator = new DefaultLongAccumulator(
                new LongAccumulator.Config(CATEGORY, NAME).withInitialValue(0).withAccumulator(LongAccumulator.SUM));
        final int threads = 8;
        final int updatesPerThread = 50_000;
        final java.util.concurrent.atomic.AtomicLong snapshotted = new java.util.concurrent.atomic.AtomicLong();
        final java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean();

        // A thread that keeps taking snapshots (which reset the value) while the others update
        final Thread snapshotter = new Thread(() -> {
            while (!done.get()) {
                snapshotted.addAndGet(
                        accumulator.takeSnapshot().get(0).value() instanceof Number n ? n.longValue() : 0);
            }
        });
        snapshotter.start();
        final var pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        try {
            final var futures = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (int t = 0; t < threads; t++) {
                futures.add(pool.submit(() -> {
                    for (int i = 0; i < updatesPerThread; i++) {
                        accumulator.update(1);
                    }
                }));
            }
            for (final var future : futures) {
                future.get();
            }
        } finally {
            pool.shutdown();
        }
        done.set(true);
        snapshotter.join();

        // Whatever the snapshots saw plus what is left is everything that was added: nothing lost, nothing counted
        // twice
        assertEquals((long) threads * updatesPerThread, snapshotted.get() + accumulator.get());
    }

    @Test
    @DisplayName("A SUM accumulator gets, resets and snapshots like any other")
    void testSumAccumulatorBasics() {
        final DefaultLongAccumulator accumulator = new DefaultLongAccumulator(
                new LongAccumulator.Config(CATEGORY, NAME).withInitialValue(0).withAccumulator(LongAccumulator.SUM));
        assertEquals(0L, accumulator.get());
        accumulator.update(5);
        accumulator.update(7);
        assertEquals(12L, accumulator.get());
        assertEquals(12L, accumulator.get(VALUE));

        final List<SnapshotEntry> snapshot = accumulator.takeSnapshot();
        assertThat(snapshot).hasSize(1);
        assertEquals(12L, snapshot.get(0).value());
        assertEquals(0L, accumulator.get(), "A snapshot resets the value");

        accumulator.update(3);
        accumulator.reset();
        assertEquals(0L, accumulator.get(), "reset() goes back to the initial value");
    }

    @Test
    @DisplayName("SUM with a non-zero initial value still starts from, and resets to, that value")
    void testSumAccumulatorWithInitialValue() {
        final DefaultLongAccumulator accumulator = new DefaultLongAccumulator(
                new LongAccumulator.Config(CATEGORY, NAME).withInitialValue(10).withAccumulator(LongAccumulator.SUM));
        assertEquals(10L, accumulator.get());
        accumulator.update(5);
        assertEquals(15L, accumulator.get());
        assertEquals(15L, accumulator.takeSnapshot().get(0).value());
        assertEquals(10L, accumulator.get());
    }

    @Test
    @DisplayName("Other accumulator functions are unaffected")
    void testNonSumAccumulatorUnchanged() {
        final DefaultLongAccumulator max = new DefaultLongAccumulator(
                new LongAccumulator.Config(CATEGORY, NAME).withInitialValue(0).withAccumulator(Long::max));
        max.update(4);
        max.update(9);
        max.update(2);
        assertEquals(9L, max.get());
        assertEquals(9L, max.takeSnapshot().get(0).value());
        assertEquals(0L, max.get());

        // A sum written out by hand is not the shared SUM instance, and is handled as any other function
        final LongAccumulator ownSum = new DefaultLongAccumulator(
                new LongAccumulator.Config(CATEGORY, NAME).withInitialValue(0).withAccumulator((a, b) -> a + b));
        ownSum.update(2);
        ownSum.update(3);
        assertEquals(5L, ownSum.get());
    }
}
