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
 *
 * <p>{@link ServiceLoader#load(Class)} requires the calling module to declare {@code uses} for the service type.
 * {@link #createModule(Class, String)} loads from this module, so it only works for the service types declared in
 * this module's {@code module-info.java}. Callers in other modules load the providers themselves, so that their own
 * {@code uses} clauses apply, and pass them to {@link #selectModule(Class, List, String)}.
 */
public final class ConsensusModuleBuilder {

    private static final Logger log = LogManager.getLogger(ConsensusModuleBuilder.class);

    private ConsensusModuleBuilder() {}

    /**
     * Load the providers of a module type declared with {@code uses} in this module and select one of them.
     *
     * @param <T>            the module interface type
     * @param moduleClass    the module interface class
     * @param selectedModule the JPMS module name of the implementation to load, or an empty string to use the sole
     *                       available provider
     * @return the selected module instance
     * @throws IllegalStateException if no provider is found, multiple providers exist without explicit selection, or
     *                               no provider exists in the selected module
     * @see #selectModule(Class, List, String)
     */
    public static <T> @NonNull T createModule(
            @NonNull final Class<T> moduleClass, @NonNull final String selectedModule) {
        return selectModule(moduleClass, loadProviders(moduleClass), selectedModule);
    }

    /**
     * Select a module implementation from already-loaded {@link ServiceLoader} providers, selecting by JPMS module
     * name when configured, and enforcing determinism when multiple providers are available.
     *
     * @param <T>            the module interface type
     * @param moduleClass    the module interface class
     * @param providers      the providers loaded by the caller
     * @param selectedModule the JPMS module name of the implementation to load, or an empty string to use the sole
     *                       available provider
     * @return the selected module instance
     * @throws IllegalStateException if no provider is found, multiple providers exist without explicit selection, or
     *                               no provider exists in the selected module
     */
    public static <T> @NonNull T selectModule(
            @NonNull final Class<T> moduleClass,
            @NonNull final List<Provider<T>> providers,
            @NonNull final String selectedModule) {
        try {
            if (providers.isEmpty()) {
                throw new IllegalStateException("No " + moduleClass.getSimpleName() + " implementation found!");
            }

            final Provider<T> provider;
            if (selectedModule.isEmpty()) {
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
     * Load all {@link ServiceLoader} providers for the given module interface. The service type must be declared
     * with {@code uses} in this module.
     */
    static <T> List<Provider<T>> loadProviders(@NonNull final Class<T> moduleClass) {
        return ServiceLoader.load(moduleClass).stream().toList();
    }

    /**
     * Get a stable identifier for a ServiceLoader provider. Uses the JPMS module name when available; falls back to
     * the provider class's package name for classpath (unnamed module) environments such as containers.
     */
    private static <T> String providerModuleName(@NonNull final Provider<T> provider) {
        final String jpmsName = provider.type().getModule().getName();
        return jpmsName != null ? jpmsName : provider.type().getPackageName();
    }
}
