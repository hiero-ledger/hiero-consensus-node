// SPDX-License-Identifier: Apache-2.0
package com.swirlds.logging.api.internal;

import com.swirlds.base.internal.BaseExecutorFactory;
import com.swirlds.config.api.Configuration;
import com.swirlds.config.api.ConfigurationBuilder;
import com.swirlds.config.api.source.ConfigSource;
import com.swirlds.config.extensions.sources.PropertyFileConfigSource;
import com.swirlds.logging.api.Level;
import com.swirlds.logging.api.Logger;
import com.swirlds.logging.api.extensions.emergency.EmergencyLogger;
import com.swirlds.logging.api.extensions.emergency.EmergencyLoggerProvider;
import com.swirlds.logging.api.extensions.handler.LogHandler;
import com.swirlds.logging.api.internal.configuration.ConfigLevelConverter;
import com.swirlds.logging.api.internal.configuration.InternalLoggingConfig;
import com.swirlds.logging.api.internal.configuration.MarkerStateConverter;
import com.swirlds.logging.api.internal.emergency.EmergencyLoggerImpl;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The default logging system is a singleton that is used as the logging system. It acts as a wrapper around a single
 * {@link LoggingSystem} instance. In theory, it is possible to have multiple logging systems, but in practice at runtime
 * this is the only one that should be used. A custom {@link LoggingSystem} instance can for example be created for
 * tests or benchmarks.
 */
public class DefaultLoggingSystem {
    private static final String ENV_PROPERTY_LOG_PATH = "LOG_CONFIG_PATH";

    /**
     * The emergency logger.
     */
    private static final EmergencyLogger EMERGENCY_LOGGER = EmergencyLoggerProvider.getEmergencyLogger();

    /**
     * The singleton instance holder for a more flexible singleton instantiation.
     */
    private static final class InstanceHolder {

        /**
         * The real singleton instance.
         */
        private static final DefaultLoggingSystem INSTANCE = new DefaultLoggingSystem();
    }

    /**
     * Flag that defines if the logging system has been initialized.
     */
    private final AtomicBoolean initialized = new AtomicBoolean(false);

    /**
     * The logging system that is internally used.
     */
    private final LoggingSystem internalLoggingSystem;

    /**
     * The failure that the startup or the last reload reported, {@code null} if it reported none.
     */
    private final AtomicReference<String> lastReloadFailure = new AtomicReference<>();

    /**
     * The default constructor.
     */
    private DefaultLoggingSystem() {
        try {
            final Configuration configuration = createConfiguration(configFilePath(), lastReloadFailure);
            this.internalLoggingSystem = new LoggingSystem(configuration);
            this.internalLoggingSystem.installHandlers();
            this.internalLoggingSystem.installProviders();

            EmergencyLoggerImpl.getInstance().publishLoggedEvents().stream()
                    .map(event -> this.internalLoggingSystem
                            .getLogEventFactory()
                            .createLogEvent(
                                    event.level(),
                                    "EMERGENCY-LOGGER-QUEUE",
                                    event.threadName(),
                                    event.timestamp(),
                                    event.message(),
                                    event.throwable(),
                                    event.marker(),
                                    event.context()))
                    .forEach(internalLoggingSystem::accept);
            initialized.set(true);

            final InternalLoggingConfig loggingConfig = configuration.getConfigData(InternalLoggingConfig.class);
            final long millis = Optional.ofNullable(loggingConfig.reloadConfigPeriod())
                    .orElse(Duration.ofSeconds(10))
                    .toMillis();
            BaseExecutorFactory.getInstance()
                    .scheduleAtFixedRate(this::updateConfiguration, 0, millis, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            EMERGENCY_LOGGER.log(Level.ERROR, "Unable to initialize logging system", e);
            throw e;
        }
    }

    private void updateConfiguration() {
        reload(configFilePath(), this.internalLoggingSystem, lastReloadFailure);
    }

    /**
     * Reloads the configuration from the given file and applies it to the given logging system, including its
     * handlers. A missing file changes nothing. A file that can not be read or that has a malformed value changes
     * nothing either: the current configuration stays active, and the failure is reported to the emergency logger. The
     * reload runs every few seconds, so the same failure is reported once and not on every run.
     *
     * @param configFilePath the path of the configuration file
     * @param loggingSystem  the logging system to update
     * @param lastFailure    the failure that the startup or the last reload reported, {@code null} if it reported
     *                       none
     */
    static void reload(
            @NonNull final Path configFilePath,
            @NonNull final LoggingSystem loggingSystem,
            @NonNull final AtomicReference<String> lastFailure) {
        try {
            reloadConfiguration(configFilePath).ifPresent(loggingSystem::update);
            lastFailure.set(null);
        } catch (final IOException | RuntimeException e) {
            final String failure = describe(e);
            if (!failure.equals(lastFailure.getAndSet(failure))) {
                EMERGENCY_LOGGER.log(
                        Level.WARN,
                        "Unable to reload logging configuration from path: '%s'. Keeping the current configuration."
                                .formatted(configFilePath),
                        e);
            }
        }
    }

    /**
     * Returns the description of the given throwable and of all its causes. It names the property and the malformed
     * value.
     *
     * @param throwable the throwable
     * @return the description
     */
    @NonNull
    private static String describe(@NonNull final Throwable throwable) {
        final StringBuilder description = new StringBuilder();
        for (Throwable current = throwable; current != null; current = current.getCause()) {
            description.append(current).append(System.lineSeparator());
        }
        return description.toString();
    }

    /**
     * Loads the configuration for the periodic reload. This never waits for the file. The reload runs on the single
     * thread of the shared scheduler, and waiting there keeps that thread from its other tasks, such as flushing the
     * handlers.
     *
     * @param configFilePath the path of the configuration file
     * @return the configuration, or an empty optional if the file is missing
     * @throws IOException if the file can not be read
     */
    @NonNull
    static Optional<Configuration> reloadConfiguration(@NonNull final Path configFilePath) throws IOException {
        if (!Files.exists(configFilePath)) {
            return Optional.empty();
        }
        return Optional.of(loadConfiguration(configFilePath));
    }

    @NonNull
    private static Path configFilePath() {
        final String logConfigPath = System.getenv(ENV_PROPERTY_LOG_PATH);
        return Optional.ofNullable(logConfigPath).map(Path::of).orElseGet(() -> Path.of("log.properties"));
    }

    @NonNull
    private static Configuration loadConfiguration(@NonNull final Path configFilePath) throws IOException {
        final ConfigSource configSource = new PropertyFileConfigSource(configFilePath);
        return ConfigurationBuilder.create()
                .withSource(configSource)
                .withConfigDataType(InternalLoggingConfig.class)
                .withConverter(new MarkerStateConverter())
                .withConverter(new ConfigLevelConverter())
                .build();
    }

    /**
     * Loads the configuration at startup. If the file is missing, can not be read or has a malformed value, this is
     * reported to the emergency logger and the default configuration is used. The failure of a file that can not be
     * read or has a malformed value counts as reported, so the reload does not report it again.
     * <p>
     * The startup does not wait for a file that is not there yet, for example on a volume that is mounted late. The
     * periodic reload applies such a file, including its handlers, as soon as it appears.
     *
     * @param configFilePath the path of the configuration file
     * @param lastFailure    takes the failure that this method reported, for the reload
     * @return the configuration of the file, or the default configuration
     */
    @NonNull
    static Configuration createConfiguration(
            @NonNull final Path configFilePath, @NonNull final AtomicReference<String> lastFailure) {
        final String message = "Unable to load logging configuration from path: '%s'. Using default configuration."
                .formatted(configFilePath);
        try {
            if (!Files.exists(configFilePath)) {
                throw new FileNotFoundException("File not found: " + configFilePath);
            }

            final Configuration configuration = loadConfiguration(configFilePath);
            LoggingSystem.validate(configuration);
            return configuration;
        } catch (final FileNotFoundException e) {
            // Running without a configuration file is a normal case, so no stack trace
            EMERGENCY_LOGGER.log(Level.WARN, message);
        } catch (final IOException | RuntimeException e) {
            lastFailure.set(describe(e));
            EMERGENCY_LOGGER.log(Level.WARN, message, e);
        }
        return ConfigurationBuilder.create()
                .withConfigDataType(InternalLoggingConfig.class)
                .build();
    }

    /**
     * Returns the singleton instance.
     *
     * @return The singleton instance.
     */
    @NonNull
    public static DefaultLoggingSystem getInstance() {
        return InstanceHolder.INSTANCE;
    }

    /**
     * Returns the logger with the given name.
     *
     * @param loggerName The logger name.
     * @return The logger.
     */
    @NonNull
    public Logger getLogger(@NonNull final String loggerName) {
        return internalLoggingSystem.getLogger(loggerName);
    }

    /**
     * Adds the given log handler to the logging system.
     *
     * @param logHandler The log handler.
     */
    public void addHandler(@NonNull final LogHandler logHandler) {
        internalLoggingSystem.addHandler(logHandler);
    }

    /**
     * Removes the given log handler from the logging system.
     *
     * @param logHandler
     */
    public void removeHandler(@NonNull final LogHandler logHandler) {
        internalLoggingSystem.removeHandler(logHandler);
    }

    /**
     * Returns true if the logging system has been initialized.
     *
     * @return True if the logging system has been initialized.
     */
    public boolean isInitialized() {
        return initialized.get();
    }
}
