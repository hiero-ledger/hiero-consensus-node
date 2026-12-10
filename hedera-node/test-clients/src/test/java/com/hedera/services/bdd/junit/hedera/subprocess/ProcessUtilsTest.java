// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.bdd.junit.hedera.subprocess;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link ProcessUtils#jdwpAgentArg(long, int)}.
 */
class ProcessUtilsTest {

    @Test
    @DisplayName("Debug agent listens on the loopback address only")
    void debugAgentListensOnLoopbackOnly() {
        final var arg = ProcessUtils.jdwpAgentArg(0, 30000);

        assertEquals("-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=127.0.0.1:5005", arg);
        assertFalse(arg.contains("*:"), "Debug agent must not listen on all interfaces");
    }

    @Test
    @DisplayName("Each node gets its own debug port on the loopback address")
    void debugPortFollowsGrpcPort() {
        final var arg = ProcessUtils.jdwpAgentArg(3, 30003);

        assertEquals("-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=127.0.0.1:5008", arg);
    }
}
