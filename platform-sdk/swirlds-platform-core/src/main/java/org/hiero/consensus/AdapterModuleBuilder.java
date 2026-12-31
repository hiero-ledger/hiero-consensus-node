// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus;

import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.ServiceLoader;
import org.hiero.consensus.main.ConsensusModuleBuilder;

/**
 * A builder for the modules that are created by the adapter in {@code swirlds-platform-core}, using
 * the {@link ServiceLoader} mechanism.
 *
 * <p>{@link ServiceLoader} requires the calling module to declare {@code uses} for each service type it loads. This
 * class lives next to {@link AdapterFactory} so that the {@code uses} clauses declared in its module apply. Provider
 * selection is delegated to {@link ConsensusModuleBuilder#selectModule}.
 */
public final class AdapterModuleBuilder {

    private AdapterModuleBuilder() {}

    /**
     * Create a module implementation via {@link ServiceLoader}, selecting by JPMS module name when configured, and
     * enforcing determinism when multiple providers are available.
     *
     * @param <T>            the module interface type
     * @param moduleClass    the module interface class
     * @param selectedModule the JPMS module name of the implementation to load, or an empty string to use the sole
     *                       available provider
     * @return the selected module instance
     * @throws IllegalStateException if no provider is found, multiple providers exist without explicit selection, or
     *                               no provider exists in the selected module
     */
    public static <T> @NonNull T createModule(
            @NonNull final Class<T> moduleClass, @NonNull final String selectedModule) {
        // ServiceLoader.load must be called from this module so that its `uses` clauses apply
        return ConsensusModuleBuilder.selectModule(
                moduleClass, ServiceLoader.load(moduleClass).stream().toList(), selectedModule);
    }
}
