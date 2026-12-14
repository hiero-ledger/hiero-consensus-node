// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.event.intake.impl;

import static org.hiero.consensus.wiring.framework.wires.SolderType.INJECT;

import java.util.concurrent.TimeUnit;
import org.hiero.base.crypto.SigningSchema;
import org.hiero.consensus.benchmark.tools.histogram.LatencyProfiler;
import org.hiero.consensus.benchmark.tools.pipeline.PipelineTimer;
import org.hiero.consensus.event.DefaultIntakeEventCounter;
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
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

/**
 * Measures the latency of an event through the event intake, {@link DefaultEventIntakeModule}: from the time gossip
 * hands the event over until the orphan buffer releases it. On the way, the event is hashed, its fields are validated,
 * duplicates are dropped, its signature is verified, and it waits in the orphan buffer until its parents are released.
 * The branch detector and the branch reporter are not included in the measurement, because they are not on the
 * critical data flow path.
 *
 * <p>The benchmark records a simulated network of 28 nodes once per trial and replays what the first node's intake
 * got, at the recorded times: the events received from other nodes, the events the node created, and the event windows
 * from its consensus engine. A {@link PipelineTimer} hands each of them to the intake at its due time, without waiting
 * for earlier events to finish, so the latency includes the time an event waits in the intake's queues and for its
 * parents.
 *
 * <p>One invocation replays the whole recording, which takes about 3.5 minutes. The length of an JMH iteration is set
 * to 1 second. As a result, an iteration consists of a single invocation which consists of a single, full replay.
 *
 * <p>Each invocation starts with a new node: a new {@link NodeContext} with a new intake on it, built in the
 * per-invocation setup and stopped after replaying the full recording. The events before the first event window that
 * moves the ancient threshold fill the intake's components, so that the intake is measured in a state like that of a
 * long run; their latencies are not recorded. From that window on, the latency of every received event is recorded.
 * The node's own events enter after the hasher; they are replayed, but their latencies are not recorded.
 *
 * <p>The intake runs on the {@link NodeContext} which sets up its components as in production, with its event pipeline
 * tracker and the latency gauges. In production, gossip counts every event it hands to the intake in the
 * {@link DefaultIntakeEventCounter}; the benchmark counts every received event of a replay before the replay starts,
 * so that the counting is not measured.
 *
 * <p>After every invocation, the benchmark checks that no pipeline thread threw and that the expected number of
 * received events left the intake. The recording runs the event creator and the consensus code, so a change to them
 * can change the events and this number; the expected number then changes in the same pull request.
 *
 * <p>{@link LatencyProfiler} reports the latencies and the bytes allocated per recorded event: run the benchmark with
 * {@code -prof} and the profiler's class name. JMH's primary score is the time of a replay, which the recording fixes.
 *
 * <p>Replaying one recording results in 100,000 latencies that p99.9 needs. The young generation holds what a replay
 * allocates, so that no garbage collection occurs during the measurement. A replay allocates about 2.4 GiB, so
 * {@code -Xmn4g} pins the young generation to 4 GiB; without it, G1 sizes the young generation by its own heuristics,
 * up to 60% of the heap, and a heap of 4 GB discarded every invocation in a local heap sweep. The old generation holds
 * the recording and the node, 684 MiB after the {@code System.gc()} of every invocation's setup, measured locally with
 * a GC log. The calibration on the benchmark machine ran with 8 GB, without {@code -Xmn}, and discarded none.
 *
 * <h2>Calibration</h2>
 * <ul>
 *   <li>Date / commit: 2026-11-28, 82c6728188</li>
 *   <li>Machine: hl-cn-benchmark-lin, AS-2115GT-HNTR, AMD EPYC 9254 24-Core Processor, JDK 25.0.2, -XX:ActiveProcessorCount=12 -Xms8g -Xmx8g -XX:+AlwaysPreTouch</li>
 *   <li>Parameter sets: IntakePipelineBenchmark.intake</li>
 *   <li>Steady state after: 0 s</li>
 *   <li>Noise (latency.mean, CV): 0.61% per 1 s iteration, 0.06% between forks, - between runs (1 of 1 runs quiet)</li>
 *   <li>Expected detectable regression: 0.60% (95 % CI half-width of one run)</li>
 *   <li>Samples per iteration: 105 k; expected stable: mean, p50, p90, p99, p99.9, max; unmeasured: p99.99</li>
 *   <li>Runtime: 34.0 min per parameter set</li>
 *   <li>Raw data: https://github.com/hiero-ledger/hiero-consensus-node/actions/runs/46186649884, https://github.com/hiero-ledger/hiero-consensus-node/actions/runs/46200129975</li>
 * </ul>
 */
@State(Scope.Thread)
@Fork(
        value = 2,
        jvmArgsAppend = {"-Xms6g", "-Xmx6g", "-Xmn4g", "-XX:+AlwaysPreTouch"})
@Warmup(iterations = 1, time = 1)
@Measurement(iterations = 2, time = 1)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
public class IntakePipelineBenchmark {

    /** The seed of the simulation. The same seed produces the same events. */
    private static final long SEED = 0;

    /** The number of nodes in the simulated network. */
    private static final int NUMBER_OF_NODES = 28;

    /** The number of events the recorded node releases from its orphan buffer, its own included. */
    private static final int NUMBER_OF_EVENTS = 115_000;

    /** The number of received events whose latencies a replay records. */
    private static final int EXPECTED_ARRIVALS = 105_556;

    /** The ancient threshold of the genesis event window; the first window above it starts the measurement. */
    private static final long GENESIS_ANCIENT_THRESHOLD =
            EventWindow.getGenesisEventWindow().ancientThreshold();

    /** The recording that is going to be replayed. It is recorded once per trial. */
    private NodeRecording nodeRecording;

    /** The roster of the recording. */
    private RosterWrapper roster;

    /** The context the event intake of the current replay runs on. */
    private NodeContext context;

    /** Replays the recording into the intake and records the latencies. */
    private PipelineTimer timer;

    /**
     * Records the network. This method is called once per trial.
     */
    @Setup(Level.Trial)
    public void recordNetwork() {
        final Recording recording = FalconRecorder.record(RecordingSpec.builder(NUMBER_OF_NODES, SEED, NUMBER_OF_EVENTS)
                .signingSchema(SigningSchema.RSA)
                .build());
        nodeRecording = recording.nodes().getFirst();
        roster = recording.roster();
    }

    /**
     * Builds a new node for the replay: a context, the intake as in production, and the timer; counts the received
     * events of the replay as gossip would; then starts the node and prepares fresh copies of the events. This method
     * is called once per invocation.
     */
    @Setup(Level.Invocation)
    public void prepareInvocation() {
        context = NodeContext.create(nodeRecording.nodeId(), roster);

        for (final Step step : nodeRecording.steps()) {
            if (step instanceof final Received received) {
                context.intakeEventCounter().eventEnteredIntakePipeline(received.sender());
            }
        }

        final DefaultEventIntakeModule intake = new DefaultEventIntakeModule();
        intake.initialize(
                context.model(),
                context.configuration(),
                context.metrics(),
                context.time(),
                context.rosterHistory(),
                context.intakeEventCounter(),
                context.transactionLimits(),
                context.eventPipelineTracker());

        // The exit point must be attached before the wiring model starts.
        timer = PipelineTimer.builder(nodeRecording.steps())
                .entryPoint(Received.class, Received::event, intake.unhashedEventsInputWire())
                .entryPoint(
                        CreationAttempt.class, CreationAttempt::created, intake.nonValidatedEventsInputWire(), INJECT)
                .entryPoint(NewEventWindow.class, NewEventWindow::window, intake.initialEventWindowInputWire(), INJECT)
                .exitPoint(intake.validatedEventsOutputWire(), step -> step instanceof Received)
                .measureFrom(step -> step instanceof final NewEventWindow newWindow
                        && newWindow.window().ancientThreshold() > GENESIS_ANCIENT_THRESHOLD)
                .drain(intake::flush)
                .build();
        context.start();

        timer.prepare();

        // Collect the garbage of the setup and of the previous invocation now, so that it is not collected during the
        // replay.
        System.gc();
    }

    /**
     * Replays the recording into the intake, each step at its due time.
     */
    @Benchmark
    public void intake() {
        timer.replay();
    }

    /**
     * Checks that no pipeline thread threw and that the expected number of received events left the intake; then stops
     * the node. This method is called once per invocation.
     */
    @TearDown(Level.Invocation)
    public void verifyInvocation() {
        context.exceptions().throwIfAny();
        if (timer.arrivals() != EXPECTED_ARRIVALS) {
            throw new IllegalStateException("Expected " + EXPECTED_ARRIVALS + " arrivals, but got " + timer.arrivals());
        }
        context.stop();
    }
}
