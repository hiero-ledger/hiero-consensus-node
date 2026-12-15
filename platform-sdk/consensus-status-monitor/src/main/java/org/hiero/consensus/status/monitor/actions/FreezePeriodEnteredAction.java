// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.status.monitor.actions;

/**
 * An action to indicate that consensus has advanced past a freeze timestamp
 */
public record FreezePeriodEnteredAction() implements PlatformStatusAction {}
