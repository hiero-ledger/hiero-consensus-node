// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.main;

import static com.swirlds.logging.legacy.LogMarker.EXCEPTION;
import static com.swirlds.logging.legacy.LogMarker.STARTUP;
import static org.hiero.consensus.main.ConsensusModuleBuilder.createModule;

import com.swirlds.base.time.Time;
import com.swirlds.config.api.Configuration;
import com.swirlds.metrics.api.Metrics;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.lang.Thread.UncaughtExceptionHandler;
import java.security.SecureRandom;
import java.util.Map;
import java.util.concurrent.ForkJoinPool;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hiero.base.concurrent.ExecutorFactory;
import org.hiero.base.file.FileSystemManager;
import org.hiero.consensus.event.creator.EventCreatorModule;
import org.hiero.consensus.event.intake.EventIntakeModule;
import org.hiero.consensus.hashgraph.HashgraphModule;
import org.hiero.consensus.main.internal.ConsensusLayerImpl;
import org.hiero.consensus.main.model.NodeId;
import org.hiero.consensus.pces.PcesModule;
import org.hiero.consensus.status.monitor.StatusMonitorModule;
import org.hiero.consensus.wiring.framework.WiringConfig;
import org.hiero.consensus.wiring.framework.model.WiringModel;
import org.hiero.consensus.wiring.framework.model.WiringModelBuilder;

public class ConsensusLayerFactory {
    private static final Logger logger = LogManager.getLogger();

    private static final UncaughtExceptionHandler DEFAULT_UNCAUGHT_EXCEPTION_HANDLER =
            (t, e) -> logger.error(EXCEPTION.getMarker(), "Uncaught exception on thread {}: {}", t, e);

    @NonNull
    private final Configuration configuration;

    @NonNull
    private final FileSystemManager fileSystemManager;

    @NonNull
    final ModulesConfig modulesConfig;

    @NonNull
    private final Metrics metrics;

    @NonNull
    private final Time time;

    @NonNull
    private final NodeId selfId;

    @NonNull
    private final WiringModel wiringModel;

    @NonNull
    private final ExecutorFactory executorFactory;

    /**
     * Creates a new factory with the inputs provided by the execution layer.
     *
     * @param inputs inputs for the consensus layer
     */
    public ConsensusLayerFactory(@NonNull final ConsensusLayerInputs inputs) {
        this(inputs, null, null, Map.of());
    }

    /**
     * Creates a new factory with the inputs provided by the execution layer and the given overrides. This constructor
     * is intended for testing only.
     * <p>
     * In the future, this constructor will be made protected and used by test fixtures only.
     *
     * @param inputs               inputs for the consensus layer
     * @param wiringModel          the wiring model to use, or {@code null} to create a new one
     * @param secureRandom         the source of randomness to use, or {@code null} to use a strong {@link SecureRandom}
     * @param additionalProperties additional properties passed to the modules
     */
    public ConsensusLayerFactory(
            @NonNull final ConsensusLayerInputs inputs,
            @Nullable final WiringModel wiringModel,
            @Nullable final SecureRandom secureRandom,
            @NonNull final Map<String, Object> additionalProperties) {
        configuration = inputs.configuration();
        fileSystemManager = inputs.fileSystemManager();
        modulesConfig = configuration.getConfigData(ModulesConfig.class);
        metrics = inputs.metrics();
        time = inputs.time();
        selfId = inputs.selfId();
        executorFactory = ExecutorFactory.create("platform", null, DEFAULT_UNCAUGHT_EXCEPTION_HANDLER);
        this.wiringModel = initializeWiringModel(wiringModel);
    }

    /**
     * Constructs the consensus layer including all components. Modules are initialized but not started.
     *
     * @return the newly constructed consensus layer
     */
    @NonNull
    public ConsensusLayer create() {
        final StatusMonitorModule statusMonitorModule = createStatusMonitorModule();
        final PcesModule pcesModule = createModule(PcesModule.class, modulesConfig.pces());
        final EventIntakeModule eventIntakeModule = createModule(EventIntakeModule.class, modulesConfig.eventIntake());
        final EventCreatorModule eventCreatorModule =
                createModule(EventCreatorModule.class, modulesConfig.eventCreator());
        final HashgraphModule hashgraphModule = createModule(HashgraphModule.class, modulesConfig.hashgraph());
        return new ConsensusLayerImpl(
                configuration,
                selfId,
                fileSystemManager,
                eventIntakeModule,
                eventCreatorModule,
                hashgraphModule,
                pcesModule,
                statusMonitorModule);
    }

    @NonNull
    private StatusMonitorModule createStatusMonitorModule() {
        return new StatusMonitorModule(wiringModel, configuration, metrics, time, selfId);
    }

    @NonNull
    private WiringModel initializeWiringModel(@Nullable final WiringModel wiringModelOverride) {
        if (wiringModelOverride != null) {
            return wiringModelOverride;
        }
        final WiringConfig wiringConfig = configuration.getConfigData(WiringConfig.class);

        final int coreCount = Runtime.getRuntime().availableProcessors();
        final int parallelism = (int)
                Math.max(1, wiringConfig.defaultPoolMultiplier() * coreCount + wiringConfig.defaultPoolConstant());
        final ForkJoinPool defaultPool = executorFactory.createForkJoinPool(parallelism);
        logger.info(STARTUP.getMarker(), "Default platform pool parallelism: {}", parallelism);

        return WiringModelBuilder.create(metrics, time)
                .enableJvmAnchor()
                .withDefaultPool(defaultPool)
                .withWiringConfig(wiringConfig)
                .build();
    }
}
