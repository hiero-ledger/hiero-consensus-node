// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.event.intake;

import static org.hiero.consensus.model.test.fixtures.roster.RosterWrapperHistoryFactory.createRosterWrapperHistory;

import com.swirlds.base.time.Time;
import com.swirlds.config.api.Configuration;
import com.swirlds.config.extensions.test.fixtures.TestConfigBuilder;
import com.swirlds.metrics.api.Metrics;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.ServiceLoader;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.hiero.base.concurrent.ExecutorFactory;
import org.hiero.base.crypto.SigningSchema;
import org.hiero.consensus.event.NoOpIntakeEventCounter;
import org.hiero.consensus.fakes.noop.NoOpMetrics;
import org.hiero.consensus.hashgraph.impl.test.fixtures.event.generator.GeneratorEventGraphSource;
import org.hiero.consensus.hashgraph.impl.test.fixtures.event.generator.GeneratorEventGraphSourceBuilder;
import org.hiero.consensus.main.model.TransactionLimits;
import org.hiero.consensus.main.model.test.fixtures.WeightGenerators;
import org.hiero.consensus.metrics.config.ConsensusLayerMetricsConfig_;
import org.hiero.consensus.metrics.statistics.EventPipelineTracker;
import org.hiero.consensus.model.event.PlatformEvent;
import org.hiero.consensus.model.roster.RosterWrapperHistory;
import org.hiero.consensus.model.test.fixtures.event.EventCounter;
import org.hiero.consensus.model.test.fixtures.roster.RosterWithKeys;
import org.hiero.consensus.model.test.fixtures.roster.RosterWrapperFactory;
import org.hiero.consensus.wiring.framework.WiringConfig;
import org.hiero.consensus.wiring.framework.model.WiringModel;
import org.hiero.consensus.wiring.framework.model.WiringModelBuilder;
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

/**
 * A JMH benchmark that measures the throughput of the event intake pipeline.
 * Uses {@link ServiceLoader} to discover {@link EventIntakeModule} implementations,
 * selected via the {@code intakeModule} parameter. This allows comparing different
 * implementations (e.g. default vs concurrent) from a single benchmark.
 *
 * <p>Events are generated using a {@link GeneratorEventGraphSource} with real cryptographic
 * signatures, submitted to the intake module, and the benchmark waits until all events have
 * been validated and emitted.
 */
@State(Scope.Thread)
@Fork(value = 1)
@Warmup(iterations = 1, time = 5)
@Measurement(iterations = 3, time = 10)
public class IntakeBenchmark {
    /** The number of events to generate and process per benchmark invocation. */
    private static final int NUMBER_OF_EVENTS = 10_000;
    /** The random seed used for deterministic event generation. */
    private static final long SEED = 0;

    /**
     * Simple class name of the {@link EventIntakeModule} implementation to benchmark.
     * Must match one of the implementations discovered by {@link ServiceLoader}.
     */
    @Param({"DefaultEventIntakeModule", "ConcurrentEventIntakeModule"})
    public String intakeModule;

    /** The number of nodes in the simulated network. */
    @Param({"4"})
    public int numNodes;

    /** The number of threads in the {@link ForkJoinPool} used by the wiring model. */
    @Param({"10"})
    public int numberOfThreads;

    @Param({"RSA", "ED25519"})
    public SigningSchema signingSchema;

    @Param({"0.5"})
    public double duplicateRate;

    @Param({"100"})
    public int shuffleBatchSize;

    private List<PlatformEvent> events;
    private EventIntakeModule intake;
    private EventCounter counter;
    private ForkJoinPool threadPool;
    private WiringModel model;

    @Setup(Level.Trial)
    public void beforeBenchmark() {
        threadPool = ExecutorFactory.create("JMH", IntakeBenchmark::uncaughtException)
                .createForkJoinPool(numberOfThreads);
    }

    @TearDown(Level.Trial)
    public void afterBenchmark() {
        threadPool.shutdown();
    }

    @Setup(Level.Invocation)
    public void beforeInvocation() {
        final Configuration configuration = new TestConfigBuilder()
                .withValue(ConsensusLayerMetricsConfig_.LATENCY_ENABLED, false)
                .getOrCreateConfig();
        final Metrics metrics = new NoOpMetrics();
        final Time time = Time.getCurrent();
        final RosterWithKeys rosterWithKeys = RosterWrapperFactory.randomRosterWithKeys(
                new Random(SEED), numNodes, WeightGenerators.GAUSSIAN, signingSchema);
        final GeneratorEventGraphSource generator = GeneratorEventGraphSourceBuilder.builder()
                .rosterWithKeys(rosterWithKeys)
                .maxOtherParents(1)
                .seed(SEED)
                .realSignatures(true)
                .build();
        final List<PlatformEvent> uniqueEvents = generator.nextEvents(NUMBER_OF_EVENTS);
        events = shuffleBatches(injectDuplicates(uniqueEvents));

        model = WiringModelBuilder.create(metrics, time)
                .enableJvmAnchor()
                .withDefaultPool(threadPool)
                .withWiringConfig(configuration.getConfigData(WiringConfig.class))
                .build();
        final RosterWrapperHistory rosterHistory = createRosterWrapperHistory(0L, rosterWithKeys.roster());

        intake = createIntakeModule(intakeModule);
        intake.initialize(
                model,
                configuration,
                metrics,
                time,
                rosterHistory,
                new NoOpIntakeEventCounter(),
                new TransactionLimits(1000, 1000),
                EventPipelineTracker.create(metrics, configuration, time));
        counter = new EventCounter(NUMBER_OF_EVENTS);
        intake.validatedEventsOutputWire().solderForMonitoring(counter);
        intake.unhashedEventsInputWire();
        model.start();
    }

    @TearDown(Level.Invocation)
    public void tearDown() {
        model.stop();
    }

    @Benchmark
    @BenchmarkMode(Mode.Throughput)
    @OutputTimeUnit(TimeUnit.SECONDS)
    @OperationsPerInvocation(NUMBER_OF_EVENTS)
    public void intake() {
        for (final PlatformEvent event : events) {
            intake.unhashedEventsInputWire().put(event);
        }
        counter.waitForAllEvents(5);
    }

    /**
     * Discovers all {@link EventIntakeModule} implementations via {@link ServiceLoader} and
     * returns a new instance of the one whose simple class name matches the given parameter.
     */
    private static EventIntakeModule createIntakeModule(@NonNull final String simpleClassName) {
        final List<ServiceLoader.Provider<EventIntakeModule>> providers =
                ServiceLoader.load(EventIntakeModule.class).stream().toList();

        for (final ServiceLoader.Provider<EventIntakeModule> provider : providers) {
            if (provider.type().getSimpleName().equals(simpleClassName)) {
                return provider.get();
            }
        }

        final String available =
                providers.stream().map(p -> p.type().getSimpleName()).collect(Collectors.joining(", "));
        throw new IllegalArgumentException(
                "No EventIntakeModule found with name '%s'. Available: [%s]".formatted(simpleClassName, available));
    }

    private <T> List<T> injectDuplicates(@NonNull final List<T> list) {
        final Random random = new Random(SEED);
        if (duplicateRate <= 0.0) {
            return list;
        }
        final List<T> result = new ArrayList<>();
        for (final T event : list) {
            result.add(event);
            if (random.nextDouble() < duplicateRate) {
                result.add(event);
            }
        }
        return result;
    }

    private <T> List<T> shuffleBatches(@NonNull final List<T> events) {
        if (shuffleBatchSize <= 1) {
            return events;
        }
        final List<T> result = new ArrayList<>(events.size());
        final Random random = new Random(SEED);
        for (int i = 0; i < events.size(); i += shuffleBatchSize) {
            final int end = Math.min(i + shuffleBatchSize, events.size());
            final List<T> batch = events.subList(i, end);
            Collections.shuffle(batch, random);
            result.addAll(batch);
        }
        return result;
    }

    private static void uncaughtException(final Thread t, final Throwable e) {
        System.out.printf("Uncaught exception in thread %s: %s%n", t.getName(), e.getMessage());
        e.printStackTrace();
    }
}
