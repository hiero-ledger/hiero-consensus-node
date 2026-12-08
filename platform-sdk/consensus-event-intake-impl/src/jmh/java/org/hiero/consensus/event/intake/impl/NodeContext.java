// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.event.intake.impl;

import static org.hiero.consensus.main.model.ConsensusLayerConstants.ROUND_FIRST;
import static org.hiero.consensus.model.test.fixtures.roster.RosterWrapperHistoryFactory.createRosterWrapperHistory;

import com.swirlds.base.time.Time;
import com.swirlds.config.api.Configuration;
import com.swirlds.config.extensions.test.fixtures.TestConfigBuilder;
import com.swirlds.metrics.api.Metrics;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.util.concurrent.Executors;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ScheduledExecutorService;
import org.hiero.base.concurrent.ExecutorFactory;
import org.hiero.consensus.benchmark.tools.pipeline.UncaughtExceptionCollector;
import org.hiero.consensus.event.DefaultIntakeEventCounter;
import org.hiero.consensus.event.IntakeEventCounter;
import org.hiero.consensus.main.model.NodeId;
import org.hiero.consensus.main.model.TransactionLimits;
import org.hiero.consensus.metrics.config.MetricsConfig;
import org.hiero.consensus.metrics.platform.DefaultPlatformMetrics;
import org.hiero.consensus.metrics.platform.MetricKeyRegistry;
import org.hiero.consensus.metrics.platform.PlatformMetricsFactoryImpl;
import org.hiero.consensus.metrics.statistics.EventPipelineTracker;
import org.hiero.consensus.model.roster.RosterWrapper;
import org.hiero.consensus.model.roster.RosterWrapperHistory;
import org.hiero.consensus.wiring.framework.WiringConfig;
import org.hiero.consensus.wiring.framework.model.WiringModel;
import org.hiero.consensus.wiring.framework.model.WiringModelBuilder;

/**
 * What the modules of a node run on, set up as in production: the default configuration, the production metrics
 * implementation ({@link DefaultPlatformMetrics}, not started), the system clock, the roster history, the event
 * pipeline tracker, the intake event counter, the transaction limits of the execution layer, and a wiring model on a
 * thread pool of the production size. The exceptions thrown on the pool's threads are collected, so that a benchmark
 * can fail on them.
 *
 * <p>A context lives for one replay: a benchmark creates one per replay, initializes its modules on it, attaches its
 * timer, calls {@link #start()}, and calls {@link #stop()} after the replay.
 */
final class NodeContext {

    /** The name of the thread group of the wiring model's threads, as in production. */
    private static final String THREAD_GROUP_NAME = "platform";

    /**
     * The transaction limits of the execution layer: Hedera's defaults of {@code nodeTransaction.maxBytes} and
     * {@code transaction.maxTransactionBytesPerEvent}.
     */
    private static final TransactionLimits TRANSACTION_LIMITS = new TransactionLimits(33_554_432, 33_554_432);

    @NonNull
    private final Configuration configuration;

    @NonNull
    private final DefaultPlatformMetrics metrics;

    @NonNull
    private final Time time;

    @NonNull
    private final RosterWrapperHistory rosterHistory;

    @Nullable
    private final EventPipelineTracker eventPipelineTracker;

    @NonNull
    private final IntakeEventCounter intakeEventCounter;

    @NonNull
    private final ScheduledExecutorService metricsExecutor;

    @NonNull
    private final ForkJoinPool pool;

    @NonNull
    private final WiringModel model;

    @NonNull
    private final UncaughtExceptionCollector exceptions;

    private NodeContext(
            @NonNull final Configuration configuration,
            @NonNull final DefaultPlatformMetrics metrics,
            @NonNull final Time time,
            @NonNull final RosterWrapperHistory rosterHistory,
            @Nullable final EventPipelineTracker eventPipelineTracker,
            @NonNull final IntakeEventCounter intakeEventCounter,
            @NonNull final ScheduledExecutorService metricsExecutor,
            @NonNull final ForkJoinPool pool,
            @NonNull final WiringModel model,
            @NonNull final UncaughtExceptionCollector exceptions) {
        this.configuration = configuration;
        this.metrics = metrics;
        this.time = time;
        this.rosterHistory = rosterHistory;
        this.eventPipelineTracker = eventPipelineTracker;
        this.intakeEventCounter = intakeEventCounter;
        this.metricsExecutor = metricsExecutor;
        this.pool = pool;
        this.model = model;
        this.exceptions = exceptions;
    }

    /**
     * Creates the context of a node. The wiring model is not started.
     *
     * @param selfId the ID of the node, which the metrics need
     * @param roster the nodes of the network, active from the first round
     * @return the context
     */
    @NonNull
    static NodeContext create(@NonNull final NodeId selfId, @NonNull final RosterWrapper roster) {
        final Configuration configuration = new TestConfigBuilder().getOrCreateConfig();

        final MetricsConfig metricsConfig = configuration.getConfigData(MetricsConfig.class);
        // The metrics require an executor; it stays idle, because the metrics are not started.
        final ScheduledExecutorService metricsExecutor = Executors.newSingleThreadScheduledExecutor();
        final DefaultPlatformMetrics metrics = new DefaultPlatformMetrics(
                selfId,
                new MetricKeyRegistry(),
                metricsExecutor,
                new PlatformMetricsFactoryImpl(metricsConfig),
                metricsConfig);
        final Time time = Time.getCurrent();
        final RosterWrapperHistory rosterHistory = createRosterWrapperHistory(ROUND_FIRST, roster);
        final EventPipelineTracker eventPipelineTracker = EventPipelineTracker.create(metrics, configuration, time);
        final IntakeEventCounter intakeEventCounter = new DefaultIntakeEventCounter(roster);

        final UncaughtExceptionCollector exceptions = new UncaughtExceptionCollector();
        final WiringConfig wiringConfig = configuration.getConfigData(WiringConfig.class);
        // This is the same formula for the parallelism as in production.
        final int parallelism = (int) Math.max(
                1,
                wiringConfig.defaultPoolMultiplier() * Runtime.getRuntime().availableProcessors()
                        + wiringConfig.defaultPoolConstant());
        final ForkJoinPool pool =
                ExecutorFactory.create(THREAD_GROUP_NAME, exceptions).createForkJoinPool(parallelism);
        final WiringModel model = WiringModelBuilder.create(metrics, time)
                .withDefaultPool(pool)
                .withWiringConfig(wiringConfig)
                .withUncaughtExceptionHandler(exceptions)
                .build();

        return new NodeContext(
                configuration,
                metrics,
                time,
                rosterHistory,
                eventPipelineTracker,
                intakeEventCounter,
                metricsExecutor,
                pool,
                model,
                exceptions);
    }

    /**
     * @return the default configuration
     */
    @NonNull
    Configuration configuration() {
        return configuration;
    }

    /**
     * @return the production metrics implementation, not started
     */
    @NonNull
    Metrics metrics() {
        return metrics;
    }

    /**
     * @return the system clock
     */
    @NonNull
    Time time() {
        return time;
    }

    /**
     * @return the roster history: the roster of the network, active from the first round
     */
    @NonNull
    RosterWrapperHistory rosterHistory() {
        return rosterHistory;
    }

    /**
     * @return the event pipeline tracker of the node, which every module registers its stage in, or {@code null} if
     * the configuration disables its metrics
     */
    @Nullable
    EventPipelineTracker eventPipelineTracker() {
        return eventPipelineTracker;
    }

    /**
     * @return the intake event counter of the node; it starts empty
     */
    @NonNull
    IntakeEventCounter intakeEventCounter() {
        return intakeEventCounter;
    }

    /**
     * @return the transaction limits of the execution layer
     */
    @NonNull
    TransactionLimits transactionLimits() {
        return TRANSACTION_LIMITS;
    }

    /**
     * @return the wiring model, not started until {@link #start()}
     */
    @NonNull
    WiringModel model() {
        return model;
    }

    /**
     * @return the collector of the exceptions thrown on the wiring model's threads
     */
    @NonNull
    UncaughtExceptionCollector exceptions() {
        return exceptions;
    }

    /**
     * Starts the wiring model.
     */
    void start() {
        model.start();
    }

    /**
     * Stops the wiring model, its thread pool, and the metrics executor.
     */
    void stop() {
        model.stop();
        pool.shutdownNow();
        metricsExecutor.shutdownNow();
    }
}
