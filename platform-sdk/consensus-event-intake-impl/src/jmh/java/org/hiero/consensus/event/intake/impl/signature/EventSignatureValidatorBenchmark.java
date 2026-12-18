// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.event.intake.impl.signature;

import static org.hiero.consensus.benchmark.tools.event.EmpiricalDistribution.constant;
import static org.hiero.consensus.benchmark.tools.event.EventShape.MAINNET;
import static org.hiero.consensus.main.model.ConsensusLayerConstants.ROUND_FIRST;
import static org.hiero.consensus.main.model.test.fixtures.WeightGenerators.GAUSSIAN;
import static org.hiero.consensus.model.test.fixtures.roster.RosterWrapperFactory.randomRosterWithKeys;
import static org.hiero.consensus.model.test.fixtures.roster.RosterWrapperHistoryFactory.createRosterWrapperHistory;

import com.swirlds.base.time.Time;
import com.swirlds.config.api.Configuration;
import com.swirlds.config.extensions.test.fixtures.TestConfigBuilder;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import org.hiero.base.crypto.CryptoUtils;
import org.hiero.base.crypto.SignatureVerifier;
import org.hiero.base.crypto.SigningSchema;
import org.hiero.consensus.benchmark.tools.event.EventShape;
import org.hiero.consensus.benchmark.tools.event.EventStreamGenerator;
import org.hiero.consensus.benchmark.tools.histogram.LappingLatencyHistogramRecorder;
import org.hiero.consensus.benchmark.tools.histogram.LatencyProfiler;
import org.hiero.consensus.event.DefaultIntakeEventCounter;
import org.hiero.consensus.metrics.config.MetricsConfig_;
import org.hiero.consensus.metrics.platform.DefaultMetricsProvider;
import org.hiero.consensus.model.event.PlatformEvent;
import org.hiero.consensus.model.roster.RosterWrapper;
import org.hiero.consensus.model.test.fixtures.roster.RosterWithKeys;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OperationsPerInvocation;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.Blackhole;

/**
 * Measures the latency of {@link DefaultEventSignatureValidator#validateSignature(PlatformEvent)}, which verifies the
 * signature of every event a node receives from its peers.
 *
 * <p>{@link EventStreamGenerator} generates and signs the events once per trial, from fixed seeds. Each has the shape of
 * the median mainnet event ({@link EventShape#MAINNET}), four other parents and no transactions, and is hashed with
 * SHA-256, as in production after the event cutover. Only the hash is signed, so the shape of the events does not
 * change the validator's work, and one shape is enough. Every invocation verifies the events as received anew
 * ({@link EventStreamGenerator#receive(List)}), with new buffers for their signatures and hashes: PBJ's {@code Bytes}
 * caches the memory segment that the Ed25519 verifier creates from it ({@code Bytes#toMemorySegment}), so verifying the
 * same objects again would skip work that a node does for every event it receives. All signatures are valid, as they are in production, and the validator uses the
 * production verifier, {@link CryptoUtils#verifySignature}, which creates a new
 * verifier for the creator's public key on every call. The validator's other collaborators are the production ones as
 * well: the platform metrics of {@link DefaultMetricsProvider}, started as on a node, and a
 * {@link DefaultIntakeEventCounter}. Only the metrics output is disabled, so that the benchmark opens no Prometheus port
 * and writes no CSV file.
 *
 * <p>One invocation validates all events. The primary score is the mean time per event. A
 * {@link LappingLatencyHistogramRecorder} also times every call, with one timestamp per call
 * ({@link LappingLatencyHistogramRecorder#lap()}), so each latency also contains the counting and the blackhole of the
 * previous call. {@link LatencyProfiler} reports the percentiles and the allocation per call.
 *
 * <p>Each invocation's setup ends with {@code System.gc()}, so usually no garbage collection falls into the measured
 * part. An invocation during whose measured part one does is discarded and replaced by the next invocation.
 *
 * <p>In the first 5 s of a fork, RSA's mean was about 6% higher than later, in every fork; Ed25519's mean showed no
 * warmup. A warmup iteration of 10 s, twice that time, keeps these slow calls out of the measured iterations.
 *
 * <p>Run with {@code -prof org.hiero.consensus.benchmark.tools.histogram.LatencyProfiler}.
 *
 * <h2>Calibration</h2>
 * <ul>
 *   <li>Date / commit: 2026-11-03, e5608e0366</li>
 *   <li>Machine: hl-cn-benchmark-lin, AS-2115GT-HNTR, AMD EPYC 9254 24-Core Processor, JDK 25.0.2, -XX:ActiveProcessorCount=12 -Xms2g -Xmx2g -XX:+AlwaysPreTouch</li>
 *   <li>Parameter sets: signingSchema=ED25519 / signingSchema=RSA</li>
 *   <li>Steady state after: 0 s / 5 s</li>
 *   <li>Noise (latency.mean, CV): 0.04% / 0.03% per 85 s iteration, 0.10% / 0.23% between forks, - / - between runs (1 of 1 / 1 of 1 runs quiet)</li>
 *   <li>Expected detectable regression: 0.20% / 0.45% (95 % CI half-width of one run)</li>
 *   <li>Samples per iteration: 1.7 M / 1.3 M; expected stable: mean, p50, p90, p99 / mean, p50, p90, p99</li>
 *   <li>Runtime: 3.0 / 3.7 min per parameter set</li>
 *   <li>Raw data: https://github.com/hiero-ledger/hiero-consensus-node/actions/runs/41684211774, https://github.com/hiero-ledger/hiero-consensus-node/actions/runs/41706902557</li>
 * </ul>
 */
@State(Scope.Thread)
@Fork(
        value = 1,
        jvmArgsAppend = {"-Xms2g", "-Xmx2g", "-XX:+AlwaysPreTouch"})
@Warmup(iterations = 1, time = 10)
@Measurement(iterations = 2, time = 85)
public class EventSignatureValidatorBenchmark {

    /** The seed of the random number generators. The same seed produces the same keys and events. */
    private static final long SEED = 0;

    /**
     * The number of nodes, and therefore of distinct public keys: 28, as in the other consensus-layer benchmarks. One
     * count is enough. In alternating local runs with 4, 10, and 30 nodes, the latency of Ed25519 did not change; with
     * RSA, 30 nodes had a p50 about 0.35% higher, a constant offset.
     */
    private static final int NUMBER_OF_NODES = 28;

    /** The number of events validated in one invocation. */
    private static final int NUMBER_OF_EVENTS = 10_000;

    /** The shape of the events: the median of each quantity of the mainnet shape. */
    private static final EventShape SHAPE = new EventShape(
            constant(MAINNET.otherParents().median()),
            constant(MAINNET.transactionsPerEvent().median()),
            constant(MAINNET.transactionSize().median()));

    /** The signing schema of the nodes' keys. */
    @Param({"ED25519", "RSA"})
    public SigningSchema signingSchema;

    /** The generated, signed events. */
    private List<PlatformEvent> generatedEvents;

    /** Fresh copies of the generated events, verified in the current invocation. */
    private List<PlatformEvent> events;

    /** The provider of the validator's metrics, running for the whole trial. */
    private DefaultMetricsProvider metricsProvider;

    /** The validator under test. */
    private DefaultEventSignatureValidator validator;

    /** The number of events the validator accepted in the current invocation. */
    private int acceptedEvents;

    /** The number of signatures the verifier verified in the current invocation. */
    private int verifiedSignatures;

    /** The latency recorder for the benchmark. */
    private LappingLatencyHistogramRecorder recorder;

    /**
     * Generates the keys and the signed events, and creates the validator. This method is called once per trial.
     */
    @Setup(Level.Trial)
    public void generateEvents() {
        final RosterWithKeys rosterWithKeys =
                randomRosterWithKeys(new Random(SEED), NUMBER_OF_NODES, GAUSSIAN, signingSchema);
        final RosterWrapper roster = rosterWithKeys.roster();
        generatedEvents = EventStreamGenerator.generateSignedEvents(
                SHAPE, roster, NUMBER_OF_EVENTS, SEED, rosterWithKeys.privateKeys());

        final Configuration configuration = new TestConfigBuilder()
                .withValue(MetricsConfig_.DISABLE_METRICS_OUTPUT, true)
                .getOrCreateConfig();
        metricsProvider = new DefaultMetricsProvider(configuration);
        final SignatureVerifier countingSignatureVerifier = (data, signature, publicKey) -> {
            verifiedSignatures++;
            return CryptoUtils.verifySignature(data, signature, publicKey);
        };
        validator = new DefaultEventSignatureValidator(
                metricsProvider.createPlatformMetrics(roster.nodeIdAtIndex(0)),
                Time.getCurrent(),
                countingSignatureVerifier,
                createRosterWrapperHistory(ROUND_FIRST, roster),
                new DefaultIntakeEventCounter(roster));
        metricsProvider.start();
    }

    /**
     * Stops the metrics provider. This method is called once per trial.
     */
    @TearDown(Level.Trial)
    public void stopMetrics() {
        metricsProvider.stop();
    }

    /**
     * Prepares the benchmark invocation. This method is called once per invocation.
     */
    @Setup(Level.Invocation)
    public void prepareInvocation() {
        events = EventStreamGenerator.receive(generatedEvents);
        acceptedEvents = 0;
        verifiedSignatures = 0;
        recorder = LatencyProfiler.lappingRecorder();

        // Collect the garbage of the setup and of the previous invocation now, so that it is not collected during the
        // measured calls.
        System.gc();
    }

    /**
     * Verifies that the validator accepted every event and verified every signature. This method is called once per
     * invocation.
     */
    @TearDown(Level.Invocation)
    public void verifyInvocation() {
        if (acceptedEvents != NUMBER_OF_EVENTS) {
            throw new IllegalStateException(
                    "Expected " + NUMBER_OF_EVENTS + " accepted events, but got " + acceptedEvents);
        }
        if (verifiedSignatures != NUMBER_OF_EVENTS) {
            throw new IllegalStateException(
                    "Expected " + NUMBER_OF_EVENTS + " verified signatures, but got " + verifiedSignatures);
        }
        events = null;
        recorder = null;
    }

    /**
     * Validates the signatures of all events and records the latency of each call.
     *
     * @param bh the blackhole to consume the results and prevent dead code elimination
     */
    @Benchmark
    @BenchmarkMode(Mode.AverageTime)
    @OutputTimeUnit(TimeUnit.MICROSECONDS)
    @OperationsPerInvocation(NUMBER_OF_EVENTS)
    public void validateSignatures(final Blackhole bh) {
        recorder.prepareToMeasure();
        recorder.startLaps();
        for (final PlatformEvent event : events) {
            final PlatformEvent validated = validator.validateSignature(event);
            // One timestamp per call: each latency also contains the bookkeeping of the previous call.
            recorder.lap();
            if (validated == event) {
                acceptedEvents++;
            }
            bh.consume(validated);
        }
        recorder.stopLaps();
        recorder.finalizeMeasurement();
    }
}
