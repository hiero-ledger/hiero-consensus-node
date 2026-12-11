// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.orphan;

import com.swirlds.config.api.Configuration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.hiero.consensus.benchmark.tools.histogram.LappingLatencyHistogramRecorder;
import org.hiero.consensus.benchmark.tools.histogram.LatencyProfiler;
import org.hiero.consensus.crypto.DefaultEventHasher;
import org.hiero.consensus.crypto.EventHasher;
import org.hiero.consensus.event.DefaultIntakeEventCounter;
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
import org.hiero.otter.fixtures.falcon.recording.Step.CreationAttempt;
import org.hiero.otter.fixtures.falcon.recording.Step.NewEventWindow;
import org.hiero.otter.fixtures.falcon.recording.Step.Received;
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
 * Measures the latency of handing an event to the {@link DefaultOrphanBuffer}, which holds back an event until its
 * parents have been released, and so hands on the events in topological order.
 *
 * <p>In production, a thread of the wiring framework hands the orphan buffer every event that passed the intake's
 * hashing, validation, deduplication, and signature check, and moves its event window after every consensus round. The
 * benchmark makes these calls on one thread. The time an event waits for its parents is not part of a call; the
 * pipeline benchmark of the intake measures it.
 *
 * <p>{@link FalconRecorder} simulates a network of {@link #numNodes} nodes once per trial, on the ping times of
 * mainnet, and records one of its nodes. The benchmark replays what the orphan buffer gets on that node, in the order
 * the node got it: the events received from other nodes, the events the node created, and the event window of each
 * consensus round.
 *
 * <p>The orphan buffer writes the non-deterministic generation and the sequence number into every event it releases,
 * so every invocation works on fresh copies of the events and a new orphan buffer, both created outside the measured
 * region. A copy is in the state in which the orphan buffer gets it in production: hashed, with its descriptor's hash
 * code computed by deduplication, and with the hash codes of its parents' descriptors not yet computed.
 *
 * <p>Until the first event window that moves the ancient threshold, nothing leaves the orphan buffer's maps, so each
 * invocation makes the calls up to then outside the measured region. {@link #handleEvent()} replays all the rest and
 * times every call of {@link DefaultOrphanBuffer#handleEvent(PlatformEvent)}. It sets the event windows between them
 * outside the recorder's laps (after {@link LappingLatencyHistogramRecorder#stopLaps()} and before the next
 * {@link LappingLatencyHistogramRecorder#startLaps()}), so they count neither in its latencies nor in its allocation.
 * A new event window would also release the orphans whose missing parents became ancient; in this recording, it
 * releases none, and only moves the orphan buffer's sequence maps, which {@code SequenceMapBenchmark} measures. On the
 * benchmark machine, the time of the window calls varied by 5% to 10% between iterations and between forks, too much
 * to track them here.
 *
 * <p>Each latency includes one clock read ({@link LappingLatencyHistogramRecorder#lap()}) and the counting of what the
 * previous call released. In a profile on an Apple M1 Max laptop, the clock read took about 5% of the timed calls, and
 * the counting under 0.5%; a call takes about 470 ns there. Both are nearly the same for every call, so they do not
 * hide a regression, but they make one look slightly smaller.
 *
 * <p>The orphan buffer updates the production metrics implementation, {@link DefaultPlatformMetrics}, and the
 * production {@link DefaultIntakeEventCounter}, which counts the events from each peer by the sender they had in the
 * simulation. The metrics are not started: in production, their periodic updaters and snapshots run on other threads.
 *
 * <p>After every invocation, the benchmark checks what the orphan buffer released in the invocation, the fill
 * included: the number of events it released on arrival, the number it released when a missing parent became ancient,
 * and the number it released in all. The recording runs the event creator, the consensus code, and the simulated
 * network, so a change to them can change the events and these numbers; the expected numbers then change in the same
 * pull request.
 *
 * <p>An invocation hands over more than 108,000 events after the fill, so p99.9 rests on more than 100 different calls.
 *
 * <p>{@link LatencyProfiler} reports the mean, the percentiles, and the allocation per timed call. JMH's primary score
 * is the time of a whole invocation, the untimed calls included. Each invocation's setup ends with {@code System.gc()};
 * an invocation during whose measured part a garbage collection runs is discarded and replaced by the next one.
 *
 * <p>On the benchmark machine, the forks allocate either about 212 or 242 B per call with 10 nodes, and about 233 or
 * 260 B with 28. These modes differ by 0.25% and 0.63% in latency.mean, and by up to 3% in single percentiles. The
 * noise between forks in the block includes them.
 *
 * <p>Run with {@code -prof org.hiero.consensus.benchmark.tools.histogram.LatencyProfiler}.
 *
 * <h2>Calibration</h2>
 * <ul>
 *   <li>Date / commit: 2026-12-11, 785780a218</li>
 *   <li>Machine: hl-cn-benchmark-lin, AS-2115GT-HNTR, AMD EPYC 9254 24-Core Processor, JDK 25.0.2, -XX:ActiveProcessorCount=12 -Xms3g -Xmx3g -XX:+AlwaysPreTouch</li>
 *   <li>Parameter sets: numNodes=10 / numNodes=28</li>
 *   <li>Steady state after: 5 s / 5 s</li>
 *   <li>Noise (latency.mean, CV): 0.45% / 0.42% per 5 s iteration, 2.19% / 1.86% between forks, - / - between runs (1 of 1 / 1 of 1 runs quiet)</li>
 *   <li>Expected detectable regression: 1.94% / 1.65% (95 % CI half-width of one run)</li>
 *   <li>Samples per iteration: 1.4 M / 1.3 M; expected stable: mean, p50, p90, p99, p99.9, p99.99 / mean, p50, p90, p99, p99.9, p99.99</li>
 *   <li>Runtime: 2.2 / 2.9 min per parameter set</li>
 *   <li>Raw data: https://github.com/hiero-ledger/hiero-consensus-node/actions/runs/48736476365, https://github.com/hiero-ledger/hiero-consensus-node/actions/runs/48747100955</li>
 * </ul>
 */
@State(Scope.Thread)
@Fork(
        value = 5,
        jvmArgsAppend = {"-Xms3g", "-Xmx3g", "-XX:+AlwaysPreTouch"})
@Warmup(iterations = 1, time = 10)
@Measurement(iterations = 2, time = 5)
public class OrphanBufferBenchmark {

    /** The seed of the recording. The same seed gives the same recording. */
    private static final long SEED = 0;

    /** The number of events the recorded node releases from its orphan buffer, its own included. */
    private static final int EVENTS = 115_000;

    /** The number of nodes in the simulated network. */
    @Param({"10", "28"})
    public int numNodes;

    /** What one call of the replay does. */
    private enum Kind {
        /** Hands an event to the orphan buffer. */
        HANDLE_EVENT,
        /** Sets a new event window. */
        SET_EVENT_WINDOW
    }

    /**
     * One call of the replay.
     *
     * @param kind   what the call does
     * @param step   the recorded step whose event to hand over, for {@link Kind#HANDLE_EVENT}
     * @param window the event window to set, for {@link Kind#SET_EVENT_WINDOW}
     */
    private record Call(Kind kind, Step step, EventWindow window) {}

    /**
     * What the orphan buffer did in an invocation, the fill included.
     *
     * @param releasedOnArrival the number of events the orphan buffer released in the call that handed them over,
     *                          because it had released all their parents before
     * @param releasedByWindow  the number of events the orphan buffer released when an event window made a missing
     *                          parent ancient
     * @param released          the number of events the orphan buffer released, by both kinds of call
     */
    private record Result(int releasedOnArrival, int releasedByWindow, int released) {}

    /** Hashes the received events, as the intake does before the orphan buffer. */
    private final EventHasher hasher = new DefaultEventHasher();

    /** The configuration of the recorded node. */
    private Configuration configuration;

    /** The roster of the simulated network. */
    private RosterWrapper roster;

    /** The ID of the node whose orphan buffer is replayed. */
    private NodeId nodeId;

    /** The calls of the replay, in order. */
    private Call[] calls;

    /** The number of calls that each invocation's setup makes: those before the first window that moves. */
    private int numCallsBeforeFirstMove;

    /** The executor the metrics require. It stays idle, because the metrics are not started. */
    private ScheduledExecutorService metricsExecutor;

    /** The fresh copies of the events of the invocation, at the index of their call; {@code null} for a window. */
    private PlatformEvent[] events;

    /** The orphan buffer of the invocation. */
    private DefaultOrphanBuffer orphanBuffer;

    /** The number of events the orphan buffer released in the invocation in the call that handed them over. */
    private int releasedOnArrival;

    /** The number of events the orphan buffer released in the invocation when a missing parent became ancient. */
    private int releasedByWindow;

    /** The number of events the orphan buffer released in the invocation. */
    private int released;

    /** The latency recorder of the invocation. */
    private LappingLatencyHistogramRecorder recorder;

    /**
     * Records the network and turns what the recorded node's orphan buffer gets into the calls of the replay. This
     * method is called once per trial.
     */
    @Setup(Level.Trial)
    public void recordCalls() {
        final Recording recording = FalconRecorder.record(
                RecordingSpec.builder(numNodes, SEED, EVENTS).build());
        final NodeRecording node = recording.nodes().getFirst();
        configuration = node.configuration();
        roster = recording.roster();
        nodeId = node.nodeId();

        final List<Call> callList = new ArrayList<>();
        for (final Step step : node.steps()) {
            switch (step) {
                case Received received -> callList.add(new Call(Kind.HANDLE_EVENT, received, null));
                case CreationAttempt attempt
                when attempt.created() != null -> callList.add(new Call(Kind.HANDLE_EVENT, attempt, null));
                case NewEventWindow window -> callList.add(new Call(Kind.SET_EVENT_WINDOW, null, window.window()));
                default -> {
                    // released events, failed creation attempts, and platform status changes do not reach the orphan
                    // buffer
                }
            }
        }
        calls = callList.toArray(new Call[0]);
        numCallsBeforeFirstMove = firstMovingWindow();
        metricsExecutor = Executors.newSingleThreadScheduledExecutor();
    }

    /**
     * Shuts down the executor of the metrics. This method is called once per trial.
     */
    @TearDown(Level.Trial)
    public void shutdownMetricsExecutor() {
        metricsExecutor.shutdownNow();
    }

    /**
     * Creates fresh copies of the events and a new orphan buffer, and makes the calls up to the first window that
     * moves. This method is called once per invocation.
     */
    @Setup(Level.Invocation)
    public void prepareInvocation() {
        final MetricsConfig metricsConfig = configuration.getConfigData(MetricsConfig.class);
        final DefaultPlatformMetrics metrics = new DefaultPlatformMetrics(
                nodeId,
                new MetricKeyRegistry(),
                metricsExecutor,
                new PlatformMetricsFactoryImpl(metricsConfig),
                metricsConfig);
        final DefaultIntakeEventCounter intakeEventCounter = new DefaultIntakeEventCounter(roster);
        events = new PlatformEvent[calls.length];
        for (int i = 0; i < calls.length; i++) {
            if (calls[i].kind() == Kind.HANDLE_EVENT) {
                final PlatformEvent event = freshCopy(calls[i].step());
                if (event.getSenderId() != null) {
                    intakeEventCounter.eventEnteredIntakePipeline(event.getSenderId());
                }
                events[i] = event;
            }
        }
        orphanBuffer = new DefaultOrphanBuffer(metrics, intakeEventCounter);
        releasedOnArrival = 0;
        releasedByWindow = 0;
        released = 0;
        for (int i = 0; i < numCallsBeforeFirstMove; i++) {
            if (calls[i].kind() == Kind.HANDLE_EVENT) {
                countHandled(orphanBuffer.handleEvent(events[i]), events[i]);
            } else {
                setEventWindow(i);
            }
        }
        recorder = LatencyProfiler.lappingRecorder();

        // Collect the garbage of the setup and of the previous invocation now, so that it is not collected during the
        // measured calls.
        System.gc();
    }

    /**
     * Verifies the invocation: the orphan buffer released the expected numbers of events. This method is called once
     * per invocation.
     */
    @TearDown(Level.Invocation)
    public void verifyInvocation() {
        final Result actual = new Result(releasedOnArrival, releasedByWindow, released);
        final Result expected = expectedResult();
        if (!actual.equals(expected)) {
            throw new IllegalStateException("Expected %s, but got %s".formatted(expected, actual));
        }
        events = null;
        orphanBuffer = null;
        recorder = null;
    }

    /** What the orphan buffer does in an invocation. It depends on the recording. */
    private Result expectedResult() {
        return switch (numNodes) {
            case 10 -> new Result(110_801, 0, 115_000);
            case 28 -> new Result(97_709, 0, 115_000);
            default -> throw new IllegalArgumentException("No expected result for numNodes=" + numNodes);
        };
    }

    /**
     * Replays the calls after the fill, records the latency of each call of
     * {@link DefaultOrphanBuffer#handleEvent(PlatformEvent)}, and sets the event windows outside the laps. The calls
     * run in segments of consecutive calls of one kind; the first call, the first window that moves, starts a segment
     * of windows.
     */
    @Benchmark
    @BenchmarkMode(Mode.AverageTime)
    @OutputTimeUnit(TimeUnit.MICROSECONDS)
    public void handleEvent() {
        recorder.prepareToMeasure();
        int i = numCallsBeforeFirstMove;
        while (i < calls.length) {
            for (; i < calls.length && calls[i].kind() == Kind.SET_EVENT_WINDOW; i++) {
                setEventWindow(i);
            }
            if (i < calls.length) {
                recorder.startLaps();
                for (; i < calls.length && calls[i].kind() == Kind.HANDLE_EVENT; i++) {
                    final PlatformEvent event = events[i];
                    final List<PlatformEvent> output = orphanBuffer.handleEvent(event);
                    recorder.lap();
                    // counted in the latency of the next call
                    countHandled(output, event);
                }
                recorder.stopLaps();
            }
        }
        recorder.finalizeMeasurement();
    }

    /**
     * Counts what the orphan buffer released when it was handed an event.
     *
     * @param output the events the orphan buffer released
     * @param event  the event it was handed
     */
    private void countHandled(final List<PlatformEvent> output, final PlatformEvent event) {
        if (holds(output, event)) {
            releasedOnArrival++;
        }
        released += output.size();
    }

    /** Sets the event window of the call at the given index, and counts what the orphan buffer released. */
    private void setEventWindow(final int index) {
        final List<PlatformEvent> output = orphanBuffer.setEventWindow(calls[index].window());
        releasedByWindow += output.size();
        released += output.size();
    }

    /**
     * Tells whether a list holds the given event object. {@link List#contains(Object)} would compare the other events
     * in full.
     */
    private static boolean holds(final List<PlatformEvent> events, final PlatformEvent event) {
        for (int i = 0; i < events.size(); i++) {
            if (events.get(i) == event) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns a copy of the event of a recorded step, in the state in which the orphan buffer gets it: hashed, and with
     * the hash code of its descriptor computed, as deduplication computes it.
     *
     * @param step a {@link Received} step or a {@link CreationAttempt} that created an event
     * @return the copy
     */
    @SuppressWarnings("ResultOfMethodCallIgnored")
    private PlatformEvent freshCopy(final Step step) {
        final PlatformEvent event = switch (step.pristine()) {
            case Received received -> hasher.hashEvent(received.event());
            case CreationAttempt attempt -> attempt.created();
            default -> throw new IllegalArgumentException("No event to hand over in " + step);
        };
        event.getDescriptor().hashCode();
        return event;
    }

    /** Returns the index of the first event window that moves the ancient threshold past that of genesis. */
    private int firstMovingWindow() {
        final long genesisThreshold = EventWindow.getGenesisEventWindow().ancientThreshold();
        for (int i = 0; i < calls.length; i++) {
            if (calls[i].kind() == Kind.SET_EVENT_WINDOW && calls[i].window().ancientThreshold() > genesisThreshold) {
                return i;
            }
        }
        throw new IllegalStateException("No event window of the recording moves the ancient threshold");
    }
}
