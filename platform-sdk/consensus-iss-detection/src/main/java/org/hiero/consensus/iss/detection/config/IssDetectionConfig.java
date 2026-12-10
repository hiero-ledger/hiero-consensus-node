// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.iss.detection.config;

import com.swirlds.config.api.ConfigData;
import com.swirlds.config.api.ConfigProperty;

/**
 * Configuration for the ISS detector
 *
 * @param forceIgnorePcesSignatures            if true, then ignore the signatures on preconsensus events. Note: This is
 *                                             a TEST ONLY setting. It must never be enabled in production.
 */
@ConfigData("iss.detection")
public record IssDetectionConfig(
        @ConfigProperty(defaultValue = "false") boolean forceIgnorePcesSignatures) {}
