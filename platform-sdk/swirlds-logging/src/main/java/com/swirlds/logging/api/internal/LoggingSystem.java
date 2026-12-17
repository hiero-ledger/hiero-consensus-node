// SPDX-License-Identifier: Apache-2.0
package com.swirlds.logging.api.internal;

import com.swirlds.base.internal.BaseExecutorFactory;
import com.swirlds.config.api.Configuration;
import com.swirlds.config.extensions.ConfigUtils;
import com.swirlds.logging.api.Level;
import com.swirlds.logging.api.Marker;
import com.swirlds.logging.api.extensions.emergency.EmergencyLogger;
import com.swirlds.logging.api.extensions.emergency.EmergencyLoggerProvider;
import com.swirlds.logging.api.extensions.event.LogEvent;
import com.swirlds.logging.api.extensions.event.LogEventConsumer;
import com.swirlds.logging.api.extensions.event.LogEventFactory;
import com.swirlds.logging.api.extensions.handler.LogHandler;
import com.swirlds.logging.api.extensions.handler.LogHandlerFactory;
import com.swirlds.logging.api.extensions.provider.LogProvider;
import com.swirlds.logging.api.extensions.provider.LogProviderFactory;
import com.swirlds.logging.api.internal.event.SimpleLogEventFactory;
import com.swirlds.logging.api.internal.level.HandlerLoggingLevelConfig;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.ServiceLoader;
import java.util.ServiceLoader.Provider;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The implementation of the logging system.
 */
public class LoggingSystem implements LogEventConsumer {
    private static final int FLUSH_FREQUENCY = 1000;
    private static final String LOGGING_HANDLER_PREFIX = "logging.handler.";
    private static final int LOGGING_HANDLER_PREFIX_LENGTH = LOGGING_HANDLER_PREFIX.length();
    private static final String LOGGING_HANDLER_TYPE = LOGGING_HANDLER_PREFIX + "%s.type";

    /**
     * The emergency logger that is used to log errors that occur during the logging process.
     */
    private static final EmergencyLogger EMERGENCY_LOGGER = EmergencyLoggerProvider.getEmergencyLogger();

    /**
     * The name of the root logger.
     */
    public static final String ROOT_LOGGER_NAME = "";

    /**
     * The Configuration object
     */
    private volatile Configuration configuration;

    /**
     * The handlers of the logging system.
     */
    private final List<LogHandler> handlers;

    /**
     * The already created loggers of the logging system.
     */
    private final Map<String, LoggerImpl> loggers;

    /**
     * The level configuration of the logging system that checks if a specific logger is enabled for a specific level.
     */
    private final AtomicReference<HandlerLoggingLevelConfig> levelConfig;

    /**
     * The factory that is used to create log events.
     */
    private final LogEventFactory logEventFactory = new SimpleLogEventFactory();

    /**
     * The factories of the handler types, by type name. {@code null} until {@link #installHandlers()} ran. Guarded by
     * {@code this}.
     */
    private Map<String, LogHandlerFactory> handlerFactories;

    /**
     * The handlers that were created from the configuration, by handler name. Handlers that were added with
     * {@link #addHandler(LogHandler)} are not part of it. Guarded by {@code this}.
     */
    private final Map<String, LogHandler> configuredHandlers = new HashMap<>();

    /**
     * Creates a new logging system.
     *
     * @param configuration the configuration of the logging system
     */
    public LoggingSystem(@NonNull final Configuration configuration) {
        this.configuration = Objects.requireNonNull(configuration, "configuration must not be null");
        this.handlers = new CopyOnWriteArrayList<>();
        this.loggers = new ConcurrentHashMap<>();
        this.levelConfig = new AtomicReference<>(HandlerLoggingLevelConfig.create(configuration, null));
        Runtime.getRuntime().addShutdownHook(new Thread(this::stopAndFinalize)); // makes sure all things get to disk
        BaseExecutorFactory.getInstance() // Add a forced flush for the handlers at regular cadence
                .scheduleAtFixedRate(this::flushHandlers, FLUSH_FREQUENCY, FLUSH_FREQUENCY, TimeUnit.MILLISECONDS);
    }

    /**
     * Flush all active handlers.
     * Logs to the {@code EMERGENCY_LOGGER} in case of error
     */
    private void flushHandlers() {
        handlers.forEach(h -> {
            try {
                if (h.isActive()) {
                    h.flush();
                }
            } catch (Exception e) {
                EMERGENCY_LOGGER.log(Level.WARN, "Unexpected error flushing " + h.getName(), e);
            }
        });
    }

    /**
     * Updates the logging system with the given configuration. The levels and markers of the configuration are checked
     * first. If one of them is malformed, nothing changes and the current configuration stays active.
     * <p>
     * If the handlers were installed with {@link #installHandlers()}, they follow the configuration:
     * <ul>
     *     <li>A handler that the configuration adds is created.</li>
     *     <li>A handler that the configuration no longer defines, or that it disables, is stopped and removed.</li>
     *     <li>A handler with a changed setting is stopped and created again. It gets no events in between. Levels and
     *     markers are not such a setting, they are applied to the running handler.</li>
     * </ul>
     * Handlers that were added with {@link #addHandler(LogHandler)} are never removed.
     *
     * @param configuration the configuration to update the logging system with
     * @throws IllegalArgumentException if a level or a marker of the configuration is malformed
     */
    public synchronized void update(final @NonNull Configuration configuration) {
        Objects.requireNonNull(configuration, "configuration must not be null");
        if (ConfigUtils.haveEqualProperties(this.configuration, configuration)) {
            return;
        }
        validate(configuration);
        final Configuration previousConfiguration = this.configuration;
        this.configuration = configuration;
        this.levelConfig.set(HandlerLoggingLevelConfig.create(configuration, null));
        if (handlerFactories != null) {
            updateConfiguredHandlers(previousConfiguration, configuration);
        }
        this.handlers.forEach(handler -> handler.update(configuration));
    }

    /**
     * Brings the handlers that were created from the configuration in line with the new configuration. Only a handler
     * with a changed setting is touched.
     *
     * @param previousConfiguration the configuration that the current handlers were created from
     * @param configuration         the new configuration
     */
    private void updateConfiguredHandlers(
            @NonNull final Configuration previousConfiguration, @NonNull final Configuration configuration) {
        final Set<String> definedHandlers = handlerNames(configuration);
        final Set<String> handlerNames = new HashSet<>(handlerNames(previousConfiguration));
        handlerNames.addAll(definedHandlers);

        boolean changed = false;
        for (final String handlerName : handlerNames) {
            if (handlerSettings(previousConfiguration, handlerName)
                    .equals(handlerSettings(configuration, handlerName))) {
                continue;
            }
            // The old handler is stopped first. Two handlers must never write to the same file at the same time.
            final LogHandler previousHandler = configuredHandlers.remove(handlerName);
            if (previousHandler != null) {
                handlers.remove(previousHandler);
                stopHandler(previousHandler);
                changed = true;
            }
            if (definedHandlers.contains(handlerName)) {
                final LogHandler handler = createHandler(handlerName, configuration);
                if (handler != null) {
                    configuredHandlers.put(handlerName, handler);
                    handlers.add(handler);
                    changed = true;
                }
            }
        }
        if (changed) {
            EMERGENCY_LOGGER.log(
                    Level.DEBUG,
                    configuredHandlers.size() + " logging handlers installed after a configuration update: "
                            + configuredHandlers.values());
        }
    }

    /**
     * Returns the settings of the given handler that are read when the handler is created. Levels and markers are not
     * part of them, because {@link LogHandler#update(Configuration)} applies them to a running handler.
     *
     * @param configuration the configuration
     * @param handlerName   the name of the handler
     * @return the settings, by property name
     */
    @NonNull
    private static Map<String, String> handlerSettings(
            @NonNull final Configuration configuration, @NonNull final String handlerName) {
        final String handlerProperty = LOGGING_HANDLER_PREFIX + handlerName;
        final String prefix = handlerProperty + ".";
        final Map<String, String> settings = new HashMap<>();
        configuration
                .getPropertyNames()
                .filter(property -> property.equals(handlerProperty) || property.startsWith(prefix))
                .filter(property -> !HandlerLoggingLevelConfig.isLevelProperty(handlerName, property))
                .forEach(property -> settings.put(property, configuration.getValue(property)));
        return settings;
    }

    /**
     * Creates the handler with the given name. A handler that can not be created is reported to the emergency logger.
     *
     * @param handlerName   the name of the handler
     * @param configuration the configuration
     * @return the handler, or {@code null} if it can not be created or is not active
     */
    @Nullable
    private LogHandler createHandler(@NonNull final String handlerName, @NonNull final Configuration configuration) {
        try {
            final String handlerType =
                    configuration.getValue(LOGGING_HANDLER_TYPE.formatted(handlerName), (String) null);
            if (handlerType == null) {
                EMERGENCY_LOGGER.log(
                        Level.ERROR, "No 'type' attribute for logging handler '%s' found".formatted(handlerName));
                return null;
            }
            final LogHandlerFactory handlerFactory = handlerFactories.get(handlerType);
            if (handlerFactory == null) {
                EMERGENCY_LOGGER.log(
                        Level.ERROR,
                        "No handler type '%s' found for logging handler '%s'".formatted(handlerType, handlerName));
                return null;
            }
            if (Boolean.FALSE.equals(configuration.getValue(
                    LogHandler.PROPERTY_HANDLER_ENABLED.formatted(handlerName), Boolean.class, null))) {
                // Do not create it at all. A file handler creates or overwrites its file when it is created.
                return null;
            }
            final LogHandler handler = handlerFactory.create(handlerName, configuration);
            if (handler.isActive()) {
                return handler;
            }
            // The handler is not used, so it must not keep a resource such as an open file
            handler.stopAndFinalize();
            return null;
        } catch (final RuntimeException e) {
            EMERGENCY_LOGGER.log(Level.ERROR, "Unable to create logging handler '%s'".formatted(handlerName), e);
            return null;
        }
    }

    /**
     * Stops the given handler. A failure is reported to the emergency logger.
     *
     * @param handler the handler to stop
     */
    private static void stopHandler(@NonNull final LogHandler handler) {
        try {
            handler.stopAndFinalize();
        } catch (final RuntimeException e) {
            EMERGENCY_LOGGER.log(Level.WARN, "Unable to stop logging handler '%s'".formatted(handler.getName()), e);
        }
    }

    /**
     * Checks the levels and markers of the given configuration, both the global ones and the ones of every handler.
     *
     * @param configuration the configuration to check
     * @throws IllegalArgumentException if a level or a marker is malformed
     */
    static void validate(@NonNull final Configuration configuration) {
        HandlerLoggingLevelConfig.create(configuration, null);
        handlerNames(configuration)
                .forEach(handlerName -> HandlerLoggingLevelConfig.create(configuration, handlerName));
    }

    /**
     * Returns the names of all handlers that the given configuration defines.
     *
     * @param configuration the configuration
     * @return the handler names
     */
    @NonNull
    private static Set<String> handlerNames(@NonNull final Configuration configuration) {
        return configuration
                .getPropertyNames()
                .filter(property -> property.startsWith(LOGGING_HANDLER_PREFIX))
                .map(property -> {
                    // "logging.handler.NAME" without an attribute has no second separator
                    final int index = property.indexOf('.', LOGGING_HANDLER_PREFIX_LENGTH);
                    return property.substring(LOGGING_HANDLER_PREFIX_LENGTH, index < 0 ? property.length() : index);
                })
                .collect(Collectors.toUnmodifiableSet());
    }

    /**
     * Adds a new handler to the logging system.
     *
     * @param handler the handler to add
     */
    public void addHandler(@NonNull final LogHandler handler) {
        if (handler == null) {
            EMERGENCY_LOGGER.logNPE("handler");
        } else {
            handlers.add(handler);
        }
    }

    /**
     * Removes a handler from the logging system.
     *
     * @param handler the handler to remove
     */
    public void removeHandler(@NonNull final LogHandler handler) {
        if (handler == null) {
            EMERGENCY_LOGGER.logNPE("handler");
        } else {
            handlers.remove(handler);
        }
    }

    /**
     * Returns the logger with the given name.
     *
     * @param name the name of the logger
     * @return the logger with the given name
     */
    @NonNull
    public LoggerImpl getLogger(@NonNull final String name) {
        if (name == null) {
            EMERGENCY_LOGGER.logNPE("name");
            return loggers.computeIfAbsent(ROOT_LOGGER_NAME, n -> new LoggerImpl(n, logEventFactory, this));
        }
        return loggers.computeIfAbsent(name.trim(), n -> new LoggerImpl(n, logEventFactory, this));
    }

    /**
     * Checks if the logger with the given name is enabled for the given level.
     * <p>
     * With handlers, the logger is enabled if at least one handler is enabled. Without a handler the events go to the
     * emergency logger, and the levels of the configuration decide.
     *
     * @param name  the name of the logger
     * @param level the level to check
     * @return true, if the logger with the given name is enabled for the given level, otherwise false
     */
    public boolean isEnabled(@NonNull final String name, @NonNull final Level level, @Nullable final Marker marker) {
        if (name == null) {
            EMERGENCY_LOGGER.logNPE("name");
            return isEnabled(ROOT_LOGGER_NAME, level, marker);
        }
        if (level == null) {
            EMERGENCY_LOGGER.logNPE("level");
            return true;
        }
        // One iterator for the check and the loop. It is a snapshot, so both see the same handlers, even if a handler
        // is added or removed in between.
        final Iterator<LogHandler> iterator = handlers.iterator();
        if (!iterator.hasNext()) {
            if (marker == null) { // favor inlining
                return levelConfig.get().isEnabled(name, level);
            } else {
                return levelConfig.get().isEnabled(name, level, marker);
            }
        }
        while (iterator.hasNext()) {
            if (iterator.next().isEnabled(name, level, marker)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Process the event if any of the handlers is able to handle it.
     * <p>
     * The event goes to the emergency logger if no handler is installed, or if every handler that is enabled for the
     * event failed. An event that all handlers filter out is dropped.
     *
     * @param event the event to process
     */
    public void accept(@NonNull final LogEvent event) {
        if (event == null) {
            EMERGENCY_LOGGER.logNPE("event");
            return;
        }
        try {
            boolean handled = false;
            // One iterator for the check and the loop, as in isEnabled
            final Iterator<LogHandler> iterator = handlers.iterator();
            boolean useEmergencyLogger = !iterator.hasNext();
            while (iterator.hasNext()) {
                final LogHandler logHandler = iterator.next();
                if (logHandler.isEnabled(event.loggerName(), event.level(), event.marker())) {
                    try {
                        logHandler.handle(event);
                        handled = true;
                    } catch (final Throwable throwable) {
                        useEmergencyLogger = true;
                        EMERGENCY_LOGGER.log(
                                Level.ERROR,
                                "Exception in handling log event by logHandler "
                                        + logHandler.getClass().getName(),
                                throwable);
                    }
                }
            }
            if (!handled
                    && useEmergencyLogger
                    && levelConfig.get().isEnabled(event.loggerName(), event.level(), event.marker())) {
                EMERGENCY_LOGGER.log(event);
            }
        } catch (final Throwable throwable) {
            EMERGENCY_LOGGER.log(Level.ERROR, "Exception in handling log event", throwable);
        }
    }

    /**
     * Loads all {@link LogProviderFactory} instances by SPI / {@link ServiceLoader} and installs them into the logging
     * system.
     */
    public void installProviders() {
        final ServiceLoader<LogProviderFactory> serviceLoader = ServiceLoader.load(LogProviderFactory.class);
        final List<LogProvider> providers = serviceLoader.stream()
                .map(Provider::get)
                .map(factory -> factory.create(configuration))
                .filter(LogProvider::isActive)
                .toList();
        providers.forEach(p -> p.install(getLogEventFactory(), this));
        EMERGENCY_LOGGER.log(Level.DEBUG, providers.size() + " logging providers installed: " + providers);
    }

    /**
     * Loads all {@link LogHandlerFactory} instances by SPI / {@link ServiceLoader} and installs them into the logging
     * system. A handler that can not be created is reported to the emergency logger and skipped. From now on
     * {@link #update(Configuration)} keeps the installed handlers in line with the configuration.
     */
    public synchronized void installHandlers() {
        // Loaded once: a later update may run on a thread with another context class loader
        handlerFactories = ServiceLoader.load(LogHandlerFactory.class).stream()
                .map(Provider::get)
                .collect(Collectors.toUnmodifiableMap(LogHandlerFactory::getTypeName, Function.identity()));

        final List<LogHandler> handlers = new ArrayList<>();
        for (final String handlerName : handlerNames(configuration)) {
            if (configuredHandlers.containsKey(handlerName)) {
                continue;
            }
            final LogHandler handler = createHandler(handlerName, configuration);
            if (handler != null) {
                configuredHandlers.put(handlerName, handler);
                handlers.add(handler);
            }
        }

        handlers.forEach(this::addHandler);

        EMERGENCY_LOGGER.log(Level.DEBUG, handlers.size() + " logging handlers installed: " + handlers);
    }

    /**
     * Stops and finalizes the logging system.
     */
    public void stopAndFinalize() {
        handlers.forEach(LogHandler::stopAndFinalize);
    }

    /**
     * Returns the log event factory of the logging system.
     *
     * @return the log event factory of the logging system
     */
    @NonNull
    public LogEventFactory getLogEventFactory() {
        return logEventFactory;
    }

    /**
     * Returns the handler list for testing purposes
     *
     * @return handler list
     */
    @NonNull
    public List<LogHandler> getHandlers() {
        return Collections.unmodifiableList(handlers);
    }
}
