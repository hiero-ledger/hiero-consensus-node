// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.pcli;

import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.List;
import org.hiero.consensus.pcli.recovery.EventStreamRecoverCommand;

/**
 * Contributes the commands that ship with pcli itself.
 */
public final class BuiltInCommandProvider implements PcliCommandProvider {

    /**
     * {@inheritDoc}
     */
    @NonNull
    @Override
    public List<Class<?>> commands() {
        return List.of(
                CrystalTransplantCommand.class,
                DiagramCommand.class,
                DiagramLegendCommand.class,
                EventStreamCommand.class,
                EventStreamInfoCommand.class,
                EventStreamRecoverCommand.class,
                GcLogExtractCommand.class,
                GenerateKeysCommand.class,
                GenesisPlatformStateCommand.class,
                HealthCheckCommand.class,
                PcesCommand.class,
                PcesCompactCommand.class,
                PcesSliceCommand.class,
                PrepareForTransplantCommand.class,
                StateCommand.class,
                StatsExtractCommand.class,
                StatsToPrometheusCommand.class);
    }
}
