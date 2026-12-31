// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.hashgraph;

import com.swirlds.base.time.Time;
import com.swirlds.config.api.Configuration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.hiero.consensus.benchmark.tools.histogram.LappingLatencyHistogramRecorder;
import org.hiero.consensus.benchmark.tools.histogram.LatencyProfiler;
import org.hiero.consensus.hashgraph.impl.ConsensusEngine;
import org.hiero.consensus.hashgraph.impl.ConsensusEngineOutput;
import org.hiero.consensus.hashgraph.impl.DefaultConsensusEngine;
import org.hiero.consensus.hashgraph.impl.EventImpl;
import org.hiero.consensus.hashgraph.impl.linking.ConsensusLinker;
import org.hiero.consensus.hashgraph.impl.linking.DefaultLinkerLogsAndMetrics;
import org.hiero.consensus.main.model.NodeId;
import org.hiero.consensus.metrics.config.MetricsConfig;
import org.hiero.consensus.metrics.platform.DefaultPlatformMetrics;
import org.hiero.consensus.metrics.platform.MetricKeyRegistry;
import org.hiero.consensus.metrics.platform.PlatformMetricsFactoryImpl;
import org.hiero.consensus.model.event.PlatformEvent;
import org.hiero.consensus.model.hashgraph.EventWindow;
import org.hiero.consensus.model.roster.RosterWrapper;
import org.hiero.otter.fixtures.falcon.recording.FalconRecorder;
import org.hiero.otter.fixtures.falcon.recording.NodeRecording;
import org.hiero.otter.fixtures.falcon.recording.Recording;
import org.hiero.otter.fixtures.falcon.recording.RecordingSpec;
import org.hiero.otter.fixtures.falcon.recording.Step;
import org.hiero.otter.fixtures.falcon.recording.Step.Released;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

/**
 * Measures the latency of {@link ConsensusLinker}, which links each event to its parents before the consensus algorithm
 * sees it: linking an event, and setting a new event window, which removes the events that became ancient.
 *
 * <p>In production, the consensus engine ({@link DefaultConsensusEngine}) links every event that the orphan buffer
 * releases. When an event completes a consensus round, the engine sets the round's event window on the linker in the
 * same call, before it links the next event. The linker keeps two maps of the non-ancient events, one by descriptor and
 * one by hash; a new window removes the events of the birth rounds below its ancient threshold from both.
 *
 * <p>{@link FalconRecorder} simulates a network of {@link #numNodes} nodes once per trial, on the ping times of
 * mainnet, and records one of its nodes. The benchmark replays the events that its orphan buffer released, its own
 * included, in that order. Where each event window goes comes from a {@link DefaultConsensusEngine} that the trial
 * setup runs over copies of these events: the window of the last round an event completed follows that event. The
 * recording's own event windows are not used: the event creator, which records them, gets them after the engine gives
 * them to the linker, and it gets the window of every round, while the engine gives the linker only the window of the
 * last round an event completed. The {@link ConsensusLinker} does not modify the events, so every invocation replays
 * the same event objects.
 *
 * <p>The linker's maps are hash tables, and one of them keeps a set for each birth round in its window, which it reuses
 * in turn as the window moves. A table grows when entries are added and keeps its size when entries are removed, so in
 * a node that has run for a while, linking an event grows no table. To measure that state, the linker is created once
 * per trial, and the whole replay runs on it once. Each invocation clears the linker, which keeps the tables, and sets
 * the genesis window, as the engine does when it loads a snapshot. It then makes the calls up to the first window that
 * removes events, outside the measured region; until then, the linker's maps only fill up. Each benchmark method
 * replays all the rest and times one kind of call:
 * <ul>
 *   <li>{@link #linkEvent()} times every call of {@link ConsensusLinker#linkEvent(PlatformEvent)};</li>
 *   <li>{@link #setEventWindow()} times every call of {@link ConsensusLinker#setEventWindow(EventWindow)}.</li>
 * </ul>
 * The replay runs in segments of consecutive calls of one kind. Each method times the segments of its kind, each as one
 * stretch of laps ({@link LappingLatencyHistogramRecorder#startLaps()}), and runs the other segments outside the laps,
 * so they count neither in its latencies nor in its allocation.
 *
 * <p>Each latency includes the counting of the call's output for the check and one clock read
 * ({@link LappingLatencyHistogramRecorder#lap()}). A call of {@link #linkEvent()} takes only a few hundred
 * nanoseconds, so the clock read is a noticeable part of its latency. On an Apple M4 laptop, one more clock read after
 * each call added about 10 ns, 5% of the latency of {@link #linkEvent()}. In a CPU profile (async-profiler) on an Apple
 * M1 Max laptop, the clock read took about 15% of the samples of the timed calls of {@link #linkEvent()}, and about 1%
 * of those of {@link #setEventWindow()}, whose calls take several microseconds. Which share holds on the benchmark
 * machine is unmeasured. The read costs nearly the same for every call, so it does not hide a regression, but it makes
 * one look smaller: by a twentieth to a seventh for {@link #linkEvent()}. A clock read per batch of calls would cost
 * less, but the percentiles would then be those of the batches and miss the slow single calls.
 *
 * <p>The linker updates the production metrics implementation, {@link DefaultPlatformMetrics}, through
 * {@link DefaultLinkerLogsAndMetrics}. The metrics are not started: in production, their periodic updaters and
 * snapshots run on other threads.
 *
 * <p>The recording runs the event creator and the consensus code, so a change to them can change the events. The check
 * after every invocation then fails, and the expected values change in the same pull request.
 *
 * <p>{@link LatencyProfiler} reports the mean, the percentiles, and the allocation per timed call. JMH's primary score
 * is the time of a whole invocation, the untimed calls included; the number of timed calls per invocation differs
 * between the parameter sets. Each invocation's setup ends with {@code System.gc()}; an invocation during whose
 * measured part a garbage collection runs is discarded and replaced by the next invocation. The recording of 28 nodes
 * keeps less than 0.75 GB live, and 0.2 GB once it ends: with a 2 GB heap, no garbage collection besides
 * {@code System.gc()} was a full one, and no invocation was discarded. The heap is 3 GB all the same: with 2 GB, the
 * forks of {@link #setEventWindow()} with 10 nodes differed about three times as much on the benchmark machine, for a
 * reason not yet known.
 *
 * <p>The two benchmark methods differ in how many calls they time per second, so each has its own {@code @Fork},
 * {@code @Warmup}, and {@code @Measurement}, and its calibration block in its Javadoc. On the benchmark machine, each
 * fork of {@link #linkEvent()} settles at a latency level of its own: the forks differ by about 2% with 10 nodes and 4%
 * with 28, many times more than the iterations of one fork, and that sets how small a regression one night detects. The
 * cause is open (#27940).
 *
 * <p>Run with {@code -prof org.hiero.consensus.benchmark.tools.histogram.LatencyProfiler}.
 */
@State(Scope.Thread)
@Fork(jvmArgsAppend = {"-Xms3g", "-Xmx3g", "-XX:+AlwaysPreTouch"})
public class ConsensusLinkerBenchmark {

    /** The seed of the recording. The same seed gives the same recording. */
    private static final long SEED = 0;

    /** The number of events the recorded node releases from its orphan buffer, its own included. */
    private static final int EVENTS = 100_000;

    /** The number of nodes in the simulated network. */
    @Param({"10", "28"})
    public int numNodes;

    /** What one call of the replay does. */
    private enum Kind {
        /** Links an event to its parents. */
        LINK_EVENT,
        /** Sets a new event window. */
        SET_EVENT_WINDOW
    }

    /**
     * One call of the replay.
     *
     * @param kind   what the call does
     * @param event  the event to link, for {@link Kind#LINK_EVENT}
     * @param window the event window to set, for {@link Kind#SET_EVENT_WINDOW}
     */
    private record Call(Kind kind, PlatformEvent event, EventWindow window) {}

    /**
     * The work of an invocation, the calls before the measured region included.
     *
     * @param linkedEvents         the number of events the linker linked
     * @param linkedParents        the number of parents it linked them to
     * @param removedEvents        the number of events the event windows removed
     * @param heldEvents           the number of events the linker holds at the end
     * @param lastAncientThreshold the ancient threshold of the last event window
     */
    private record Result(
            int linkedEvents, long linkedParents, int removedEvents, int heldEvents, long lastAncientThreshold) {}

    /**
     * Consecutive calls of the replay of one kind.
     *
     * @param kind  the kind of all calls
     * @param calls the calls, in order
     */
    private record Segment(Kind kind, Call[] calls) {}

    /** The configuration of the recorded node. */
    private Configuration configuration;

    /** The ID of the recorded node. */
    private NodeId nodeId;

    /** The calls of the replay, in order. */
    private Call[] calls;

    /** The number of calls of the kind {@link Kind#LINK_EVENT}. */
    private int linkCalls;

    /** The number of calls that each invocation's setup makes: those before the first window that removes events. */
    private int numCallsBeforeFirstRemoval;

    /** The calls after those of the setup, in segments of consecutive calls of one kind. */
    private Segment[] segments;

    /** The executor the metrics require. It stays idle, because the metrics are not started. */
    private ScheduledExecutorService metricsExecutor;

    /** The linker, created once per trial and cleared by every invocation. */
    private ConsensusLinker linker;

    /** The number of events the linker linked in the invocation. */
    private int linkedEvents;

    /** The number of parents the linker linked the events of the invocation to. */
    private long linkedParents;

    /** The number of events the event windows of the invocation removed. */
    private int removedEvents;

    /** The latency recorder of the invocation. */
    private LappingLatencyHistogramRecorder recorder;

    /**
     * Records the network, turns the events that the recorded node's orphan buffer released, with the event windows the
     * consensus engine set between them, into the calls of the replay, and creates the linker with the tables of a
     * linker that has run for a while. This method is called once per trial.
     */
    @Setup(Level.Trial)
    public void recordCalls() {
        final Recording recording = FalconRecorder.record(
                RecordingSpec.builder(numNodes, SEED, EVENTS).build());
        final NodeRecording node = recording.nodes().getFirst();
        configuration = node.configuration();
        nodeId = node.nodeId();
        metricsExecutor = Executors.newSingleThreadScheduledExecutor();

        final List<PlatformEvent> releasedEvents = new ArrayList<>();
        for (final Step step : node.steps()) {
            if (step instanceof final Released released) {
                releasedEvents.add(released.event());
            }
        }
        calls = buildCalls(releasedEvents, recording.roster()).toArray(new Call[0]);
        linkCalls = count(Kind.LINK_EVENT);
        numCallsBeforeFirstRemoval = firstRemovingWindow();
        segments = segmentsFrom(numCallsBeforeFirstRemoval);

        linker = new ConsensusLinker(new DefaultLinkerLogsAndMetrics(createMetrics(), Time.getCurrent()));
        for (final Call call : calls) {
            execute(call);
        }
    }

    /**
     * Adds copies of the released events to a consensus engine and returns a call for each event, each followed by a
     * call that sets the event window of the last round the event completed, if any.
     *
     * @param releasedEvents the events the orphan buffer released, in order
     * @param roster         the roster of the simulated network
     * @return the calls, in order
     */
    private List<Call> buildCalls(final List<PlatformEvent> releasedEvents, final RosterWrapper roster) {
        final ConsensusEngine engine = new DefaultConsensusEngine(
                configuration, createMetrics(), Time.getCurrent(), roster, nodeId, _ -> false, 0L);
        final List<Call> result = new ArrayList<>();
        for (final PlatformEvent event : releasedEvents) {
            final ConsensusEngineOutput output = engine.addEvent(copy(event));
            // With exactly one pre-consensus event, the engine linked this event and no other, and set at most one
            // event window: the window of the last round in its output.
            if (output.preConsensusEvents().size() != 1) {
                throw new IllegalStateException("Expected the engine to return event %s as the only pre-consensus event"
                        .formatted(event.getDescriptor()));
            }
            result.add(new Call(Kind.LINK_EVENT, event, null));
            if (!output.consensusRounds().isEmpty()) {
                final EventWindow window = output.consensusRounds().getLast().getEventWindow();
                result.add(new Call(Kind.SET_EVENT_WINDOW, null, window));
            }
        }
        return result;
    }

    /**
     * Shuts down the executor of the metrics. This method is called once per trial.
     */
    @TearDown(Level.Trial)
    public void shutdownMetricsExecutor() {
        metricsExecutor.shutdownNow();
    }

    /**
     * Clears the linker, sets the genesis window, and makes the calls up to the first window that removes events. This
     * method is called once per invocation.
     */
    @Setup(Level.Invocation)
    public void prepareInvocation() {
        linker.clear();
        linker.setEventWindow(EventWindow.getGenesisEventWindow());
        linkedEvents = 0;
        linkedParents = 0;
        removedEvents = 0;
        for (int i = 0; i < numCallsBeforeFirstRemoval; i++) {
            execute(calls[i]);
        }
        recorder = LatencyProfiler.lappingRecorder();

        // Collect the garbage of the setup and of the previous invocation now, so that it is not collected during the
        // measured calls.
        System.gc();
    }

    /**
     * Verifies the invocation: the linker linked every event, it holds exactly the events that no window removed, and
     * it did the expected work. This method is called once per invocation.
     */
    @TearDown(Level.Invocation)
    public void verifyInvocation() {
        if (linkedEvents != linkCalls) {
            throw new IllegalStateException("Expected %d linked events, but got %d".formatted(linkCalls, linkedEvents));
        }
        final int heldEvents = linker.getNonAncientEvents().size();
        if (heldEvents != linkedEvents - removedEvents) {
            throw new IllegalStateException(
                    "Expected the linker to hold %d events, %d linked minus %d removed, but got %d"
                            .formatted(linkedEvents - removedEvents, linkedEvents, removedEvents, heldEvents));
        }
        final Result actual =
                new Result(linkedEvents, linkedParents, removedEvents, heldEvents, lastAncientThreshold());
        final Result expected = expectedResult();
        if (!actual.equals(expected)) {
            throw new IllegalStateException("Expected %s, but got %s".formatted(expected, actual));
        }
        recorder = null;
    }

    /** The work of an invocation. It depends on the recording. */
    private Result expectedResult() {
        return switch (numNodes) {
            case 10 -> new Result(100_000, 497_867, 98_508, 1_492, 1_854);
            case 28 -> new Result(100_000, 490_303, 95_180, 4_820, 557);
            default -> throw new IllegalArgumentException("No expected result for numNodes=" + numNodes);
        };
    }

    /**
     * Replays the calls after the fill and records the latency of each call of
     * {@link ConsensusLinker#linkEvent(PlatformEvent)}.
     *
     * <h2>Calibration</h2>
     * <ul>
     *   <li>Date / commit: 2026-12-11, 7b68b5883f</li>
     *   <li>Machine: hl-cn-benchmark-lin, AS-2115GT-HNTR, AMD EPYC 9254 24-Core Processor, JDK 25.0.2, -XX:ActiveProcessorCount=12 -Xms3g -Xmx3g -XX:+AlwaysPreTouch</li>
     *   <li>Parameter sets: numNodes=10 / numNodes=28</li>
     *   <li>Steady state after: 0 s / 0 s</li>
     *   <li>Noise (latency.mean, CV): 0.37% / 0.46% per 5 s iteration, 1.94% / 3.86% between forks, - / - between runs (1 of 1 / 1 of 1 runs quiet)</li>
     *   <li>Expected detectable regression: 1.71% / 3.38% (95 % CI half-width of one run)</li>
     *   <li>Samples per iteration: 4.5 M / 3.9 M; expected stable: mean, p50, p90, p99, p99.9, p99.99 / mean, p50, p90, p99, p99.99</li>
     *   <li>Runtime: 1.8 / 2.6 min per parameter set</li>
     *   <li>Raw data: https://github.com/hiero-ledger/hiero-consensus-node/actions/runs/48747775243, https://github.com/hiero-ledger/hiero-consensus-node/actions/runs/48760713646</li>
     * </ul>
     */
    @Benchmark
    @BenchmarkMode(Mode.AverageTime)
    @OutputTimeUnit(TimeUnit.MILLISECONDS)
    @Fork(5)
    @Warmup(iterations = 1, time = 5)
    @Measurement(iterations = 2, time = 5)
    public void linkEvent() {
        replay(Kind.LINK_EVENT);
    }

    /**
     * Replays the calls after the fill and records the latency of each call of
     * {@link ConsensusLinker#setEventWindow(EventWindow)}.
     *
     * <h2>Calibration</h2>
     * <ul>
     *   <li>Date / commit: 2026-12-11, 7b68b5883f</li>
     *   <li>Machine: hl-cn-benchmark-lin, AS-2115GT-HNTR, AMD EPYC 9254 24-Core Processor, JDK 25.0.2, -XX:ActiveProcessorCount=12 -Xms3g -Xmx3g -XX:+AlwaysPreTouch</li>
     *   <li>Parameter sets: numNodes=10 / numNodes=28</li>
     *   <li>Steady state after: 5 s / 5 s</li>
     *   <li>Noise (latency.mean, CV): 1.11% / 1.23% per 30 s iteration, 1.99% / 3.00% between forks, - / - between runs (1 of 1 / 1 of 1 runs quiet)</li>
     *   <li>Expected detectable regression: 1.87% / 2.74% (95 % CI half-width of one run)</li>
     *   <li>Samples per iteration: 450 k / 128 k; expected stable: mean, p50, p90, p99, p99.9 / mean, p50, p90, p99; unmeasured: p99.99 / p99.99</li>
     *   <li>Runtime: 6.4 / 7.2 min per parameter set</li>
     *   <li>Raw data: https://github.com/hiero-ledger/hiero-consensus-node/actions/runs/48760727406, https://github.com/hiero-ledger/hiero-consensus-node/actions/runs/48803695889</li>
     * </ul>
     */
    @Benchmark
    @BenchmarkMode(Mode.AverageTime)
    @OutputTimeUnit(TimeUnit.MILLISECONDS)
    @Fork(5)
    @Warmup(iterations = 1, time = 10)
    @Measurement(iterations = 2, time = 30)
    public void setEventWindow() {
        replay(Kind.SET_EVENT_WINDOW);
    }

    /**
     * Replays the calls after the fill, segment by segment, and times the calls of the measured kind.
     *
     * @param measured the kind of call to time
     */
    private void replay(final Kind measured) {
        recorder.prepareToMeasure();
        for (final Segment segment : segments) {
            if (segment.kind() == measured) {
                recorder.startLaps();
                for (final Call call : segment.calls()) {
                    execute(call);
                    recorder.lap();
                }
                recorder.stopLaps();
            } else {
                for (final Call call : segment.calls()) {
                    execute(call);
                }
            }
        }
        recorder.finalizeMeasurement();
    }

    /** Calls the linker as the recorded call does, and counts its output. */
    private void execute(final Call call) {
        switch (call.kind()) {
            case LINK_EVENT -> {
                final EventImpl linkedEvent = linker.linkEvent(call.event());
                if (linkedEvent != null) {
                    linkedEvents++;
                    linkedParents += linkedEvent.getAllParents().size();
                }
            }
            case SET_EVENT_WINDOW ->
                removedEvents += linker.setEventWindow(call.window()).size();
        }
    }

    /** Creates the production metrics, not started. */
    private DefaultPlatformMetrics createMetrics() {
        final MetricsConfig metricsConfig = configuration.getConfigData(MetricsConfig.class);
        return new DefaultPlatformMetrics(
                nodeId,
                new MetricKeyRegistry(),
                metricsExecutor,
                new PlatformMetricsFactoryImpl(metricsConfig),
                metricsConfig);
    }

    /**
     * Copies the parts of a recorded event that exist before it reaches consensus, for the consensus engine, which
     * changes the events it processes. The copy drops nGen and the sequence number, so they are copied separately.
     */
    private static PlatformEvent copy(final PlatformEvent event) {
        final PlatformEvent copy = event.copyGossipedData();
        copy.setNGen(event.getNGen());
        copy.setSequenceNumber(event.getSequenceNumber());
        return copy;
    }

    /** Splits the calls from the given index on into segments of consecutive calls of one kind. */
    private Segment[] segmentsFrom(final int from) {
        final List<Segment> result = new ArrayList<>();
        int start = from;
        while (start < calls.length) {
            final Kind kind = calls[start].kind();
            int end = start + 1;
            while (end < calls.length && calls[end].kind() == kind) {
                end++;
            }
            result.add(new Segment(kind, Arrays.copyOfRange(calls, start, end)));
            start = end;
        }
        return result.toArray(new Segment[0]);
    }

    /** Returns the index of the first event window that moves past the genesis window, and so removes events. */
    private int firstRemovingWindow() {
        final long genesisThreshold = EventWindow.getGenesisEventWindow().ancientThreshold();
        for (int i = 0; i < calls.length; i++) {
            if (calls[i].kind() == Kind.SET_EVENT_WINDOW && calls[i].window().ancientThreshold() > genesisThreshold) {
                return i;
            }
        }
        throw new IllegalStateException("No event window of the recording moves past the genesis window");
    }

    /** Returns the ancient threshold of the last event window of the replay. */
    private long lastAncientThreshold() {
        for (int i = calls.length - 1; i >= 0; i--) {
            if (calls[i].kind() == Kind.SET_EVENT_WINDOW) {
                return calls[i].window().ancientThreshold();
            }
        }
        throw new IllegalStateException("The replay sets no event window");
    }

    /** Returns the number of calls of a kind. */
    private int count(final Kind kind) {
        int result = 0;
        for (final Call call : calls) {
            if (call.kind() == kind) {
                result++;
            }
        }
        return result;
    }
}
