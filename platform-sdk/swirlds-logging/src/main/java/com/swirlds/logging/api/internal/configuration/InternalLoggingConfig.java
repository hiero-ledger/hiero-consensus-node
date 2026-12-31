// SPDX-License-Identifier: Apache-2.0
package com.swirlds.logging.api.internal.configuration;

import com.swirlds.config.api.ConfigData;
import com.swirlds.config.api.ConfigProperty;
import java.time.Duration;

/**
 * Configuration for the internal logging system.
 *
 * @param reloadConfigPeriod the update period for the logging system. The logging system will check for updates regarding
 *                      levels and markers every updatePeriode. It must be at least 1 millisecond.
 */
@ConfigData("logging")
public record InternalLoggingConfig(
        @ConfigProperty(defaultValue = "10s") Duration reloadConfigPeriod) {

    /**
     * Checks the period. The scheduler of the reload accepts no period below 1 millisecond.
     *
     * @throws IllegalArgumentException if the period is below 1 millisecond
     */
    public InternalLoggingConfig {
        if (reloadConfigPeriod != null && reloadConfigPeriod.toMillis() < 1) {
            throw new IllegalArgumentException("logging.reloadConfigPeriod must be at least 1 ms");
        }
    }
}
