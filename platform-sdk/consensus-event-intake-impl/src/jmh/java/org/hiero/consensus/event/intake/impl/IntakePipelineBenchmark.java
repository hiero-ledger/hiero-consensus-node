// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.event.intake.impl;

import static org.hiero.consensus.model.hashgraph.ConsensusConstants.ROUND_FIRST;
import static org.hiero.consensus.model.test.fixtures.roster.RosterWrapperHistoryFactory.createRosterWrapperHistory;
import static org.hiero.consensus.wiring.framework.wires.SolderType.INJECT;

import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.hiero.consensus.benchmark.tools.histogram.LatencyProfiler;
import org.hiero.consensus.benchmark.tools.pipeline.PipelineTimer;
import org.hiero.consensus.event.DefaultIntakeEventCounter;
import org.hiero.consensus.main.model.NodeId;
import org.hiero.consensus.model.hashgraph.EventWindow;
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
 * The branch detector and the branch reporter come after the orphan buffer, so they are not part of the latency.
 *
 * <p>{@link RecordedNode} records a simulated network of 28 nodes once per trial. The benchmark replays what the first
 * node's intake got, at the recorded times: the events received from other nodes, the events the node created, and the
 * event windows from its consensus engine. A {@link PipelineTimer} hands each of them to the intake at its due time,
 * without waiting for earlier events to finish, so the latency includes the time an event waits in the intake's queues
 * and for its parents. A replay at a higher rate would shorten that waiting.
 *
 * <p>One invocation replays the whole recording: a replay. A replay starts with a new node: a new {@link NodeContext}
 * with a new intake on it, built in the per-invocation setup and stopped after the replay. The events before the first
 * event window that moves the ancient threshold fill the intake's components, so that the intake is measured in a
 * state like that of a long run; their latencies are not recorded. From that window on, the latency of every received
 * event is recorded. The node's own events enter after the hasher; they are replayed, but their latencies are not
 * recorded.
 *
 * <p>The intake runs on the {@link NodeContext} as in production, with its event pipeline tracker and the latency
 * gauges. In production, gossip counts every event it hands to the intake in the {@link DefaultIntakeEventCounter},
 * the intake takes out the events it drops, and the shadowgraph the rest. The benchmark has neither gossip nor a
 * shadowgraph, so every replay gets a new counter that holds just the events the intake is expected to drop.
 *
 * <p>After every replay, the benchmark checks that no pipeline thread threw, that the expected number of received
 * events left the intake, and that the intake dropped the expected number of events from each node. The recording
 * runs the event creator and the consensus code, so a change to them can change the events and these numbers; the
 * expected numbers then change in the same pull request.
 *
 * <p>{@link LatencyProfiler} reports the latencies and the bytes allocated per recorded event: run the benchmark with
 * {@code -prof} and the profiler's class name. JMH's primary score is the time of a replay, which the recording fixes.
 *
 * <p>A replay takes about 3.5 minutes, longer than the 1 s of an iteration, so every iteration is one replay. A replay
 * records just over the 100,000 latencies that p99.9 needs. The heap holds what a replay allocates in the young
 * generation, so that no garbage collection falls into a replay; the calibration discarded none.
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
        jvmArgsAppend = {"-Xms8g", "-Xmx8g", "-XX:+AlwaysPreTouch"})
@Warmup(iterations = 1, time = 1)
@Measurement(iterations = 2, time = 1)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
public class IntakePipelineBenchmark {

    /** The number of received events whose latencies a replay records. */
    private static final int EXPECTED_ARRIVALS = 104_902;

    /**
     * The number of received events the intake drops in a replay, by the node that sent them. If the intake drops more
     * events from a node, the counter throws on a pipeline thread, which fails the replay.
     */
    private static final Map<NodeId, Integer> EXPECTED_DROPS = Map.of();

    /** The ancient threshold of the genesis event window; the first window above it starts the measurement. */
    private static final long GENESIS_ANCIENT_THRESHOLD =
            EventWindow.getGenesisEventWindow().ancientThreshold();

    /** The recorded node whose intake the benchmark replays. */
    private RecordedNode recordedNode;

    /** The context the event intake of the current replay runs on. */
    private NodeContext context;

    /** The intake event counter of the current replay. It holds only the events the intake is expected to drop. */
    private DefaultIntakeEventCounter intakeEventCounter;

    /** Replays the recording into the intake of the current replay and records the latencies. */
    private PipelineTimer timer;

    /**
     * Records the network. This method is called once per trial.
     */
    @Setup(Level.Trial)
    public void recordNetwork() {
        recordedNode = RecordedNode.record();
    }

    /**
     * Builds a new node for the replay: a context, a counter holding the events the intake is expected to drop, the
     * intake as in production, and the timer; then starts the node and prepares fresh copies of the events. This
     * method is called once per invocation.
     */
    @Setup(Level.Invocation)
    public void prepareInvocation() {
        context = NodeContext.create(recordedNode.nodeId());

        intakeEventCounter = new DefaultIntakeEventCounter(recordedNode.roster());
        EXPECTED_DROPS.forEach((sender, drops) -> {
            for (int i = 0; i < drops; i++) {
                intakeEventCounter.eventEnteredIntakePipeline(sender);
            }
        });

        final DefaultEventIntakeModule intake = new DefaultEventIntakeModule();
        intake.initialize(
                context.model(),
                context.configuration(),
                context.metrics(),
                context.time(),
                createRosterWrapperHistory(ROUND_FIRST, recordedNode.roster()),
                intakeEventCounter,
                context.transactionLimits(),
                context.eventPipelineTracker());

        // The exit point must be attached before the wiring model starts.
        timer = PipelineTimer.builder(recordedNode.steps())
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
     * Checks that no pipeline thread threw, that the expected number of received events left the intake, and that the
     * intake dropped no fewer events from each node than expected; then stops the node. This method is called once per
     * invocation.
     */
    @TearDown(Level.Invocation)
    public void verifyInvocation() {
        context.exceptions().throwIfAny();
        if (timer.arrivals() != EXPECTED_ARRIVALS) {
            throw new IllegalStateException("Expected " + EXPECTED_ARRIVALS + " arrivals, but got " + timer.arrivals());
        }
        for (final NodeId nodeId : recordedNode.roster().nodeIds()) {
            if (intakeEventCounter.hasUnprocessedEvents(nodeId)) {
                throw new IllegalStateException("The intake dropped fewer events from " + nodeId + " than expected");
            }
        }
        context.stop();
    }
}
