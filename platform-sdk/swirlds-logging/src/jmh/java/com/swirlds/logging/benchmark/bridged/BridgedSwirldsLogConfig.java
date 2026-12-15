// SPDX-License-Identifier: Apache-2.0
package com.swirlds.logging.benchmark.bridged;

import com.swirlds.config.api.Configuration;
import com.swirlds.config.api.ConfigurationBuilder;
import com.swirlds.logging.api.internal.LoggingSystem;
import com.swirlds.logging.api.internal.configuration.ConfigLevelConverter;
import com.swirlds.logging.api.internal.configuration.MarkerStateConverter;
import com.swirlds.logging.benchmark.config.LoggingBenchmarkConfig;
import com.swirlds.logging.benchmark.util.ConfigManagement;
import edu.umd.cs.findbugs.annotations.NonNull;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Convenience methods for configuring swirlds-logging logger
 */
public class BridgedSwirldsLogConfig implements LoggingBenchmarkConfig<LoggingSystem> {

    /**
     * The class of the log4j loggers that the bridge creates. The package of the class is not exported, so the class
     * is named here.
     */
    private static final String BRIDGE_LOGGER_CLASS = "com.swirlds.logging.log4j.factory.BaseLogger";

    /**
     * Returns the log4j logger with the given name. The logging system of the benchmark must be configured first,
     * because the bridge binds a logger to the logging system that is installed when the logger is created.
     *
     * @param name the name of the logger
     * @return the logger of the bridge
     * @throws IllegalStateException if log4j does not use the bridge. The benchmark would then measure another
     *                               logging implementation.
     */
    @NonNull
    public static Logger getBridgedLogger(@NonNull final String name) {
        final Logger logger = LogManager.getLogger(name);
        if (!BRIDGE_LOGGER_CLASS.equals(logger.getClass().getName())) {
            throw new IllegalStateException("Expected a logger of the bridge (%s), but log4j created a %s"
                    .formatted(BRIDGE_LOGGER_CLASS, logger.getClass().getName()));
        }
        return logger;
    }

    /**
     * {@inheritDoc}
     * @param logFile
     */
    public @NonNull LoggingSystem configureFileLogging(final String logFile) {
        final Configuration configuration = ConfigurationBuilder.create()
                .withConverter(new ConfigLevelConverter())
                .withConverter(new MarkerStateConverter())
                .withValue("logging.level", "trace")
                .withValue("logging.handler.file.type", "file")
                .withValue("logging.handler.file.enabled", "true")
                .withValue("logging.handler.file.formatTimestamp", ConfigManagement.formatTimestamp() + "")
                .withValue("logging.handler.file.level", "trace")
                .withValue("logging.handler.file.file", logFile)
                .withValue("logging.handler.file.file-rolling.maxFileSize", "500MB")
                .withValue("logging.handler.file.file-rolling.maxFiles", "1")
                .withValue("logging.provider.log4j.enabled", "true")
                .build();

        return configure(configuration);
    }

    /**
     * {@inheritDoc}
     */
    public @NonNull LoggingSystem configureConsoleLogging() {
        final Configuration configuration = ConfigurationBuilder.create()
                .withConverter(new ConfigLevelConverter())
                .withConverter(new MarkerStateConverter())
                .withValue("logging.level", "trace")
                .withValue("logging.handler.console.type", "console")
                .withValue("logging.handler.console.enabled", "true")
                .withValue("logging.handler.console.formatTimestamp", ConfigManagement.formatTimestamp() + "")
                .withValue("logging.handler.console.level", "trace")
                .withValue("logging.provider.log4j.enabled", "true")
                .build();

        return configure(configuration);
    }

    /**
     * {@inheritDoc}
     * @param logFile
     */
    public @NonNull LoggingSystem configureFileAndConsoleLogging(final String logFile) {
        final Configuration configuration = ConfigurationBuilder.create()
                .withConverter(new ConfigLevelConverter())
                .withConverter(new MarkerStateConverter())
                .withValue("logging.level", "trace")
                .withValue("logging.handler.file.type", "file")
                .withValue("logging.handler.file.enabled", "true")
                .withValue("logging.handler.file.formatTimestamp", ConfigManagement.formatTimestamp() + "")
                .withValue("logging.handler.file.level", "trace")
                .withValue("logging.handler.file.file", logFile)
                .withValue("logging.handler.console.type", "console")
                .withValue("logging.handler.console.enabled", "true")
                .withValue("logging.handler.console.formatTimestamp", ConfigManagement.formatTimestamp() + "")
                .withValue("logging.handler.file.file-rolling.maxFileSize", "30MB")
                .withValue("logging.handler.file.file-rolling.maxFiles", "1")
                .withValue("logging.handler.console.level", "trace")
                .withValue("logging.provider.log4j.enabled", "true")
                .build();

        return configure(configuration);
    }

    @NonNull
    private LoggingSystem configure(@NonNull final Configuration configuration) {
        LoggingSystem loggingSystem = new LoggingSystem(configuration);
        loggingSystem.installHandlers();
        loggingSystem.installProviders();
        return loggingSystem;
    }
}
