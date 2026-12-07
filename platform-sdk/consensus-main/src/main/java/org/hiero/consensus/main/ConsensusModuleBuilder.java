// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.main;

import static com.swirlds.logging.legacy.LogMarker.ERROR;
import static com.swirlds.logging.legacy.LogMarker.STARTUP;

import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.List;
import java.util.ServiceLoader;
import java.util.ServiceLoader.Provider;
import java.util.stream.Collectors;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * A builder for consensus modules using the ServiceLoader mechanism.
 */
public class ConsensusModuleBuilder {

    private static final Logger log = LogManager.getLogger(ConsensusModuleBuilder.class);

    private ConsensusModuleBuilder() {}

    /**
     * Create a module implementation via {@link ServiceLoader}, selecting by JPMS module name when configured, and
     * enforcing determinism when multiple providers are available.
     *
     * <p>The config property name is derived from the interface's simple name by stripping the
     * {@code "Module"} suffix and lowercasing the first letter (e.g. {@code EventCreatorModule}
     * becomes config key {@code "modules.eventCreator"}).
     *
     * @param <T>            the module interface type
     * @param moduleClass    the module interface class (must end with {@code "Module"})
     * @param selectedModule  the name of the module to load
     * @return the selected module instance
     * @throws IllegalStateException if no provider is found, multiple providers exist without explicit selection,
     *                               or the class name does not follow the naming convention
     */
    public static <T> @NonNull T createModule(final @NonNull Class<T> moduleClass, final String selectedModule) {
        try {

            final List<Provider<T>> providers = loadProviders(moduleClass);

            if (providers.isEmpty()) {
                throw new IllegalStateException("No " + moduleClass.getSimpleName() + " implementation found!");
            }

            final Provider<T> provider;
            if ("".equals(selectedModule)) {
                if (providers.size() > 1) {
                    final String available = providers.stream()
                            .map(ConsensusModuleBuilder::providerModuleName)
                            .collect(Collectors.joining(", "));
                    throw new IllegalStateException("Multiple " + moduleClass.getSimpleName() + " providers found ["
                            + available + "] but no explicit selection has been configured. "
                            + "Explicit selection is required to guarantee determinism.");
                }
                provider = providers.getFirst();
            } else {
                provider = providers.stream()
                        .filter(p -> providerModuleName(p).equals(selectedModule))
                        .findFirst()
                        .orElseThrow(() -> {
                            final String available = providers.stream()
                                    .map(ConsensusModuleBuilder::providerModuleName)
                                    .sorted()
                                    .collect(Collectors.joining(", "));
                            return new IllegalStateException(
                                    "No " + moduleClass.getSimpleName() + " provider found in requested module '"
                                            + selectedModule + "'. Available: [" + available + "]");
                        });
            }
            final T module = provider.get();

            log.info(
                    STARTUP.getMarker(),
                    "Loaded {} module: {} (from {})",
                    moduleClass.getSimpleName(),
                    module.getClass().getSimpleName(),
                    providerModuleName(provider));
            return module;
        } catch (final IllegalStateException e) {
            log.error(ERROR.getMarker(), e.getMessage(), e);

            throw e;
        }
    }

    /**
     * Load all {@link ServiceLoader} providers for the given module interface.
     */
    static <T> List<Provider<T>> loadProviders(@NonNull final Class<T> moduleClass) {
        return ServiceLoader.load(moduleClass).stream().toList();
    }

    /**
     * Get a stable identifier for a ServiceLoader provider. Uses the JPMS module name when
     * available; falls back to the provider class's package name for classpath (unnamed module)
     * environments such as containers.
     */
    private static <T> String providerModuleName(@NonNull final Provider<T> provider) {
        final String jpmsName = provider.type().getModule().getName();
        return jpmsName != null ? jpmsName : provider.type().getPackageName();
    }
}
