// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.benchmark.tools.histogram;

import com.sun.management.ThreadMXBean;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.lang.management.ManagementFactory;

/**
 * Collects the latencies and the allocation of the invocations of a pipeline benchmark during one JMH iteration.
 * {@link LatencyProfiler} turns them into the benchmark's latency results, as it does with the measurements of a
 * {@link LatencyHistogramRecorder}.
 *
 * <h2>What it is for</h2>
 *
 * <p>A pipeline hands its inputs on between threads: a value enters on one thread and leaves on another, thus it is not
 * possible to measure the latency on a single thread. A timer such as
 * {@link org.hiero.consensus.benchmark.tools.pipeline.PipelineTimer PipelineTimer} replays inputs into the pipeline
 * once per invocation, computes each latency from the time its input was due and the time the value arrived, and
 * records it here. The pipeline allocates on its own threads, so the recorder counts the bytes that all threads of the
 * JVM allocate during the measured part of the invocation.
 *
 * <h2>One measurement</h2>
 *
 * <pre>
 * startMeasurement()              reads the allocated bytes of all threads and the number of garbage collections
 * replay the measured inputs and drain the pipeline
 * record(latency)                 once for every value that arrived
 * stopMeasurement()               reads the allocated bytes of all threads and the number of garbage collections again
 * processUnsaturatedMeasurement() if the pipeline kept up
 * discardSaturatedMeasurement()   if it did not
 * </pre>
 *
 * <p>Every stopped measurement ends with {@code processUnsaturatedMeasurement()} or
 * {@code discardSaturatedMeasurement()}. Stopping and the decision are separate calls, because the check whether the
 * pipeline kept up allocates, and that allocation must not count. The decision also clears the latencies for the next
 * measurement, so that {@code startMeasurement()} does no work that would delay the first measured input.
 *
 * <p>A discarded measurement's latencies and allocation are dropped, and the profiler counts its invocation as
 * discarded; JMH still includes the invocation in its primary score. A discard is not an error: the next invocation
 * takes the discarded one's place.
 *
 * <ul>
 *   <li>{@link #processUnsaturatedMeasurement()} discards a measurement during which a garbage collection ran, as
 *       {@link LatencyHistogramRecorder} does: the collection pauses every thread of the pipeline, and the pause would
 *       disturb the latencies of one invocation at random. The allocation per value stands in for the cost of garbage
 *       collection.</li>
 *   <li>{@link #discardSaturatedMeasurement()} discards a measurement in which the pipeline did not keep up, whose
 *       latencies grew with the length of the measured part. The two discards are counted independently: a
 *       measurement with a collection in which the pipeline also did not keep up counts in both.</li>
 * </ul>
 *
 * <h2>Using it</h2>
 *
 * <p>Obtain the recorder with {@link LatencyProfiler#pipelineRecorder()} in a setup method that runs at least once per
 * iteration ({@code Level.Iteration} or {@code Level.Invocation}). Every iteration gets a new recorder. Run one
 * measurement per invocation. The allocated bytes and the collections are counted for the whole JVM, so the
 * measurements must not overlap: an iteration has one pipeline recorder, for a benchmark that runs on one thread, and
 * its methods throw when they are called out of order.
 */
public final class PipelineRecorder {

    /** The MXBean that measures the bytes allocated by all threads. */
    private static final ThreadMXBean THREAD_MX_BEAN = (ThreadMXBean) ManagementFactory.getThreadMXBean();

    /** Where the latest measurement stands. */
    private enum State {
        /** No measurement has started, or the latest measurement was kept or discarded. */
        IDLE,
        /** A measurement has started and not stopped. */
        RUNNING,
        /** The latest measurement has stopped and is neither kept nor discarded yet. */
        STOPPED
    }

    /** The latencies of the kept measurements. */
    private final LatencyHistogram histogram = HistogramLayout.newHistogram();

    /** The latencies of the latest measurement. */
    private final LatencyHistogram measurementHistogram = HistogramLayout.newHistogram();

    /** Where the latest measurement stands. */
    private State state = State.IDLE;

    /** The total bytes allocated during the kept measurements. */
    private long allocatedBytes;

    /** The bytes allocated by all threads at the start of the latest measurement. */
    private long allocatedBytesAtStart;

    /** The bytes allocated by all threads during the latest measurement, once it has stopped. */
    private long measurementAllocatedBytes;

    /** The number of garbage collections in the JVM at the start of the latest measurement. */
    private long gcCountAtStart;

    /** Whether a garbage collection ran during the latest measurement, once it has stopped. */
    private boolean gcDuringMeasurement;

    /** The number of invocations whose measurement was discarded because a garbage collection ran during it. */
    private long gcDiscardedInvocations;

    /** The number of invocations whose measurement was discarded because the pipeline did not keep up. */
    private long saturationDiscardedInvocations;

    PipelineRecorder() {}

    /**
     * Starts a measurement: counts the bytes all threads allocate and watches for garbage collections from now on. Call
     * it right before the first measured input.
     *
     * @throws IllegalStateException if a measurement is running, or if the latest measurement was neither kept nor
     * discarded
     */
    public void startMeasurement() {
        if (state == State.RUNNING) {
            throw new IllegalStateException("A measurement is running; stop it with stopMeasurement() first");
        }
        if (state == State.STOPPED) {
            throw new IllegalStateException("The latest measurement was neither kept nor discarded; call"
                    + " processUnsaturatedMeasurement() or discardSaturatedMeasurement()");
        }
        state = State.RUNNING;
        gcCountAtStart = GarbageCollections.count();
        // last, so that the work above is not counted
        allocatedBytesAtStart = THREAD_MX_BEAN.getTotalThreadAllocatedBytes();
    }

    /**
     * Records the latency of one value of the running measurement.
     *
     * @param latencyNanos the latency in nanoseconds
     * @throws IllegalStateException if no measurement is running
     * @throws IllegalArgumentException if the latency is negative
     */
    public void record(final long latencyNanos) {
        if (state != State.RUNNING) {
            throw new IllegalStateException("No measurement is running; start one with startMeasurement()");
        }
        measurementHistogram.record(latencyNanos);
    }

    /**
     * Stops the running measurement: stops counting the allocation and watching for garbage collections. Call it right
     * after the drain and the latencies, before work that allocates, and then {@link #processUnsaturatedMeasurement()} or
     * {@link #discardSaturatedMeasurement()}.
     *
     * @throws IllegalStateException if no measurement is running
     */
    public void stopMeasurement() {
        if (state != State.RUNNING) {
            throw new IllegalStateException("No measurement is running; start one with startMeasurement()");
        }
        measurementAllocatedBytes = THREAD_MX_BEAN.getTotalThreadAllocatedBytes() - allocatedBytesAtStart;
        gcDuringMeasurement = GarbageCollections.count() != gcCountAtStart;
        state = State.STOPPED;
    }

    /**
     * Keeps the stopped measurement, because the pipeline kept up: adds its latencies and allocation to the kept
     * measurements. A measurement during which a garbage collection ran is discarded instead.
     *
     * @throws IllegalStateException if no stopped measurement waits to be kept or discarded
     */
    public void processUnsaturatedMeasurement() {
        if (state != State.STOPPED) {
            throw new IllegalStateException("No stopped measurement to keep; stop one with stopMeasurement()");
        }
        if (gcDuringMeasurement) {
            gcDiscardedInvocations++;
        } else {
            histogram.add(measurementHistogram);
            allocatedBytes += measurementAllocatedBytes;
        }
        measurementHistogram.reset();
        state = State.IDLE;
    }

    /**
     * Discards the stopped measurement, because the pipeline did not keep up. A measurement during which a garbage
     * collection also ran counts as discarded for both reasons.
     *
     * @throws IllegalStateException if no stopped measurement waits to be kept or discarded
     */
    public void discardSaturatedMeasurement() {
        if (state != State.STOPPED) {
            throw new IllegalStateException("No stopped measurement to discard; stop one with stopMeasurement()");
        }
        saturationDiscardedInvocations++;
        if (gcDuringMeasurement) {
            gcDiscardedInvocations++;
        }
        measurementHistogram.reset();
        state = State.IDLE;
    }

    /**
     * Returns the histogram of the kept measurements. The caller may read it, but must not modify it.
     *
     * @return the histogram of the kept measurements
     */
    @NonNull
    LatencyHistogram histogram() {
        return histogram;
    }

    /**
     * Returns the total bytes allocated during the kept measurements.
     *
     * @return the total bytes allocated during the kept measurements
     */
    long allocatedBytes() {
        return allocatedBytes;
    }

    /**
     * Returns the number of invocations whose measurement was discarded because a garbage collection ran during it.
     *
     * @return the number of invocations discarded for a collection
     */
    long gcDiscardedInvocations() {
        return gcDiscardedInvocations;
    }

    /**
     * Returns the number of invocations whose measurement was discarded because the pipeline did not keep up.
     *
     * @return the number of invocations discarded for saturation
     */
    long saturationDiscardedInvocations() {
        return saturationDiscardedInvocations;
    }
}
