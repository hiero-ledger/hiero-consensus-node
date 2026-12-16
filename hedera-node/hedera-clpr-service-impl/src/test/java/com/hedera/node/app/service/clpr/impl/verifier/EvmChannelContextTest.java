// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.clpr.impl.verifier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** Unit tests for {@link EvmChannelContext}. */
class EvmChannelContextTest {
    /** All-zero channel ID. */
    private static final byte[] CHANNEL = new byte[32];

    private static final byte[] SERVICE = new byte[20];

    @Test
    void requiresFullContextAndMatchingService() {
        assertThat(EvmChannelContext.channelId(new byte[52], SERVICE)).isEqualTo(CHANNEL);
        // Anything other than exactly 32 + 20 bytes is rejected, including a bare channel ID.
        for (final int length : new int[] {0, 31, 32, 51, 53}) {
            assertThatThrownBy(() -> EvmChannelContext.channelId(new byte[length], SERVICE))
                    .isInstanceOf(ProofException.class);
        }
        final byte[] differentService = SERVICE.clone();
        differentService[0] = 1;
        assertThatThrownBy(() -> EvmChannelContext.channelId(new byte[52], differentService))
                .isInstanceOf(ProofException.class)
                .hasMessageContaining("service address");
    }
}
