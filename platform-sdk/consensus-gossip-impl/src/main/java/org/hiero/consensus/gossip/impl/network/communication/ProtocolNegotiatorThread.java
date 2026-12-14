// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.gossip.impl.network.communication;

import static com.swirlds.logging.legacy.LogMarker.EXCEPTION;

import java.io.IOException;
import java.util.List;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hiero.base.concurrent.interrupt.InterruptableRunnable;
import org.hiero.base.concurrent.throttle.StackTraceDeduplicator;
import org.hiero.consensus.gossip.impl.network.Connection;
import org.hiero.consensus.gossip.impl.network.ConnectionManager;
import org.hiero.consensus.gossip.impl.network.NetworkProtocolException;
import org.hiero.consensus.gossip.impl.network.NetworkUtils;
import org.hiero.consensus.gossip.impl.network.protocol.ProtocolRunnable;

/**
 * Continuously runs protocol negotiation and protocols over connections supplied by the connection manager
 */
public class ProtocolNegotiatorThread implements InterruptableRunnable {
    private static final Logger logger = LogManager.getLogger(ProtocolNegotiatorThread.class);

    /**
     * The number of milliseconds to sleep if a negotiation fails
     */
    private final int sleepMillis;

    private final ConnectionManager connectionManager;
    private final List<ProtocolRunnable> handshakeProtocols;
    private final NegotiationProtocols protocols;
    private final StackTraceDeduplicator socketExceptionDeduplicator;

    /**
     * @param connectionManager           supplies network connections
     * @param sleepMillis                 the number of milliseconds to sleep if a negotiation fails
     * @param handshakeProtocols          the list of protocols to execute when a new connection is established
     * @param protocols                   the protocols to negotiate and run
     * @param socketExceptionDeduplicator remembers which socket exception stack traces were already logged in full
     */
    public ProtocolNegotiatorThread(
            final ConnectionManager connectionManager,
            final int sleepMillis,
            final List<ProtocolRunnable> handshakeProtocols,
            final NegotiationProtocols protocols,
            final StackTraceDeduplicator socketExceptionDeduplicator) {

        this.connectionManager = connectionManager;
        this.sleepMillis = sleepMillis;
        this.handshakeProtocols = handshakeProtocols;
        this.protocols = protocols;
        this.socketExceptionDeduplicator = socketExceptionDeduplicator;
    }

    @Override
    public void run() throws InterruptedException {
        final Connection currentConn;
        try {
            currentConn = connectionManager.waitForConnection();
        } catch (final RuntimeException e) {
            // this thread is the only one serving this peer and is never restarted, so it must not die because of
            // an unexpected failure while obtaining a connection, back off and try again instead
            logger.error(EXCEPTION.getMarker(), "Unexpected failure while obtaining a connection", e);
            Thread.sleep(sleepMillis);
            return;
        }
        final Negotiator negotiator = new Negotiator(protocols, currentConn, sleepMillis);
        try {
            // run the handshake protocols on every new connection
            for (final ProtocolRunnable handshakeProtocol : handshakeProtocols) {
                handshakeProtocol.runProtocol(currentConn);
            }

            while (currentConn.connected()) {
                negotiator.execute();
            }
        } catch (final RuntimeException | IOException | NetworkProtocolException | NegotiationException e) {
            NetworkUtils.handleNetworkException(e, currentConn, socketExceptionDeduplicator);
        }
    }
}
