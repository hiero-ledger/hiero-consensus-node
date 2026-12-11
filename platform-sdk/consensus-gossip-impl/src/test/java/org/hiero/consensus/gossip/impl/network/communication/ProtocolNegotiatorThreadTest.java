// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.gossip.impl.network.communication;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import org.hiero.base.concurrent.throttle.StackTraceDeduplicator;
import org.hiero.consensus.gossip.impl.network.ConnectionManager;
import org.hiero.consensus.gossip.impl.network.protocol.PeerProtocol;
import org.junit.jupiter.api.Test;

class ProtocolNegotiatorThreadTest {

    @Test
    void failureToObtainConnectionDoesNotEscape() throws InterruptedException {
        final ConnectionManager connectionManager = mock(ConnectionManager.class);
        when(connectionManager.waitForConnection()).thenThrow(new RuntimeException("intentional failure"));
        final ProtocolNegotiatorThread thread = new ProtocolNegotiatorThread(
                connectionManager,
                1,
                List.of(),
                new NegotiationProtocols(List.of(mock(PeerProtocol.class))),
                new StackTraceDeduplicator());

        // the thread running this work is never restarted, so a failure must not escape
        assertDoesNotThrow(thread::run);
        assertDoesNotThrow(thread::run);
        verify(connectionManager, times(2)).waitForConnection();
    }
}
