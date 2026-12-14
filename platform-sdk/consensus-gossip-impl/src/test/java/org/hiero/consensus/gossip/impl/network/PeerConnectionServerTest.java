// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.gossip.impl.network;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.hiero.consensus.gossip.impl.network.connectivity.InboundConnectionHandler;
import org.hiero.consensus.gossip.impl.network.connectivity.SocketFactory;
import org.hiero.consensus.gossip.impl.test.fixtures.network.FreePortExtension;
import org.hiero.consensus.gossip.impl.test.fixtures.network.FreePortExtension.FreePort;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

@Timeout(60)
@ExtendWith(FreePortExtension.class)
class PeerConnectionServerTest {

    private static final Duration WAIT = Duration.ofSeconds(10);

    @Test
    void destroyInterruptsHandlersAndTerminatesPoolThreads() throws Exception {
        final RecordingThreadManager threadManager = new RecordingThreadManager();
        final ServerSocket serverSocket = new ServerSocket();
        serverSocket.setSoTimeout(100);
        serverSocket.bind(new InetSocketAddress("127.0.0.1", 0));
        final int port = serverSocket.getLocalPort();
        final SocketFactory socketFactory = mock(SocketFactory.class);
        when(socketFactory.createServerSocket(anyInt())).thenReturn(serverSocket);

        // a handler stuck in a handshake that never completes
        final CountDownLatch handlerStarted = new CountDownLatch(1);
        final CountDownLatch handlerInterrupted = new CountDownLatch(1);
        final InboundConnectionHandler handler = mock(InboundConnectionHandler.class);
        doAnswer(invocation -> {
                    handlerStarted.countDown();
                    try {
                        new CountDownLatch(1).await();
                    } catch (final InterruptedException e) {
                        handlerInterrupted.countDown();
                    }
                    return null;
                })
                .when(handler)
                .handle(any());

        final PeerConnectionServer server = new PeerConnectionServer(threadManager, port, handler, socketFactory, 4);
        final Thread serverThread = new Thread(
                () -> {
                    try {
                        server.run();
                    } catch (final InterruptedException e) {
                        // expected, the thread is stopped by interrupting it
                    }
                },
                "test-connection-server");
        serverThread.start();

        try (final Socket ignored = new Socket("127.0.0.1", port)) {
            assertTrue(
                    handlerStarted.await(WAIT.toMillis(), TimeUnit.MILLISECONDS),
                    "the incoming connection should be handed to a handler");

            // destroy() must be called after the thread running the server has been stopped
            serverThread.interrupt();
            serverThread.join(WAIT);
            assertFalse(serverThread.isAlive(), "the server thread should stop when interrupted");
            assertTrue(serverSocket.isClosed(), "the server socket should be closed when the server thread stops");

            server.destroy();

            assertEquals(0, handlerInterrupted.getCount(), "the handler should have been interrupted");
            assertFalse(threadManager.getThreads().isEmpty(), "the handler should have run on a pool thread");
            threadManager.assertAllThreadsTerminated(WAIT);
        }
    }

    @Test
    void destroyWithoutConnections(@FreePort final int port) throws Exception {
        final RecordingThreadManager threadManager = new RecordingThreadManager();
        final PeerConnectionServer server = new PeerConnectionServer(
                threadManager, port, mock(InboundConnectionHandler.class), mock(SocketFactory.class), 4);

        assertDoesNotThrow(server::destroy, "destroying a server that never ran should work");
        threadManager.assertAllThreadsTerminated(WAIT);
    }

    @Test
    void destroyIsIdempotent(@FreePort final int port) {
        final PeerConnectionServer server = new PeerConnectionServer(
                new RecordingThreadManager(), port, mock(InboundConnectionHandler.class), mock(SocketFactory.class), 4);

        server.destroy();
        assertDoesNotThrow(server::destroy, "destroying twice should work");
    }
}
