// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.config.types;

/**
 * Whether hinTS block signing learns and prefers a stable signer set, so that consecutive block signatures can reuse
 * one aggregate public key.
 */
public enum PreferredSignerSetMode {
    /**
     * Sign with the first sufficient set of partial signatures, and learn nothing.
     */
    DISABLED,
    /**
     * Sign with the first sufficient set of partial signatures, but learn a preferred signer set and report, through
     * metrics, how often it would have been available.
     */
    SHADOW,
    /**
     * Learn a preferred signer set, and briefly hold a ready ordinary signature while waiting for that set.
     */
    ENABLED
}
