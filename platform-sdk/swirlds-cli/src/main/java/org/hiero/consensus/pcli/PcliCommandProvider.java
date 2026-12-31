// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.pcli;

import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.List;

/**
 * Contributes commands to pcli. Implementations are discovered with {@link java.util.ServiceLoader}, so a module
 * adds its commands by declaring {@code provides org.hiero.consensus.pcli.PcliCommandProvider with ...} in its
 * {@code module-info.java}.
 *
 * <p>Every command returned by {@link #commands()} must be annotated with {@link SubcommandOf}, which names the
 * command it is attached to. A command may be attached to a command contributed by another provider.
 */
public interface PcliCommandProvider {

    /**
     * Get the command classes contributed by this provider.
     *
     * @return the command classes, each annotated with {@link SubcommandOf}
     */
    @NonNull
    List<Class<?>> commands();
}
