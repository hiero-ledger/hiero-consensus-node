// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.bdd.junit.hedera.subprocess;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
    }

    @Test
    @DisplayName("Debug port follows the gRPC port of the node")
    void debugPortFollowsGrpcPort() {
        final var arg = ProcessUtils.jdwpAgentArg(3, 30006);

        assertEquals("-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=127.0.0.1:5011", arg);
    }

    @Test
    @DisplayName("Only the node chosen for suspension waits for a debugger")
    void onlyChosenNodeIsSuspended() {
        final var arg = ProcessUtils.jdwpAgentArg(-1, 30000);

        assertEquals("-agentlib:jdwp=transport=dt_socket,server=y,suspend=y,address=127.0.0.1:5005", arg);
    }
}
