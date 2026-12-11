// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.benchmark.tools.histogram;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.openjdk.jmh.results.Result;

/**
 * Checks that {@link LatencyProfiler} reports a percentile only if the iteration recorded at least 100 calls above it,
 * and names the skipped percentiles in {@link LatencyProfiler#SKIPPED}, that it reports the invocations of a
 * {@link PipelineRecorder}, and that a thread gets one kind of recorder per iteration.
 */
class LatencyProfilerTest {

    @Test
    void aThreadGetsTheSameRecorderOfOneKind() {
        new LatencyProfiler().beforeIteration(null, null);

        assertThat(LatencyProfiler.recorder()).isSameAs(LatencyProfiler.recorder());
    }

    @Test
    void aThreadWithARecorderCannotGetALappingRecorder() {
        new LatencyProfiler().beforeIteration(null, null);
        LatencyProfiler.recorder();

        assertThatThrownBy(LatencyProfiler::lappingRecorder).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aThreadWithALappingRecorderCannotGetARecorder() {
        new LatencyProfiler().beforeIteration(null, null);
        LatencyProfiler.lappingRecorder();

        assertThatThrownBy(LatencyProfiler::recorder).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void reportsEveryPercentileWithEnoughCalls() {
        final Map<String, Result<?>> results = runIteration(1_000_000);

        assertThat(results)
                .containsKeys(
                        "latency.p50", "latency.p90", "latency.p99", "latency.p99.9", "latency.p99.99", "latency.max")
                .doesNotContainKeys(LatencyProfiler.SKIPPED, "measured.saturation.discardedInvocations");
    }

    @Test
    void reportsTheInvocationsOfThePipelineRecorderAndBothCounters() {
        final LatencyProfiler profiler = new LatencyProfiler();
        profiler.beforeIteration(null, null);
        final PipelineRecorder recorder = LatencyProfiler.pipelineRecorder();
        assertThat(LatencyProfiler.pipelineRecorder()).isSameAs(recorder);
        recorder.startMeasurement();
        recorder.record(1_000);
        recorder.record(3_000);
        recorder.stopMeasurement();
        recorder.processUnsaturatedMeasurement();
        recorder.startMeasurement();
        recorder.record(9_000);
        recorder.stopMeasurement();
        recorder.discardSaturatedMeasurement();
        final Map<String, Double> results = scores(profiler.afterIteration(null, null, null));

        assertThat(recorder.gcDiscardedInvocations())
                .as("a garbage collection discarded an invocation")
                .isZero();
        assertThat(results)
                .containsEntry("latency.samples", 2.0)
                .containsEntry("latency.mean", 2_000.0)
                .containsEntry("measured.gc.discardedInvocations", 0.0)
                .containsEntry("measured.saturation.discardedInvocations", 1.0);
    }

    @Test
    void skipsThePercentilesWithTooFewCalls() {
        final Map<String, Result<?>> results = runIteration(99_999);

        assertThat(results)
                .containsKeys("latency.p50", "latency.p90", "latency.p99", "latency.max")
                .doesNotContainKeys("latency.p99.9", "latency.p99.99");
        assertThat(results.get(LatencyProfiler.SKIPPED).extendedInfo())
                .isEqualTo("99999 calls, too few for p99.9 (needs 100000), p99.99 (needs 1000000)"
                        + System.lineSeparator());
    }

    @Test
    void skipsEveryPercentileWithFewCalls() {
        final Map<String, Result<?>> results = runIteration(10);

        assertThat(results).containsKeys("latency.mean", "latency.min", "latency.max", "latency.samples");
        assertThat(results.keySet()).noneMatch(label -> label.startsWith("latency.p"));
        assertThat(results.get(LatencyProfiler.SKIPPED).extendedInfo())
                .startsWith("10 calls, too few for p50 (needs 200)");
    }

    /** Runs one iteration that records the given number of calls and returns its results by label. */
    private static Map<String, Result<?>> runIteration(final int calls) {
        final LatencyProfiler profiler = new LatencyProfiler();
        profiler.beforeIteration(null, null);
        final LappingLatencyHistogramRecorder recorder = LatencyProfiler.lappingRecorder();
        recorder.prepareToMeasure();
        recorder.startLaps();
        for (int i = 0; i < calls; i++) {
            recorder.lap();
        }
        recorder.stopLaps();
        recorder.finalizeMeasurement();
        final List<? extends Result<?>> results = profiler.afterIteration(null, null, null);

        assertThat(recorder.discardedInvocations())
                .as("a garbage collection discarded the invocation")
                .isZero();
        return results.stream().collect(Collectors.toMap(Result::getLabel, Function.identity()));
    }

    /** Returns the numeric results by label. */
    private static Map<String, Double> scores(final List<? extends Result<?>> results) {
        return results.stream()
                .filter(result -> !Double.isNaN(result.getScore()))
                .collect(Collectors.toMap(Result::getLabel, Result::getScore));
    }
}
