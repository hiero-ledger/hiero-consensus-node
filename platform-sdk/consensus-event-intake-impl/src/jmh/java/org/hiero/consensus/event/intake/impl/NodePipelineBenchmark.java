// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.event.intake.impl;

import static org.hiero.consensus.main.ConsensusModuleBuilder.createModule;
import static org.hiero.consensus.wiring.framework.wires.SolderType.INJECT;

import edu.umd.cs.findbugs.annotations.NonNull;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.hiero.base.crypto.SigningSchema;
import org.hiero.base.file.FileSystemManager;
import org.hiero.base.file.FileUtils;
import org.hiero.consensus.benchmark.tools.histogram.LatencyProfiler;
import org.hiero.consensus.benchmark.tools.pipeline.PipelineTimer;
import org.hiero.consensus.hashgraph.HashgraphModule;
import org.hiero.consensus.io.SimpleRecycleBin;
import org.hiero.consensus.main.ModulesConfig;
import org.hiero.consensus.model.hashgraph.ConsensusRound;
import org.hiero.consensus.model.hashgraph.EventWindow;
import org.hiero.consensus.model.roster.RosterWrapper;
import org.hiero.consensus.pces.PcesModule;
import org.hiero.consensus.status.monitor.StatusMonitorModule;
import org.hiero.consensus.wiring.framework.wires.output.OutputWire;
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
 * Measures the latency of an event through one node, from the time gossip hands the event over until the consensus
 * engine has added it: through the event intake ({@link DefaultEventIntakeModule}), the preconsensus event stream
 * (PCES), which writes the event to disk, and the consensus engine. The latency includes the queues and handoffs
 * between these components and the engine's work per event, but not the wait for later events that decide the event's
 * round. The consensus engine runs on one sequential scheduler behind a concurrent intake, so it limits the whole path.
 *
 * <p>The benchmark records a simulated network of 28 nodes once per trial and replays what the first node got from
 * outside, at the recorded times: the events it received and the events the node created. A {@link PipelineTimer}
 * hands each of them to the intake at its due time, without waiting for earlier events to finish, so the latency
 * includes the time an event waits in the queues and for its parents. A replay at a higher rate would shorten that
 * waiting.
 *
 * <p>The components are wired as in production. PCES passes on the events it has written, and the engine passes on
 * every event it has added as a pre-consensus event; that output is the timer's exit point. The rounds the engine
 * decides go back to the intake and to PCES, whose event windows they move, so the windows arrive when this engine
 * decides them. The other consumers of the engine's output are not part of the node.
 *
 * <p>One invocation replays the whole recording: a replay. A replay starts with a new node: a new {@link NodeContext}
 * with new components and a new, empty PCES directory, built in the per-invocation setup and stopped after the
 * replay. The steps before the recorded time of the first event window that moves the ancient threshold fill the
 * components, so that they are measured in a state like that of a long run; their latencies are not recorded. From
 * then on, the latency of every received event is recorded. The node's own events enter after the intake's hasher; they
 * are replayed, but their latencies are not recorded.
 *
 * <p>In production, gossip counts every event it hands to the intake in the intake event counter; the benchmark counts
 * every received event of a replay before the replay starts, so that the counting is not measured.
 *
 * <p>After every replay, the benchmark checks that no pipeline thread threw, that the expected number of received
 * events left the engine, and that the engine decided the expected number of rounds. The recording runs the event
 * creator and the consensus code, so a change to them can change the events and these numbers; the expected numbers
 * then change in the same pull request.
 *
 * <p>{@link LatencyProfiler} reports the latencies and the bytes allocated per recorded event: run the benchmark with
 * {@code -prof} and the profiler's class name. JMH's primary score is the time of a replay, which the recording fixes.
 *
 * <p>A replay takes about 3.5 minutes, longer than the 1 s of an iteration, so every iteration is one replay. The young
 * generation holds what a replay allocates, about 3.4 GB, so that no garbage collection falls into a replay. Its size
 * is fixed: G1 otherwise sizes it by the pause times of the collections during the recording, and in some forks it left
 * too little for a replay. The rest of the heap holds the live set of the recording, about 1 GB.
 *
 * <p>The replays of a fork vary more than the forks do: 1.33% against 0.56%. Only the number of measured replays
 * lowers that noise, so a fork measures two replays, and five forks are the fewest whose noise reaches the target.
 * Each further fork records the network again. The first replay is already steady, so no replay is warmed up.
 *
 * <h2>Calibration</h2>
 * <ul>
 *   <li>Date / commit: 2026-12-14, 9979d25117</li>
 *   <li>Machine: hl-cn-benchmark-lin, AS-2115GT-HNTR, AMD EPYC 9254 24-Core Processor, JDK 25.0.2, -XX:ActiveProcessorCount=12 -Xms8g -Xmx8g -Xmn6g -XX:+AlwaysPreTouch</li>
 *   <li>Parameter sets: NodePipelineBenchmark.node</li>
 *   <li>Steady state after: 0 s</li>
 *   <li>Noise (latency.mean, CV): 1.33% per 1 s iteration, 0.56% between forks, - between runs (1 of 1 runs quiet)</li>
 *   <li>Expected detectable regression: 0.96% (95 % CI half-width of one run)</li>
 *   <li>Samples per iteration: 106 k; expected stable: mean, p50, p90, p99, p99.9, max; unmeasured: p99.99</li>
 *   <li>Runtime: 61.6 min per parameter set</li>
 *   <li>Raw data: https://github.com/hiero-ledger/hiero-consensus-node/actions/runs/49240974624, https://github.com/hiero-ledger/hiero-consensus-node/actions/runs/49306042218</li>
 * </ul>
 */
@State(Scope.Thread)
@Fork(
        value = 5,
        jvmArgsAppend = {"-Xms8g", "-Xmx8g", "-Xmn6g", "-XX:+AlwaysPreTouch"})
@Warmup(iterations = 0)
@Measurement(iterations = 2, time = 1)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
public class NodePipelineBenchmark {

    /** The seed of the simulation. The same seed produces the same events. */
    private static final long SEED = 0;

    /** The number of nodes in the simulated network. */
    private static final int NUMBER_OF_NODES = 28;

    /** The number of events the recorded node releases from its orphan buffer, its own included. */
    private static final int NUMBER_OF_EVENTS = 115_000;

    /** The number of received events whose latencies a replay records. */
    private static final int EXPECTED_NUM_CONSENSUS_EVENTS = 105_556;

    /** The number of rounds the engine decides in a replay. */
    private static final long EXPECTED_DECIDED_ROUNDS = 672;

    /** The ancient threshold of the genesis event window; the first window above it starts the measurement. */
    private static final long GENESIS_ANCIENT_THRESHOLD =
            EventWindow.getGenesisEventWindow().ancientThreshold();

    /** The round of a genesis state, from which a new node's PCES starts. */
    private static final long GENESIS_STATE_ROUND = 0L;

    /** The recording that is going to be replayed. It is recorded once per trial. */
    private NodeRecording nodeRecording;

    /** The roster of the recording. */
    private RosterWrapper roster;

    /** The recorded time of the first event window that moves the ancient threshold; the measurement starts there. */
    private Instant measurementStart;

    /** The context the node of the current replay runs on. */
    private NodeContext context;

    /** The event intake of the current replay. */
    private DefaultEventIntakeModule intake;

    /** The PCES of the current replay. */
    private PcesModule pces;

    /** The consensus engine of the current replay. */
    private HashgraphModule hashgraph;

    /** The directory of the PCES files of the current replay. */
    private Path pcesDirectory;

    /** The number of rounds the engine has decided in the current replay. */
    private AtomicLong numDecidedRounds;

    /** Replays the recording into the node of the current replay and records the latencies. */
    private PipelineTimer timer;

    /**
     * Records the network and finds the time at which the measurement starts. This method is called once per trial.
     */
    @Setup(Level.Trial)
    public void recordNetwork() {
        final Recording recording = FalconRecorder.record(RecordingSpec.builder(NUMBER_OF_NODES, SEED, NUMBER_OF_EVENTS)
                .signingSchema(SigningSchema.RSA)
                .build());
        nodeRecording = recording.nodes().getFirst();
        roster = recording.roster();
        measurementStart =
                firstWindowMovingAncientThreshold(nodeRecording.steps()).time();
    }

    /**
     * Builds a new node for the replay: a context, the intake, PCES, and the consensus engine as in production, and the
     * timer; counts the received events of the replay as gossip would; then starts the node and prepares fresh copies
     * of the events. This method is called once per invocation.
     */
    @Setup(Level.Invocation)
    public void prepareInvocation() throws IOException {
        context = NodeContext.create(nodeRecording.nodeId(), roster);

        for (final Step step : nodeRecording.steps()) {
            if (step instanceof final Received received) {
                context.intakeEventCounter().eventEnteredIntakePipeline(received.sender());
            }
        }

        intake = new DefaultEventIntakeModule();
        intake.initialize(
                context.model(),
                context.configuration(),
                context.metrics(),
                context.time(),
                context.rosterHistory(),
                context.intakeEventCounter(),
                context.transactionLimits(),
                context.eventPipelineTracker());

        // PCES reports its replay of the files on disk to the status monitor, so it needs one.
        final StatusMonitorModule statusMonitor = new StatusMonitorModule(
                context.model(), context.configuration(), context.metrics(), context.time(), nodeRecording.nodeId());
        pcesDirectory = Files.createTempDirectory("NodePipelineBenchmark");
        // PCES and the engine are loaded as in production: their implementations are not exported to this module.
        final ModulesConfig modulesConfig = context.configuration().getConfigData(ModulesConfig.class);
        pces = createModule(PcesModule.class, modulesConfig.pces());
        pces.initialize(
                context.model(),
                context.configuration(),
                context.metrics(),
                context.time(),
                nodeRecording.nodeId(),
                new SimpleRecycleBin(),
                new FileSystemManager(pcesDirectory),
                GENESIS_STATE_ROUND,
                this::flush,
                statusMonitor,
                () -> {},
                context.eventPipelineTracker());

        // Falcon's recording ran the engine without a freeze period and without a transaction offset.
        hashgraph = createModule(HashgraphModule.class, modulesConfig.hashgraph());
        hashgraph.initialize(
                context.model(),
                context.configuration(),
                context.metrics(),
                context.time(),
                roster,
                nodeRecording.nodeId(),
                timestamp -> false,
                context.eventPipelineTracker(),
                0L);

        intake.validatedEventsOutputWire().solderTo(pces.eventsToWriteInputWire());
        pces.writtenEventsOutputWire().solderTo(hashgraph.eventInputWire());
        final OutputWire<ConsensusRound> rounds = hashgraph.consensusRoundOutputWire();
        rounds.solderTo(intake.consensusRoundInputWire(), INJECT);
        rounds.solderTo(pces.consensusRoundInputWire(), INJECT);
        numDecidedRounds = new AtomicLong();
        rounds.solderForMonitoring(round -> numDecidedRounds.incrementAndGet());

        // The exit point must be attached before the wiring model starts.
        timer = PipelineTimer.builder(nodeRecording.steps())
                .entryPoint(Received.class, Received::event, intake.unhashedEventsInputWire())
                .entryPoint(
                        CreationAttempt.class, CreationAttempt::created, intake.nonValidatedEventsInputWire(), INJECT)
                .exitPoint(hashgraph.preconsensusEventOutputWire(), step -> step instanceof Received)
                .measureFrom(step -> !step.time().isBefore(measurementStart))
                .drain(this::drain)
                .build();
        context.start();

        // The directory is empty, so PCES has nothing to replay; afterwards it writes the events it gets.
        pces.replayPcesEvents(GENESIS_ANCIENT_THRESHOLD, GENESIS_STATE_ROUND);

        timer.prepare();

        // Collect the garbage of the setup and of the previous invocation now, so that it is not collected during the
        // replay.
        System.gc();
    }

    /**
     * Replays the recording into the node, each step at its due time.
     */
    @Benchmark
    public void node() {
        timer.replay();
    }

    /**
     * Checks that no pipeline thread threw, that the expected number of received events left the engine, and that the
     * engine decided the expected number of rounds; then stops the node and deletes its PCES files. This method is
     * called once per invocation.
     */
    @TearDown(Level.Invocation)
    public void verifyInvocation() throws IOException {
        context.exceptions().throwIfAny();
        if (timer.arrivals() != EXPECTED_NUM_CONSENSUS_EVENTS) {
            throw new IllegalStateException(
                    "Expected " + EXPECTED_NUM_CONSENSUS_EVENTS + " arrivals, but got " + timer.arrivals());
        }
        if (numDecidedRounds.get() != EXPECTED_DECIDED_ROUNDS) {
            throw new IllegalStateException(
                    "Expected " + EXPECTED_DECIDED_ROUNDS + " decided rounds, but got " + numDecidedRounds.get());
        }
        context.stop();
        pces.destroy();
        FileUtils.deleteDirectory(pcesDirectory);
    }

    /**
     * Flushes the components in the order of the data flow, as production does.
     */
    private void flush() {
        intake.flush();
        pces.flush();
        hashgraph.flush();
    }

    /**
     * Flushes the components until the engine decides no new round. A decided round sends its event window back to the
     * intake and to PCES, and a new window can release events that waited in the intake's orphan buffer, which then
     * reach the engine.
     */
    private void drain() {
        long roundsBeforeFlush;
        do {
            roundsBeforeFlush = numDecidedRounds.get();
            flush();
        } while (numDecidedRounds.get() != roundsBeforeFlush);
    }

    /**
     * Finds the first recorded event window that moves the ancient threshold above that of genesis.
     */
    @NonNull
    private static NewEventWindow firstWindowMovingAncientThreshold(@NonNull final List<Step> steps) {
        for (final Step step : steps) {
            if (step instanceof final NewEventWindow newWindow
                    && newWindow.window().ancientThreshold() > GENESIS_ANCIENT_THRESHOLD) {
                return newWindow;
            }
        }
        throw new IllegalStateException("The recording has no event window that moves the ancient threshold");
    }
}
