// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.blocks.impl.streaming;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import com.hedera.hapi.block.internal.BlockItemSetBytes;
import com.hedera.hapi.block.internal.EndStreamBytes;
import com.hedera.hapi.block.internal.PublishStreamRequestBytes;
import com.hedera.hapi.block.internal.PublishStreamRequestBytes.RequestOneOfType;
import com.hedera.hapi.block.stream.BlockItem;
import com.hedera.node.app.blocks.impl.streaming.BlockNodePublisherConnection.PublisherBlockItemsRequest;
import com.hedera.node.app.blocks.impl.streaming.BlockNodePublisherConnection.PublisherRequest;
import com.hedera.node.app.blocks.impl.streaming.BlockNodePublisherConnection.SendRequestResult;
import com.hedera.node.app.blocks.impl.streaming.ConnectionId.ConnectionType;
import com.hedera.node.app.blocks.impl.streaming.config.BlockNodeConfiguration;
import com.hedera.node.app.blocks.impl.streaming.config.BlockNodeHelidonGrpcConfiguration;
import com.hedera.node.app.blocks.impl.streaming.config.BlockNodeHelidonHttpConfiguration;
import com.hedera.node.app.blocks.impl.streaming.obs.BlockStreamingObs;
import com.hedera.node.app.metrics.BlockStreamMetrics;
import com.hedera.node.app.spi.fixtures.util.LogCaptor;
import com.hedera.node.config.ConfigProvider;
import com.hedera.node.config.types.BlockStreamGrpcCompressionType;
import com.hedera.pbj.runtime.grpc.GrpcCall;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.config.extensions.test.fixtures.TestConfigBuilder;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodHandles.Lookup;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Method;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.apache.logging.log4j.LogManager;
import org.hiero.block.api.BlockEnd;
import org.hiero.block.api.PublishStreamRequest.EndStream;
import org.hiero.block.api.PublishStreamResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Component tests for BlockNodeConnection that use real worker threads.
 * These tests spawn actual worker threads and test end-to-end behavior with timing dependencies.
 */
@ExtendWith(MockitoExtension.class)
class BlockNodeStreamingConnectionComponentTest extends BlockNodeCommunicationTestBase {
    private static final long NODE_ID = 0L;
    private static final VarHandle streamingBlockNumberHandle;
    private static final VarHandle workerThreadRefHandle;
    private static final MethodHandle sendRequestHandle;
    private static final MethodHandle calculateRequestTimeoutHandle;

    static {
        try {
            final Lookup lookup = MethodHandles.lookup();
            final Class<?> streamingCls = BlockNodeStreamingConnection.class;
            final Class<?> publisherCls = BlockNodePublisherConnection.class;

            streamingBlockNumberHandle = MethodHandles.privateLookupIn(streamingCls, lookup)
                    .findVarHandle(streamingCls, "streamingBlockNumber", AtomicLong.class);
            workerThreadRefHandle = MethodHandles.privateLookupIn(streamingCls, lookup)
                    .findVarHandle(streamingCls, "workerThreadRef", AtomicReference.class);

            final Method sendRequest = publisherCls.getDeclaredMethod("sendRequest", PublisherRequest.class);
            sendRequest.setAccessible(true);
            sendRequestHandle = lookup.unreflect(sendRequest);

            final Method calculateRequestTimeout =
                    publisherCls.getDeclaredMethod("calculateRequestTimeout", long.class);
            calculateRequestTimeout.setAccessible(true);
            calculateRequestTimeoutHandle = lookup.unreflect(calculateRequestTimeout);
        } catch (final Exception e) {
            throw new RuntimeException(e);
        }
    }

    private BlockNodeStreamingConnection connection;
    private ConfigProvider configProvider;
    private BlockNodeConfiguration nodeConfig;
    private BlockNodeConnectionManager connectionManager;
    private BlockBufferService bufferService;
    private BlockStreamPublishBytesClient grpcServiceClient;
    private BlockStreamMetrics metrics;
    private GrpcCall<PublishStreamRequestBytes, PublishStreamResponse> requestCall;
    private ExecutorService pipelineExecutor;
    private BlockNodeClientFactory clientFactory;
    private AtomicInteger globalActiveStreamingConnectionCount;
    private AtomicInteger globalActiveObservingConnectionCount;
    private ExecutorService realExecutor;
    private BlockNodeStats stats;
    private BlockStreamingObs streamingObs;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void beforeEach() throws Exception {
        globalActiveStreamingConnectionCount = new AtomicInteger();
        globalActiveObservingConnectionCount = new AtomicInteger();
        stats = mock(BlockNodeStats.class);
        configProvider = createConfigProvider(createDefaultConfigProvider());
        nodeConfig = newBlockNodeConfig(8080, 1);
        connectionManager = mock(BlockNodeConnectionManager.class);
        bufferService = mock(BlockBufferService.class);
        grpcServiceClient = mock(BlockStreamPublishBytesClient.class);
        metrics = mock(BlockStreamMetrics.class);
        requestCall = mock(GrpcCall.class);
        pipelineExecutor = mock(ExecutorService.class);
        streamingObs = mock(BlockStreamingObs.class);

        // Set up default behavior for pipelineExecutor using a real executor
        realExecutor = Executors.newCachedThreadPool();
        lenient()
                .doAnswer(invocation -> {
                    final Runnable runnable = invocation.getArgument(0);
                    return realExecutor.submit(runnable);
                })
                .when(pipelineExecutor)
                .submit(any(Runnable.class));

        lenient()
                .doAnswer(invocation -> {
                    realExecutor.shutdown();
                    return null;
                })
                .when(pipelineExecutor)
                .shutdown();

        lenient()
                .doAnswer(invocation -> {
                    final long timeout = invocation.getArgument(0);
                    final TimeUnit unit = invocation.getArgument(1);
                    return realExecutor.awaitTermination(timeout, unit);
                })
                .when(pipelineExecutor)
                .awaitTermination(anyLong(), any(TimeUnit.class));

        clientFactory = mock(BlockNodeClientFactory.class);
        lenient()
                .doReturn(grpcServiceClient)
                .when(clientFactory)
                .createStreamingClient(
                        any(BlockNodeConfiguration.class),
                        any(Duration.class),
                        anyString(),
                        any(BlockStreamGrpcCompressionType.class));
        connection = new BlockNodeStreamingConnection(
                configProvider,
                new BlockNode(
                        configProvider,
                        nodeConfig,
                        globalActiveStreamingConnectionCount,
                        globalActiveObservingConnectionCount,
                        stats),
                connectionManager,
                bufferService,
                metrics,
                pipelineExecutor,
                null,
                clientFactory,
                NODE_ID,
                streamingObs);

        // Unlike unit tests, we do NOT set a fake worker thread here
        // This allows real worker threads to be spawned during tests

        lenient().doReturn(requestCall).when(grpcServiceClient).publishBlockStream(connection);
    }

    @AfterEach
    void afterEach() throws Exception {
        if (realExecutor != null) {
            realExecutor.shutdownNow();
        }

        // Set the connection to closed so the worker thread stops gracefully
        connection.updateConnectionState(ConnectionState.CLOSED);
        final AtomicReference<Thread> workerThreadRef = workerThreadRef();

        // Wait for worker thread to terminate
        final Thread workerThread = workerThreadRef.get();
        if (workerThread != null) {
            assertThat(workerThread.join(Duration.ofSeconds(2))).isTrue();
        }
    }

    @AfterAll
    static void afterAll() {
        // This test generates a lot of data that gets used in mocks. Mockito seems to hold on to this data even after
        // these tests have fully completed. Because of this, there is elevated memory utilization after this test class
        // is completed that can cause heap exhaustion. Thus, we force Mockito to clear out its data after all the
        // tests have finished.
        Mockito.framework().clearInlineMocks();
    }

    @Test
    void testConnectionWorkerLifecycle() throws Exception {
        final AtomicReference<Thread> workerThreadRef = workerThreadRef();
        workerThreadRef.set(null); // clear out the fake worker thread so a real one can be initialized

        openConnectionAndResetMocks();
        connection.updateConnectionState(ConnectionState.ACTIVE);

        // the act of having the connection go active will start the worker thread
        final Thread workerThread = workerThreadRef.get();
        assertThat(workerThread).isNotNull();
        assertThat(workerThread.isAlive()).isTrue();

        // set the connection state to closing. this will terminate the worker thread
        connection.updateConnectionState(ConnectionState.CLOSING);

        // Wait for worker thread to actually terminate
        assertThat(workerThread.join(Duration.ofSeconds(2))).isTrue();

        assertThat(workerThreadRef).hasNullValue();
        assertThat(workerThread.isAlive()).isFalse();
    }

    @Test
    void testWorkerConstructor_respectsMaxMessageSizeFromProtocolConfig() throws Exception {
        // Provide a protocol config with a smaller max message size than the hard cap
        final int softLimitBytes = 1_000_000;
        final int hardLimitBytes = 2_000_000;

        // Recreate connection with a protocol config that sets a smaller max message size
        final BlockNodeClientFactory localFactory = mock(BlockNodeClientFactory.class);
        lenient()
                .doReturn(grpcServiceClient)
                .when(localFactory)
                .createStreamingClient(
                        any(BlockNodeConfiguration.class),
                        any(Duration.class),
                        anyString(),
                        any(BlockStreamGrpcCompressionType.class));

        final BlockNodeConfiguration cfgWithMax = BlockNodeConfiguration.newBuilder()
                .address(nodeConfig.address())
                .streamingPort(nodeConfig.streamingPort())
                .servicePort(nodeConfig.servicePort())
                .priority(nodeConfig.priority())
                .messageSizeSoftLimitBytes(softLimitBytes)
                .messageSizeHardLimitBytes(hardLimitBytes)
                .clientGrpcConfig(BlockNodeHelidonGrpcConfiguration.DEFAULT)
                .clientHttpConfig(BlockNodeHelidonHttpConfiguration.DEFAULT)
                .build();

        connection = new BlockNodeStreamingConnection(
                configProvider,
                new BlockNode(
                        configProvider,
                        cfgWithMax,
                        globalActiveStreamingConnectionCount,
                        globalActiveObservingConnectionCount,
                        new BlockNodeStats()),
                connectionManager,
                bufferService,
                metrics,
                pipelineExecutor,
                null,
                localFactory,
                NODE_ID,
                streamingObs);

        // Ensure publish stream returns pipeline
        lenient().doReturn(requestCall).when(grpcServiceClient).publishBlockStream(connection);

        // These methods may be called during error handling (timing-dependent race condition)
        lenient().doReturn(5L).when(bufferService).getEarliestAvailableBlockNumber();
        lenient().doReturn(4L).when(bufferService).getHighestAckedBlockNumber();

        // Start the connection to trigger worker construction
        final AtomicReference<Thread> workerThreadRef = workerThreadRef();
        workerThreadRef.set(null);

        // Feed one item just over configuredMax to force fatal branch if limit not respected
        final AtomicLong streamingBlockNumber = streamingBlockNumber();
        streamingBlockNumber.set(5);
        final BlockState block = new BlockState(5, 2_000L);
        final BlockItem header = newBlockHeaderItem(5);
        block.addItem(header);
        // Slightly over configuredMax to ensure split/end if not honored
        final BlockItem tooLarge = newBlockTxItem(hardLimitBytes + 10);
        block.addItem(tooLarge);
        doReturn(block).when(bufferService).getBlockState(5);

        // Set up latch to wait for connection to close (error handling)
        final CountDownLatch connectionClosedLatch = new CountDownLatch(1);
        doAnswer(invocation -> {
                    connectionClosedLatch.countDown();
                    return null;
                })
                .when(connectionManager)
                .notifyConnectionClosed(connection);

        connection.initialize();
        connection.updateConnectionState(ConnectionState.ACTIVE);

        // Wait for connection to close due to oversized item
        assertThat(connectionClosedLatch.await(2, TimeUnit.SECONDS))
                .as("Connection should close due to oversized item")
                .isTrue();

        assertThat(connection.closeReason()).isEqualTo(CloseReason.INTERNAL_ERROR);

        // Should have sent header, then ended stream due to size violation under configured limit
        verify(requestCall, atLeastOnce()).sendRequest(any(PublishStreamRequestBytes.class), anyBoolean());
        verify(connectionManager).notifyConnectionClosed(connection);
    }

    @Test
    void testConnectionWorker_sendPendingRequest_multiItemRequestExceedsSoftLimit() throws Exception {
        final TestConfigBuilder cfgBuilder = createDefaultConfigProvider()
                .withValue("blockNode.streamingRequestPaddingBytes", "0")
                .withValue("blockNode.streamingRequestItemPaddingBytes", "0");
        configProvider = createConfigProvider(cfgBuilder);
        connection = new BlockNodeStreamingConnection(
                configProvider,
                new BlockNode(
                        configProvider,
                        nodeConfig,
                        globalActiveStreamingConnectionCount,
                        globalActiveObservingConnectionCount,
                        new BlockNodeStats()),
                connectionManager,
                bufferService,
                metrics,
                pipelineExecutor,
                null,
                clientFactory,
                NODE_ID,
                streamingObs);

        lenient().doReturn(requestCall).when(grpcServiceClient).publishBlockStream(connection);
        openConnectionAndResetMocks();
        final AtomicReference<Thread> workerThreadRef = workerThreadRef();
        workerThreadRef.set(null); // clear the fake worker thread
        final AtomicLong streamingBlockNumber = streamingBlockNumber();

        streamingBlockNumber.set(10);

        final BlockNodeConfiguration config = connection.configuration();
        // sanity check to make sure the sizes we are about to use are within the scope of the soft and hard limits
        assertThat(config.messageSizeSoftLimitBytes()).isEqualTo(2_097_152L); // soft limit = 2 MB
        assertThat(config.messageSizeHardLimitBytes()).isEqualTo(37_748_736L); // hard limit = 36 MB

        final BlockState block = new BlockState(10, 2_000L);
        doReturn(block).when(bufferService).getBlockState(10);
        /*
        Items 1, 2, and 3 are sized such that, given a request padding of 0 and an item padding of 0, during the pending
        request building phase where the size is estimated, the total estimated size will be exactly the soft limit size
        of 2_097_152. When we try to send the request, we will build the real PublishStreamRequest and validate the
        actual size. During this phase, the size will exceed the soft limit size (approximately 2_097_167). This will
        trigger a rebuilding of the pending request where the last item is removed to ensure the request adheres to the
        soft limit. The last item (item 3) will get sent in a subsequent request along with item 4.
         */
        final BlockItem item1 = newBlockTxItem(2_095_148);
        final BlockItem item2 = newBlockTxItem(997);
        final BlockItem item3 = newBlockTxItem(996);
        final BlockItem item4 = newBlockTxItem(1_500);

        block.addItem(item1);
        block.addItem(item2);
        block.addItem(item3);
        block.addItem(item4);
        block.closeBlock();

        // Single latch: wait for recordLatestBlockEndOfBlockSent (called in sendBlockEnd after sendRequest returns).
        // That implies END_OF_BLOCK was already sent. Without this we race and may verify before the metric is
        // recorded.
        final CountDownLatch latestBlockEndSentLatch = new CountDownLatch(1);
        doAnswer(invocation -> {
                    latestBlockEndSentLatch.countDown();
                    return null;
                })
                .when(metrics)
                .recordLatestBlockEndOfBlockSent(anyLong());

        connection.updateConnectionState(ConnectionState.ACTIVE);

        assertThat(latestBlockEndSentLatch.await(2, TimeUnit.SECONDS))
                .as("Worker thread should record latest block end-of-block sent")
                .isTrue();

        final ArgumentCaptor<PublishStreamRequestBytes> requestCaptor =
                ArgumentCaptor.forClass(PublishStreamRequestBytes.class);
        verify(requestCall, times(3)).sendRequest(requestCaptor.capture(), anyBoolean());
        assertThat(requestCaptor.getAllValues()).hasSize(3);
        final List<PublishStreamRequestBytes> requests = requestCaptor.getAllValues();

        final PublishStreamRequestBytes req1 = requests.get(0);
        assertThat(req1.blockItemsOrElse(BlockItemSetBytes.DEFAULT).blockItems())
                .hasSize(2)
                .containsExactly(toBytes(item1), toBytes(item2));

        final PublishStreamRequestBytes req2 = requests.get(1);
        assertThat(req2.blockItemsOrElse(BlockItemSetBytes.DEFAULT).blockItems())
                .hasSize(2)
                .containsExactly(toBytes(item3), toBytes(item4));

        final PublishStreamRequestBytes req3 = requests.get(2);
        assertThat(req3.endOfBlockOrElse(BlockEnd.DEFAULT).blockNumber()).isEqualTo(block.blockNumber());

        verify(metrics).recordMultiItemRequestExceedsSoftLimit();
        verify(metrics, times(3)).recordRequestLatency(eq(ConnectionType.BLOCK_STREAMING), anyLong());
        verify(metrics, times(2)).recordBlockItemsSent(2);
        verify(metrics, times(2))
                .recordPublisherRequestSent(ConnectionType.BLOCK_STREAMING, RequestOneOfType.BLOCK_ITEMS);
        verify(metrics).recordPublisherRequestSent(ConnectionType.BLOCK_STREAMING, RequestOneOfType.END_OF_BLOCK);
        verify(metrics, atLeastOnce()).recordRequestBlockItemCount(anyInt());
        verify(metrics, atLeastOnce()).recordRequestBytes(eq(ConnectionType.BLOCK_STREAMING), anyLong());
        verify(metrics, atLeastOnce()).recordStreamingBlockNumber(anyLong());
        verify(metrics, atLeastOnce()).recordLatestBlockEndOfBlockSent(anyLong());
        verify(connectionManager).notifyConnectionActive(connection);
        verifyNoMoreInteractions(metrics);
        verifyNoMoreInteractions(requestCall);
        verifyNoMoreInteractions(connectionManager);
    }

    @Test
    void testConnectionWorker_sendPendingRequest_singleItemRequestExceedsHardLimit() throws Exception {
        final TestConfigBuilder cfgBuilder = createDefaultConfigProvider()
                .withValue("blockNode.streamingRequestPaddingBytes", "0")
                .withValue("blockNode.streamingRequestItemPaddingBytes", "0");
        configProvider = createConfigProvider(cfgBuilder);
        connection = new BlockNodeStreamingConnection(
                configProvider,
                new BlockNode(
                        configProvider,
                        nodeConfig,
                        globalActiveStreamingConnectionCount,
                        globalActiveObservingConnectionCount,
                        new BlockNodeStats()),
                connectionManager,
                bufferService,
                metrics,
                pipelineExecutor,
                null,
                clientFactory,
                NODE_ID,
                streamingObs);

        lenient().doReturn(requestCall).when(grpcServiceClient).publishBlockStream(connection);
        openConnectionAndResetMocks();
        final AtomicReference<Thread> workerThreadRef = workerThreadRef();
        workerThreadRef.set(null); // clear the fake worker thread
        final AtomicLong streamingBlockNumber = streamingBlockNumber();

        streamingBlockNumber.set(10);

        final BlockNodeConfiguration config = connection.configuration();
        // sanity check to make sure the sizes we are about to use are within the scope of the soft and hard limits
        assertThat(config.messageSizeSoftLimitBytes()).isEqualTo(2_097_152L); // soft limit = 2 MB
        assertThat(config.messageSizeHardLimitBytes()).isEqualTo(37_748_736L); // hard limit = 36 MB

        final BlockState block = new BlockState(10, 2_000L);
        doReturn(block).when(bufferService).getBlockState(10);
        /*
        The item is sized such that, given a request padding of 0 and an item padding of 0, during the pending request
        building phase where the size is estimated, the total estimated size will be exactly the hard limit size
        of 37_748_736. When we try to send the request, we will build the real PublishStreamRequest and validate the
        actual size. During this phase, the size will exceed the hard limit size (approximately 37_748_746). Since it has
        exceeded the hard limit, the item will not get sent and the connection will be closed.
         */
        final BlockItem item = newBlockTxItem(37_748_731);

        block.addItem(item);

        // Wait for the close() path to complete; use notifyConnectionClosed since it is only called from close().
        final CountDownLatch connectionClosedLatch = new CountDownLatch(1);
        doAnswer(invocation -> {
                    connectionClosedLatch.countDown();
                    return null;
                })
                .when(connectionManager)
                .notifyConnectionClosed(connection);

        connection.updateConnectionState(ConnectionState.ACTIVE);

        // Wait for the worker thread to close the connection due to oversized item
        assertThat(connectionClosedLatch.await(2, TimeUnit.SECONDS))
                .as("Worker thread should close connection due to oversized item")
                .isTrue();

        final ArgumentCaptor<PublishStreamRequestBytes> requestCaptor =
                ArgumentCaptor.forClass(PublishStreamRequestBytes.class);
        verify(requestCall).sendRequest(requestCaptor.capture(), anyBoolean());
        assertThat(requestCaptor.getAllValues()).hasSize(1);
        final List<PublishStreamRequestBytes> requests = requestCaptor.getAllValues();
        final PublishStreamRequestBytes req1 = requests.getFirst();
        final EndStreamBytes endStream = req1.endStream();
        assertThat(endStream).isNotNull();
        assertThat(endStream.endCode()).isEqualTo(EndStream.Code.ERROR);

        assertThat(connection.closeReason()).isEqualTo(CloseReason.INTERNAL_ERROR);

        verify(metrics).recordRequestExceedsHardLimit();
        verify(metrics).recordPublisherRequestEndStreamSent(ConnectionType.BLOCK_STREAMING, EndStream.Code.ERROR);
        verify(metrics).recordRequestLatency(eq(ConnectionType.BLOCK_STREAMING), anyLong());
        verify(metrics).recordRequestBytes(eq(ConnectionType.BLOCK_STREAMING), anyLong());
        verify(metrics).recordPublisherRequestSent(ConnectionType.BLOCK_STREAMING, RequestOneOfType.END_STREAM);
        verify(metrics).recordConnectionClosed(ConnectionType.BLOCK_STREAMING, CloseReason.INTERNAL_ERROR);
        verify(requestCall).completeRequests();
        verify(bufferService).getEarliestAvailableBlockNumber();
        verify(bufferService).getHighestAckedBlockNumber();
        verify(connectionManager).notifyConnectionClosed(connection);
        verify(metrics, atLeastOnce()).recordStreamingBlockNumber(anyLong());
        verify(connectionManager).notifyConnectionActive(connection);
        verifyNoMoreInteractions(metrics);
        verifyNoMoreInteractions(requestCall);
        verifyNoMoreInteractions(connectionManager);
        verifyNoMoreInteractions(bufferService);
    }

    /**
     * Comprehensive test for multi-block streaming with deterministic randomness.
     * Uses a fixed seed to ensure reproducibility while exercising diverse cases.
     * <p>
     * Coverage:
     * - 10 blocks for various combinations
     * - 1 to 249 items per block
     * - Item sizes from 10 bytes to 2.5MB
     * - Proof sizes from 10 bytes to 2.5MB
     * <p>
     * Edge cases covered:
     * - Tiny items (10 bytes) that test overhead calculation
     * - Small items that batch together efficiently
     * - Medium items that partially fill requests
     * - Large items (>2MB) that exceed soft limit and need their own request
     * - Many items (100+) that test batching many small items
     * - Few items (1-2) that test minimal block case
     */
    @Test
    void testConnectionWorker_sendMultipleBlocks() throws InterruptedException {
        // Fixed seed for reproducibility - if this test fails, the seed ensures the exact same
        // sequence of values will be generated, making the failure reproducible.
        final long seed = 42L;
        final Random random = new Random(seed);

        openConnectionAndResetMocks();
        final AtomicReference<Thread> workerThreadRef = workerThreadRef();
        workerThreadRef.set(null);
        final AtomicLong streamingBlockNumber = streamingBlockNumber();

        final BlockNodeConfiguration config = connection.configuration();
        // Sanity check to make sure the sizes we are about to use are within the scope of the soft and hard limits
        assertThat(config.messageSizeSoftLimitBytes()).isEqualTo(2_097_152L); // soft limit = 2 MB
        assertThat(config.messageSizeHardLimitBytes()).isEqualTo(37_748_736L); // hard limit = 36 MB

        final int numBlocks = 10;
        // Items are added to the buffer in their serialized form (the production path); we retain those exact same
        // Bytes for the ordering assertion below so the test holds only a single copy of each item.
        final List<Bytes> allItems = new ArrayList<>();

        streamingBlockNumber.set(1L);

        // Create blocks with varying sizes to test edge cases
        final StringBuilder blockSummary =
                new StringBuilder("\n=== Blocks (seed=").append(seed).append(") ===\n");
        for (int i = 1; i <= numBlocks; i++) {
            final BlockState block = new BlockState(i, 2_000L);
            doReturn(block).when(bufferService).getBlockState(i);

            // Add header
            final BlockItem header = newBlockHeaderItem(i);
            final Bytes headerBytes = BlockItem.PROTOBUF.toBytes(header);
            block.addSerializedItem(headerBytes, header.item().kind());
            allItems.add(headerBytes);

            long blockTotalBytes = headerBytes.length();

            // Add 1 to 249 items of varying sizes (10 bytes to 2.5MB)
            final int numItems = 1 + random.nextInt(249);
            for (int j = 0; j < numItems; j++) {
                final int itemSize = 10 + random.nextInt(2_499_990);
                final BlockItem item = newBlockTxItem(itemSize);
                final Bytes itemBytes = BlockItem.PROTOBUF.toBytes(item);
                block.addSerializedItem(itemBytes, item.item().kind());
                allItems.add(itemBytes);
                blockTotalBytes += itemBytes.length();
            }

            // Add proof with varying size (10 bytes to 2.5MB)
            final BlockItem proof = newBlockProofItem(i, 10 + random.nextInt(2_499_990));
            final Bytes proofBytes = BlockItem.PROTOBUF.toBytes(proof);
            block.addSerializedItem(proofBytes, proof.item().kind());
            allItems.add(proofBytes);
            blockTotalBytes += proofBytes.length();

            block.closeBlock();

            final int totalBlockItems = numItems + 2; // +2 for header and proof
            blockSummary.append(String.format(
                    "Block %2d: %3d items, %6.2f MB%n", i, totalBlockItems, blockTotalBytes / 1_000_000.0));
        }
        blockSummary.append("=".repeat(50));

        // Print summary
        System.out.println(blockSummary);

        // No block after the last one - worker will sleep waiting for it until connection closes
        doReturn(null).when(bufferService).getBlockState(numBlocks + 1);
        // Worker checks if connection is too far behind during block switching - return earliest available block number
        lenient().doReturn(1L).when(bufferService).getEarliestAvailableBlockNumber();

        final ArgumentCaptor<PublishStreamRequestBytes> requestCaptor =
                ArgumentCaptor.forClass(PublishStreamRequestBytes.class);

        connection.updateConnectionState(ConnectionState.ACTIVE);

        // Wait up to 20 seconds for all block end messages to be sent
        verify(metrics, timeout(20_000).times(numBlocks))
                .recordPublisherRequestSent(ConnectionType.BLOCK_STREAMING, RequestOneOfType.END_OF_BLOCK);
        verify(requestCall, atLeast(numBlocks + 1)).sendRequest(requestCaptor.capture(), anyBoolean());

        // Stop the worker thread before verifying no more interactions
        connection.updateConnectionState(ConnectionState.CLOSING);
        final Thread workerThread = workerThreadRef.get();
        if (workerThread != null) {
            assertThat(workerThread.join(Duration.ofSeconds(2)))
                    .as("Worker thread should terminate within 2 seconds")
                    .isTrue();
        }

        final List<PublishStreamRequestBytes> requests = requestCaptor.getAllValues();
        assertThat(requests)
                .as("Should have at least one request per block plus one END_OF_BLOCK per block. Seed: " + seed)
                .hasSizeGreaterThanOrEqualTo(numBlocks * 2);

        // Verify all block ends were sent
        final Set<Long> expectedBlockNumbers = new HashSet<>();
        for (int i = 1; i <= numBlocks; i++) {
            expectedBlockNumbers.add((long) i);
        }
        final List<Bytes> blockItems = new ArrayList<>();

        for (final PublishStreamRequestBytes request : requests) {
            final BlockItemSetBytes bis = request.blockItems();
            if (bis != null) {
                blockItems.addAll(bis.blockItems());
            }
            final BlockEnd blockEnd = request.endOfBlock();
            if (blockEnd != null) {
                assertThat(expectedBlockNumbers.remove(blockEnd.blockNumber()))
                        .as("Unexpected or duplicate BlockEnd for block " + blockEnd.blockNumber() + ". Seed: " + seed)
                        .isTrue();
            }
        }

        assertThat(expectedBlockNumbers)
                .as("All blocks should have BlockEnd sent. Missing blocks. Seed: " + seed)
                .isEmpty();

        assertThat(blockItems)
                .as("All items should be received in correct order. Seed: " + seed)
                .containsExactly(allItems.toArray(Bytes[]::new));

        verify(metrics, times(requests.size())).recordRequestLatency(eq(ConnectionType.BLOCK_STREAMING), anyLong());
        verify(metrics, times(requests.size() - numBlocks))
                .recordPublisherRequestSent(ConnectionType.BLOCK_STREAMING, RequestOneOfType.BLOCK_ITEMS);

        final ArgumentCaptor<Integer> numItemsSentCaptor = ArgumentCaptor.forClass(Integer.class);
        verify(metrics, atLeastOnce()).recordBlockItemsSent(numItemsSentCaptor.capture());
        final int itemsSentCount = numItemsSentCaptor.getAllValues().stream().reduce(0, Integer::sum);
        assertThat(itemsSentCount).isEqualTo(allItems.size());

        verify(bufferService, atLeast(numBlocks + 1)).getBlockState(anyLong());
        verify(stats, times(numBlocks)).recordBlockProofSent(anyLong(), any(Instant.class));
        verify(metrics, atLeastOnce()).recordStreamingBlockNumber(anyLong());
        verify(metrics, atLeastOnce()).recordRequestBlockItemCount(anyInt());
        verify(metrics, atLeastOnce()).recordRequestBytes(eq(ConnectionType.BLOCK_STREAMING), anyLong());
        verify(metrics, atLeastOnce()).recordLatestBlockEndOfBlockSent(anyLong());
        verify(metrics, atLeastOnce()).recordHeaderSentToBlockEndSentLatency(anyLong());
        verify(connectionManager).notifyConnectionActive(connection);
        verifyNoMoreInteractions(metrics);
        verifyNoMoreInteractions(requestCall);
        verifyNoMoreInteractions(connectionManager);
        // Verify getEarliestAvailableBlockNumber() is called during block switching and potentially during shutdown.
        // The worker checks if the connection has fallen too far behind.
        verify(bufferService, atLeastOnce()).getEarliestAvailableBlockNumber();
        verifyNoMoreInteractions(bufferService);
    }

    @Test
    void testConnectionWorker_sendPendingRequest_multiItemRequestExceedsSoftLimit_lotsOfSmallItems() throws Exception {
        /*
        This test generates a lot of small items. The initial fast calculation to add items to the pending request will
        cause too many items to be added. When an attempt is made to send the pending request, we will detect that the
        actual size of the request is too large. When this happens, multiple items will be removed from the pending
        request to try to reach the size requirement. This test ensures that the requests contain the proper items in
        the proper order when we "unroll" a pending request multiple times.
         */
        final TestConfigBuilder cfgBuilder = createDefaultConfigProvider()
                .withValue("blockNode.streamingRequestPaddingBytes", "0")
                .withValue("blockNode.streamingRequestItemPaddingBytes", "0");
        configProvider = createConfigProvider(cfgBuilder);
        connection = new BlockNodeStreamingConnection(
                configProvider,
                new BlockNode(
                        configProvider,
                        nodeConfig,
                        globalActiveStreamingConnectionCount,
                        globalActiveObservingConnectionCount,
                        new BlockNodeStats()),
                connectionManager,
                bufferService,
                metrics,
                pipelineExecutor,
                null,
                clientFactory,
                NODE_ID,
                streamingObs);

        lenient().doReturn(requestCall).when(grpcServiceClient).publishBlockStream(connection);
        openConnectionAndResetMocks();
        final AtomicReference<Thread> workerThreadRef = workerThreadRef();
        workerThreadRef.set(null); // clear the fake worker thread
        final AtomicLong streamingBlockNumber = streamingBlockNumber();

        streamingBlockNumber.set(10);

        final BlockNodeConfiguration config = connection.configuration();
        // sanity check to make sure the sizes we are about to use are within the scope of the soft and hard limits
        assertThat(config.messageSizeSoftLimitBytes()).isEqualTo(2_097_152L); // soft limit = 2 MB
        assertThat(config.messageSizeHardLimitBytes()).isEqualTo(37_748_736L); // hard limit = 36 MB

        final BlockState block = new BlockState(10, 2_000L);
        doReturn(block).when(bufferService).getBlockState(10);

        final Map<Integer, BlockItem> items = new TreeMap<>();
        items.put(0, newBlockTxItem(2_095_148));
        items.put(1, newBlockTxItem(997));
        items.put(2, newBlockTxItem(950));

        for (int i = 3; i < 30; ++i) {
            items.put(i, newBlockTxItem(2));
        }

        items.forEach((_, item) -> block.addItem(item));
        block.closeBlock();

        final CountDownLatch latestBlockEndSentLatch = new CountDownLatch(1);
        doAnswer(_ -> {
                    latestBlockEndSentLatch.countDown();
                    return null;
                })
                .when(metrics)
                .recordLatestBlockEndOfBlockSent(anyLong());

        connection.updateConnectionState(ConnectionState.ACTIVE);

        assertThat(latestBlockEndSentLatch.await(2, TimeUnit.SECONDS))
                .as("Worker thread should record latest block end-of-block sent")
                .isTrue();

        final ArgumentCaptor<PublishStreamRequestBytes> requestCaptor =
                ArgumentCaptor.forClass(PublishStreamRequestBytes.class);
        verify(requestCall, times(3)).sendRequest(requestCaptor.capture(), anyBoolean());
        assertThat(requestCaptor.getAllValues()).hasSize(3);
        final List<PublishStreamRequestBytes> requests = requestCaptor.getAllValues();

        final Bytes[] expectedReq1Items = new Bytes[] {
            toBytes(items.get(0)),
            toBytes(items.get(1)),
            toBytes(items.get(2)),
            toBytes(items.get(3)),
            toBytes(items.get(4)),
            toBytes(items.get(5)),
            toBytes(items.get(6)),
            toBytes(items.get(7))
        };
        final PublishStreamRequestBytes req1 = requests.get(0);
        final List<Bytes> actualReq1Items =
                req1.blockItemsOrElse(BlockItemSetBytes.DEFAULT).blockItems();
        assertThat(actualReq1Items).hasSize(expectedReq1Items.length);
        for (int i = 0; i < expectedReq1Items.length; ++i) {
            final Bytes expected = expectedReq1Items[i];
            final Bytes actual = actualReq1Items.get(i);
            assertThat(actual)
                    .withFailMessage(
                            "Req 1 item at index %s does not match expected (expected: %s, actual: %s)",
                            i, expected, actual)
                    .isEqualTo(expected);
        }

        final Bytes[] expectedReq2Items = new Bytes[22];
        for (int i = 8; i < 30; ++i) {
            expectedReq2Items[i - 8] = toBytes(items.get(i));
        }
        final PublishStreamRequestBytes req2 = requests.get(1);
        final List<Bytes> actualReq2Items =
                req2.blockItemsOrElse(BlockItemSetBytes.DEFAULT).blockItems();
        assertThat(actualReq2Items).hasSize(expectedReq2Items.length);
        for (int i = 0; i < expectedReq2Items.length; ++i) {
            final Bytes expected = expectedReq2Items[i];
            final Bytes actual = actualReq2Items.get(i);
            assertThat(actual)
                    .withFailMessage(
                            "Req 2 item at index %s does not match expected (expected: %s, actual: %s)",
                            i, expected, actual)
                    .isEqualTo(expected);
        }

        final PublishStreamRequestBytes req3 = requests.get(2);
        assertThat(req3.endOfBlockOrElse(BlockEnd.DEFAULT).blockNumber()).isEqualTo(block.blockNumber());

        verify(metrics, times(6)).recordMultiItemRequestExceedsSoftLimit();
        verify(metrics, times(3)).recordRequestLatency(eq(ConnectionType.BLOCK_STREAMING), anyLong());
        verify(metrics, times(2)).recordBlockItemsSent(anyInt());
        verify(metrics, times(2))
                .recordPublisherRequestSent(ConnectionType.BLOCK_STREAMING, RequestOneOfType.BLOCK_ITEMS);
        verify(metrics).recordPublisherRequestSent(ConnectionType.BLOCK_STREAMING, RequestOneOfType.END_OF_BLOCK);
        verify(metrics, atLeastOnce()).recordRequestBlockItemCount(anyInt());
        verify(metrics, atLeastOnce()).recordRequestBytes(eq(ConnectionType.BLOCK_STREAMING), anyLong());
        verify(metrics, atLeastOnce()).recordStreamingBlockNumber(anyLong());
        verify(metrics, atLeastOnce()).recordLatestBlockEndOfBlockSent(anyLong());
        verify(connectionManager).notifyConnectionActive(connection);
        verifyNoMoreInteractions(metrics);
        verifyNoMoreInteractions(requestCall);
        verifyNoMoreInteractions(connectionManager);
    }

    @Test
    void testConnectionWorker_sendPendingRequest_lotsOfSmallItemsWithOneTooBig() throws Exception {
        /*
        This test generates a lot of small items. The initial fast calculation to add items to the pending request will
        cause too many items to be added. When an attempt is made to send the pending request, we will detect that the
        actual size of the request is too large. When this happens, multiple items will be removed from the pending
        request to try to reach the size requirement. This test ensures that the requests contain the proper items in
        the proper order when we "unroll" a pending request multiple times.
         */
        final TestConfigBuilder cfgBuilder = createDefaultConfigProvider()
                .withValue("blockNode.streamingRequestPaddingBytes", "0")
                .withValue("blockNode.streamingRequestItemPaddingBytes", "0");
        configProvider = createConfigProvider(cfgBuilder);
        connection = new BlockNodeStreamingConnection(
                configProvider,
                new BlockNode(
                        configProvider,
                        nodeConfig,
                        globalActiveStreamingConnectionCount,
                        globalActiveObservingConnectionCount,
                        new BlockNodeStats()),
                connectionManager,
                bufferService,
                metrics,
                pipelineExecutor,
                null,
                clientFactory,
                NODE_ID,
                streamingObs);

        lenient().doReturn(requestCall).when(grpcServiceClient).publishBlockStream(connection);
        openConnectionAndResetMocks();
        final AtomicReference<Thread> workerThreadRef = workerThreadRef();
        workerThreadRef.set(null); // clear the fake worker thread
        final AtomicLong streamingBlockNumber = streamingBlockNumber();

        streamingBlockNumber.set(10);

        final BlockNodeConfiguration config = connection.configuration();
        // sanity check to make sure the sizes we are about to use are within the scope of the soft and hard limits
        assertThat(config.messageSizeSoftLimitBytes()).isEqualTo(2_097_152L); // soft limit = 2 MB
        assertThat(config.messageSizeHardLimitBytes()).isEqualTo(37_748_736L); // hard limit = 36 MB

        final BlockState block = new BlockState(10, 2_000L);
        doReturn(block).when(bufferService).getBlockState(10);

        final Map<Integer, BlockItem> items = new TreeMap<>();
        items.put(0, newBlockTxItem(2_095_148));
        items.put(1, newBlockTxItem(997));
        items.put(2, newBlockTxItem(950));

        for (int i = 3; i < 14; ++i) {
            items.put(i, newBlockTxItem(2));
        }

        items.put(14, newBlockTxItem(40_000_000));

        items.forEach((_, item) -> block.addItem(item));

        block.closeBlock();

        final CountDownLatch connectionClosedLatch = new CountDownLatch(1);
        doAnswer(_ -> {
                    connectionClosedLatch.countDown();
                    return null;
                })
                .when(metrics)
                .recordConnectionClosed(any(ConnectionType.class), any(CloseReason.class));

        connection.updateConnectionState(ConnectionState.ACTIVE);

        assertThat(connectionClosedLatch.await(2, TimeUnit.SECONDS))
                .as("Worker thread should record latest block end-of-block sent")
                .isTrue();

        final ArgumentCaptor<PublishStreamRequestBytes> requestCaptor =
                ArgumentCaptor.forClass(PublishStreamRequestBytes.class);
        verify(requestCall, times(3)).sendRequest(requestCaptor.capture(), anyBoolean());
        assertThat(requestCaptor.getAllValues()).hasSize(3);
        final List<PublishStreamRequestBytes> requests = requestCaptor.getAllValues();

        final Bytes[] expectedReq1Items = new Bytes[] {
            toBytes(items.get(0)),
            toBytes(items.get(1)),
            toBytes(items.get(2)),
            toBytes(items.get(3)),
            toBytes(items.get(4)),
            toBytes(items.get(5)),
            toBytes(items.get(6)),
            toBytes(items.get(7))
        };
        final PublishStreamRequestBytes req1 = requests.get(0);
        final List<Bytes> actualReq1Items =
                req1.blockItemsOrElse(BlockItemSetBytes.DEFAULT).blockItems();
        assertThat(actualReq1Items).hasSize(expectedReq1Items.length);
        for (int i = 0; i < expectedReq1Items.length; ++i) {
            final Bytes expected = expectedReq1Items[i];
            final Bytes actual = actualReq1Items.get(i);
            assertThat(actual)
                    .withFailMessage(
                            "Req 1 item at index %s does not match expected (expected: %s, actual: %s)",
                            i, expected, actual)
                    .isEqualTo(expected);
        }

        final Bytes[] expectedReq2Items = new Bytes[] {
            toBytes(items.get(8)),
            toBytes(items.get(9)),
            toBytes(items.get(10)),
            toBytes(items.get(11)),
            toBytes(items.get(12)),
            toBytes(items.get(13)),
        };
        final PublishStreamRequestBytes req2 = requests.get(1);
        final List<Bytes> actualReq2Items =
                req2.blockItemsOrElse(BlockItemSetBytes.DEFAULT).blockItems();
        assertThat(actualReq2Items).hasSize(expectedReq2Items.length);
        for (int i = 0; i < expectedReq2Items.length; ++i) {
            final Bytes expected = expectedReq2Items[i];
            final Bytes actual = actualReq2Items.get(i);
            assertThat(actual)
                    .withFailMessage(
                            "Req 2 item at index %s does not match expected (expected: %s, actual: %s)",
                            i, expected, actual)
                    .isEqualTo(expected);
        }

        final PublishStreamRequestBytes req3 = requests.get(2);
        assertThat(req3.endStreamOrElse(EndStreamBytes.DEFAULT).endCode()).isEqualTo(EndStream.Code.ERROR);

        verify(metrics, times(6)).recordMultiItemRequestExceedsSoftLimit();
        verify(metrics, times(3)).recordRequestLatency(eq(ConnectionType.BLOCK_STREAMING), anyLong());
        verify(metrics, times(2)).recordBlockItemsSent(anyInt());
        verify(metrics, times(2))
                .recordPublisherRequestSent(ConnectionType.BLOCK_STREAMING, RequestOneOfType.BLOCK_ITEMS);
        verify(metrics).recordPublisherRequestSent(ConnectionType.BLOCK_STREAMING, RequestOneOfType.END_STREAM);
        verify(metrics).recordPublisherRequestEndStreamSent(ConnectionType.BLOCK_STREAMING, EndStream.Code.ERROR);
        verify(metrics, atLeastOnce()).recordRequestBlockItemCount(anyInt());
        verify(metrics, atLeastOnce()).recordRequestBytes(eq(ConnectionType.BLOCK_STREAMING), anyLong());
        verify(metrics, atLeastOnce()).recordStreamingBlockNumber(anyLong());
        verify(connectionManager).notifyConnectionActive(connection);
        verify(connectionManager).notifyConnectionClosed(connection);
        verify(metrics).recordRequestExceedsHardLimit();
        verify(metrics).recordConnectionClosed(ConnectionType.BLOCK_STREAMING, CloseReason.INTERNAL_ERROR);
        verify(requestCall).completeRequests();
        verifyNoMoreInteractions(metrics);
        verifyNoMoreInteractions(requestCall);
        verifyNoMoreInteractions(connectionManager);
    }

    @Test
    void testWorkerThread() throws Exception {
        openConnectionAndResetMocks();
        final AtomicReference<Thread> workerThreadRef = workerThreadRef();
        workerThreadRef.set(null); // clear the fake worker thread so a real one can be initialized

        final AtomicLong streamingBlockNumber = streamingBlockNumber();
        streamingBlockNumber.set(10);

        final BlockState block = new BlockState(10, 2_000L);
        final BlockItem header = newBlockHeaderItem(10);
        block.addItem(header);
        block.closeBlock(); // Close the block to force sending
        doReturn(block).when(bufferService).getBlockState(10);
        lenient().doReturn(null).when(bufferService).getBlockState(11L); // Next block doesn't exist

        // Use a latch on END_OF_BLOCK metric recording to ensure it's fully processed
        final CountDownLatch endOfBlockLatch = new CountDownLatch(1);
        doAnswer(invocation -> {
                    final RequestOneOfType type = invocation.getArgument(1);
                    if (type == RequestOneOfType.END_OF_BLOCK) {
                        endOfBlockLatch.countDown();
                    }
                    return null;
                })
                .when(metrics)
                .recordPublisherRequestSent(any(ConnectionType.class), any(RequestOneOfType.class));

        // Create the request pipeline before starting the worker thread
        connection.initialize();

        // Start the actual worker thread
        connection.updateConnectionState(ConnectionState.ACTIVE);

        // Wait for the worker thread to record END_OF_BLOCK metric
        assertThat(endOfBlockLatch.await(2, TimeUnit.SECONDS))
                .as("Worker thread should send the block header and EndOfBlock")
                .isTrue();

        assertThat(workerThreadRef).doesNotHaveNullValue();
        verify(requestCall, times(2)).sendRequest(any(PublishStreamRequestBytes.class), anyBoolean());
        verify(metrics).recordPublisherRequestSent(ConnectionType.BLOCK_STREAMING, RequestOneOfType.BLOCK_ITEMS);
        verify(metrics).recordPublisherRequestSent(ConnectionType.BLOCK_STREAMING, RequestOneOfType.END_OF_BLOCK);
        verify(metrics).recordBlockItemsSent(1);
        verify(metrics, times(2)).recordRequestLatency(eq(ConnectionType.BLOCK_STREAMING), anyLong());
    }

    @Test
    void testCloseAtBlockBoundary_noActiveBlock() throws Exception {
        // re-create the connection so we get the worker thread to run
        final long blockNumber = 10;
        // indicate we want to start with block 10, but don't add the block to the buffer

        connection = new BlockNodeStreamingConnection(
                configProvider,
                new BlockNode(
                        configProvider,
                        nodeConfig,
                        globalActiveStreamingConnectionCount,
                        globalActiveObservingConnectionCount,
                        new BlockNodeStats()),
                connectionManager,
                bufferService,
                metrics,
                pipelineExecutor,
                blockNumber, // start streaming with block 10
                clientFactory,
                NODE_ID,
                streamingObs);

        lenient().doReturn(requestCall).when(grpcServiceClient).publishBlockStream(connection);

        connection.initialize();
        connection.updateConnectionState(ConnectionState.ACTIVE); // this will start the worker thread

        final Thread workerThread = workerThreadRef().get();
        assertThat(workerThread).isNotNull();

        // signal to close at the block boundary
        connection.closeAtBlockBoundary(CloseReason.SHUTDOWN);

        // the worker should determine there is no block available to stream and with the flag enabled to close at the
        // nearest block boundary, the connection should be closed without sending any items

        // Wait for worker thread to complete (which means close is done)
        assertThat(workerThread.join(Duration.ofSeconds(2))).isTrue();

        // now the connection should be closed and all the items are sent
        assertThat(connection.currentState()).isEqualTo(ConnectionState.CLOSED);

        assertThat(connection.closeReason()).isEqualTo(CloseReason.SHUTDOWN);

        final ArgumentCaptor<PublishStreamRequestBytes> requestCaptor =
                ArgumentCaptor.forClass(PublishStreamRequestBytes.class);

        // only one request should be sent and it should be the EndStream message
        verify(requestCall).sendRequest(requestCaptor.capture(), anyBoolean());

        assertThat(requestCaptor.getAllValues()).hasSize(1);
        final PublishStreamRequestBytes req = requestCaptor.getAllValues().getFirst();
        final EndStreamBytes endStream = req.endStream();
        assertThat(endStream).isNotNull();
        assertThat(endStream.endCode()).isEqualTo(EndStream.Code.RESET);

        verify(requestCall).completeRequests();
        verify(bufferService, atLeastOnce()).getBlockState(blockNumber);
        verify(bufferService, atLeastOnce()).getEarliestAvailableBlockNumber();
        verify(bufferService).getHighestAckedBlockNumber();
        verify(metrics).recordConnectionOpened(ConnectionType.BLOCK_STREAMING);
        verify(metrics).recordRequestLatency(eq(ConnectionType.BLOCK_STREAMING), anyLong());
        verify(metrics).recordRequestBytes(eq(ConnectionType.BLOCK_STREAMING), anyLong());
        verify(metrics).recordPublisherRequestSent(ConnectionType.BLOCK_STREAMING, RequestOneOfType.END_STREAM);
        verify(metrics).recordPublisherRequestEndStreamSent(ConnectionType.BLOCK_STREAMING, EndStream.Code.RESET);
        verify(metrics).recordConnectionClosed(ConnectionType.BLOCK_STREAMING, CloseReason.SHUTDOWN);

        verifyNoMoreInteractions(metrics);
        verifyNoMoreInteractions(requestCall);
        verifyNoMoreInteractions(bufferService);
    }

    @Test
    void testCloseAtBlockBoundary_activeBlock() throws Exception {
        // re-create the connection so we get the worker thread to run
        final long blockNumber = 10;
        final BlockState block = new BlockState(blockNumber, 2_000L);
        lenient().when(bufferService.getBlockState(blockNumber)).thenReturn(block);

        connection = new BlockNodeStreamingConnection(
                configProvider,
                new BlockNode(
                        configProvider,
                        nodeConfig,
                        globalActiveStreamingConnectionCount,
                        globalActiveObservingConnectionCount,
                        new BlockNodeStats()),
                connectionManager,
                bufferService,
                metrics,
                pipelineExecutor,
                blockNumber, // start streaming with block 10
                clientFactory,
                NODE_ID,
                streamingObs);

        lenient().doReturn(requestCall).when(grpcServiceClient).publishBlockStream(connection);

        connection.initialize();
        connection.updateConnectionState(ConnectionState.ACTIVE); // this will start the worker thread

        final Thread workerThread = workerThreadRef().get();
        assertThat(workerThread).isNotNull();

        block.addItem(newBlockHeaderItem(blockNumber));
        block.addItem(newBlockTxItem(1_345));

        // now signal to close the connection at the block boundary
        connection.closeAtBlockBoundary(CloseReason.SHUTDOWN);

        // add more items including the proof and ensure they are all sent
        block.addItem(newBlockTxItem(5_039));
        block.addItem(newBlockTxItem(590));
        block.addItem(newBlockProofItem(blockNumber, 3_501));
        block.closeBlock();

        // Wait for worker thread to complete (which means close is done)
        assertThat(workerThread.join(Duration.ofSeconds(2))).isTrue();

        // now the connection should be closed and all the items are sent
        assertThat(connection.currentState()).isEqualTo(ConnectionState.CLOSED);

        assertThat(connection.closeReason()).isEqualTo(CloseReason.SHUTDOWN);

        final ArgumentCaptor<PublishStreamRequestBytes> requestCaptor =
                ArgumentCaptor.forClass(PublishStreamRequestBytes.class);

        /*
        There should be at least 3 requests.
        All items, in order are:
        1) Block header         <-+
        2) Signed transaction     |
        3) Signed transaction     +- 1 or more requests
        4) Signed transaction     |
        5) Block proof          <-+
        6) Block end            <--- single request
        7) EndStream with RESET <--- single request
         */

        verify(requestCall, atLeast(3)).sendRequest(requestCaptor.capture(), anyBoolean());
        final List<PublishStreamRequestBytes> requests = requestCaptor.getAllValues();

        final PublishStreamRequestBytes lastRequest = requests.getLast();
        final EndStreamBytes endStream = lastRequest.endStream();
        assertThat(endStream).isNotNull();
        assertThat(endStream.endCode()).isEqualTo(EndStream.Code.RESET);

        final PublishStreamRequestBytes secondToLastRequest = requests.get(requests.size() - 2);
        final BlockEnd blockEnd = secondToLastRequest.endOfBlock();
        assertThat(blockEnd).isNotNull();
        assertThat(blockEnd.blockNumber()).isEqualTo(blockNumber);

        // collect the block items
        final List<BlockItem> items = new ArrayList<>();
        for (int i = 0; i < requests.size() - 2; ++i) {
            final PublishStreamRequestBytes request = requests.get(i);
            final BlockItemSetBytes bis = request.blockItems();
            if (bis != null) {
                bis.blockItems().forEach(b -> items.add(parse(b)));
            }
        }

        // there should be 5 items
        assertThat(items).hasSize(5);
        for (int i = 0; i < 5; ++i) {
            final BlockItem blockItem = items.get(i);

            if (i == 0) {
                // the first item should be the block header
                final com.hedera.hapi.block.stream.output.BlockHeader header = blockItem.blockHeader();
                assertThat(header).isNotNull();
                assertThat(header.number()).isEqualTo(blockNumber);
            } else if (i == 4) {
                // the last item should be the block proof
                final com.hedera.hapi.block.stream.BlockProof proof = blockItem.blockProof();
                assertThat(proof).isNotNull();
                assertThat(proof.block()).isEqualTo(blockNumber);
            } else {
                // the other items should all be signed transactions
                assertThat(blockItem.signedTransaction()).isNotNull();
            }
        }

        verify(requestCall).completeRequests();
        verify(bufferService, atLeastOnce()).getBlockState(blockNumber);
        verify(bufferService).getEarliestAvailableBlockNumber();
        verify(bufferService).getHighestAckedBlockNumber();
        verify(metrics, atLeastOnce()).recordRequestBlockItemCount(anyInt());
        verify(metrics, atLeastOnce()).recordRequestBytes(eq(ConnectionType.BLOCK_STREAMING), anyLong());
        verify(metrics, atLeastOnce()).recordLatestBlockEndOfBlockSent(anyLong());
        verify(metrics, atLeastOnce()).recordHeaderSentToBlockEndSentLatency(anyLong());
        verify(metrics, atLeastOnce()).recordStreamingBlockNumber(anyLong());
        verify(metrics).recordConnectionOpened(ConnectionType.BLOCK_STREAMING);
        verify(metrics, atLeastOnce()).recordRequestLatency(eq(ConnectionType.BLOCK_STREAMING), anyLong());
        verify(metrics, atLeastOnce())
                .recordPublisherRequestSent(ConnectionType.BLOCK_STREAMING, RequestOneOfType.BLOCK_ITEMS);
        verify(metrics, atLeastOnce()).recordBlockItemsSent(anyInt());
        verify(metrics).recordPublisherRequestSent(ConnectionType.BLOCK_STREAMING, RequestOneOfType.END_OF_BLOCK);
        verify(metrics).recordPublisherRequestSent(ConnectionType.BLOCK_STREAMING, RequestOneOfType.END_STREAM);
        verify(metrics).recordPublisherRequestEndStreamSent(ConnectionType.BLOCK_STREAMING, EndStream.Code.RESET);
        verify(metrics).recordConnectionClosed(ConnectionType.BLOCK_STREAMING, CloseReason.SHUTDOWN);

        verifyNoMoreInteractions(metrics);
        verifyNoMoreInteractions(requestCall);
        verifyNoMoreInteractions(bufferService);
    }

    @Test
    void workerClosesAfterDeadlineWhenBlockNeverCloses() throws Exception {
        configProvider = createConfigProvider(
                createDefaultConfigProvider().withValue("blockNode.closeAtBlockBoundaryTimeout", "200ms"));
        final long blockNumber = 10;
        final BlockState block = new BlockState(blockNumber, 2_000L);
        block.addItem(newBlockHeaderItem(blockNumber));
        block.addItem(newBlockTxItem(1_345));
        lenient().when(bufferService.getBlockState(blockNumber)).thenReturn(block);

        connection = new BlockNodeStreamingConnection(
                configProvider,
                new BlockNode(
                        configProvider,
                        nodeConfig,
                        globalActiveStreamingConnectionCount,
                        globalActiveObservingConnectionCount,
                        new BlockNodeStats()),
                connectionManager,
                bufferService,
                metrics,
                pipelineExecutor,
                blockNumber,
                clientFactory,
                NODE_ID,
                streamingObs);
        lenient().doReturn(requestCall).when(grpcServiceClient).publishBlockStream(connection);

        connection.initialize();
        connection.updateConnectionState(ConnectionState.ACTIVE); // starts the worker thread
        final Thread workerThread = workerThreadRef().get();
        assertThat(workerThread).isNotNull();

        // the block is never closed, so the boundary is never reached
        connection.closeAtBlockBoundary(CloseReason.SHUTDOWN);

        assertThat(workerThread.join(Duration.ofSeconds(2))).isTrue();
        assertThat(connection.currentState()).isEqualTo(ConnectionState.CLOSED);
        assertThat(connection.closeReason()).isEqualTo(CloseReason.SHUTDOWN);
        final ArgumentCaptor<PublishStreamRequestBytes> requests =
                ArgumentCaptor.forClass(PublishStreamRequestBytes.class);
        verify(requestCall, atLeastOnce()).sendRequest(requests.capture(), anyBoolean());
        final PublishStreamRequestBytes lastRequest = requests.getAllValues().getLast();
        assertThat(lastRequest.endStream()).isNotNull();
        assertThat(lastRequest.endStream().endCode()).isEqualTo(EndStream.Code.RESET);
        verify(metrics, times(1)).recordConnectionClosed(ConnectionType.BLOCK_STREAMING, CloseReason.SHUTDOWN);
        verify(connectionManager, times(1)).notifyConnectionClosed(connection);
        verify(grpcServiceClient, times(1)).close();
        verify(pipelineExecutor, times(1)).shutdown();
    }

    @Test
    void closesAtOnceWhenOpenBlockIsNoLongerBuffered() throws Exception {
        final long blockNumber = 10;
        final BlockState block = new BlockState(blockNumber, 2_000L);
        block.addItem(newBlockHeaderItem(blockNumber));
        block.addItem(newBlockTxItem(1_345));
        final AtomicBoolean dropped = new AtomicBoolean(false);
        final CountDownLatch loaded = new CountDownLatch(1);
        lenient()
                .doAnswer(_ -> {
                    if (dropped.get()) {
                        return null;
                    }
                    loaded.countDown();
                    return block;
                })
                .when(bufferService)
                .getBlockState(blockNumber);
        connection = newConnectionStartingAt(blockNumber);

        final LogCaptor logCaptor = new LogCaptor(LogManager.getLogger(BlockNodeStreamingConnection.class));
        try {
            connection.initialize();
            connection.updateConnectionState(ConnectionState.ACTIVE); // starts the worker thread
            final Thread workerThread = workerThreadRef().get();
            assertThat(workerThread).isNotNull();
            assertThat(loaded.await(2, TimeUnit.SECONDS)).isTrue();

            // as on manager shutdown: the close is requested, then the buffer is cleared while the block is open
            connection.closeAtBlockBoundary(CloseReason.SHUTDOWN);
            dropped.set(true);

            assertThat(workerThread.join(Duration.ofSeconds(1))).isTrue();
        } finally {
            logCaptor.stopCapture();
        }
        assertThat(connection.currentState()).isEqualTo(ConnectionState.CLOSED);
        assertThat(connection.closeReason()).isEqualTo(CloseReason.SHUTDOWN);
        verify(grpcServiceClient, times(1)).close();
        verify(metrics, times(1)).recordConnectionClosed(ConnectionType.BLOCK_STREAMING, CloseReason.SHUTDOWN);
        verify(connectionManager, times(1)).notifyConnectionClosed(connection);
        assertThat(logCaptor.infoLogs())
                .anyMatch(log ->
                        log.contains("Block boundary unreachable (open block no longer buffered); closing connection"));
        assertThat(logCaptor.warnLogs()).noneMatch(log -> log.contains("before the close deadline"));
    }

    @Test
    void finishesSendingClosedBlockThatIsNoLongerBuffered() throws Exception {
        // nothing is sent before the block closes, so its items are still unsent when it is dropped
        configProvider =
                createConfigProvider(createDefaultConfigProvider().withValue("blockNode.maxRequestDelay", "1m"));
        final long blockNumber = 10;
        final BlockState block = new BlockState(blockNumber, 2_000L);
        block.addItem(newBlockHeaderItem(blockNumber));
        block.addItem(newBlockTxItem(1_345));
        block.addItem(newBlockProofItem(blockNumber, 3_501));
        final CountDownLatch loaded = new CountDownLatch(1);
        // the buffer drops the block as it closes, as when shutdown clears it after the freeze ACK wait timed out
        lenient()
                .doAnswer(_ -> {
                    if (block.isClosed()) {
                        return null;
                    }
                    loaded.countDown();
                    return block;
                })
                .when(bufferService)
                .getBlockState(blockNumber);
        connection = newConnectionStartingAt(blockNumber);

        final LogCaptor logCaptor = new LogCaptor(LogManager.getLogger(BlockNodeStreamingConnection.class));
        try {
            connection.initialize();
            connection.updateConnectionState(ConnectionState.ACTIVE); // starts the worker thread
            final Thread workerThread = workerThreadRef().get();
            assertThat(workerThread).isNotNull();
            assertThat(loaded.await(2, TimeUnit.SECONDS)).isTrue();

            connection.closeAtBlockBoundary(CloseReason.SHUTDOWN);
            block.closeBlock();

            assertThat(workerThread.join(Duration.ofSeconds(2))).isTrue();
        } finally {
            logCaptor.stopCapture();
        }
        assertThat(connection.currentState()).isEqualTo(ConnectionState.CLOSED);
        assertThat(connection.closeReason()).isEqualTo(CloseReason.SHUTDOWN);
        final ArgumentCaptor<PublishStreamRequestBytes> requestCaptor =
                ArgumentCaptor.forClass(PublishStreamRequestBytes.class);
        verify(requestCall, atLeast(3)).sendRequest(requestCaptor.capture(), anyBoolean());
        final List<PublishStreamRequestBytes> requests = requestCaptor.getAllValues();
        assertThat(requests.getLast().endStream()).isNotNull();
        assertThat(requests.getLast().endStream().endCode()).isEqualTo(EndStream.Code.RESET);
        assertThat(requests.get(requests.size() - 2).endOfBlock()).isNotNull();
        assertThat(requests.get(requests.size() - 2).endOfBlock().blockNumber()).isEqualTo(blockNumber);
        final List<BlockItem> items = new ArrayList<>();
        for (final PublishStreamRequestBytes request : requests.subList(0, requests.size() - 2)) {
            assertThat(request.blockItems()).isNotNull();
            request.blockItems().blockItems().forEach(b -> items.add(parse(b)));
        }
        assertThat(items).hasSize(3);
        assertThat(items.getFirst().blockHeader()).isNotNull();
        assertThat(items.getLast().blockProof()).isNotNull();
        assertThat(logCaptor.infoLogs())
                .anyMatch(log -> log.contains("Block boundary reached; closing connection (finished sending block)"));
        assertThat(logCaptor.warnLogs()).noneMatch(log -> log.contains("before the close deadline"));
    }

    @Test
    void finishesSendingBlockThatClosesWhileBeingLookedUp() throws Exception {
        configProvider =
                createConfigProvider(createDefaultConfigProvider().withValue("blockNode.maxRequestDelay", "1m"));
        final long blockNumber = 10;
        final BlockState block = new BlockState(blockNumber, 2_000L);
        block.addItem(newBlockHeaderItem(blockNumber));
        block.addItem(newBlockTxItem(1_345));
        block.addItem(newBlockProofItem(blockNumber, 3_501));
        final AtomicBoolean closeRequested = new AtomicBoolean(false);
        final CountDownLatch loaded = new CountDownLatch(1);
        // the block closes and leaves the buffer during the lookup, after the worker last saw it open
        lenient()
                .doAnswer(_ -> {
                    if (closeRequested.get()) {
                        block.closeBlock();
                        return null;
                    }
                    loaded.countDown();
                    return block;
                })
                .when(bufferService)
                .getBlockState(blockNumber);
        connection = newConnectionStartingAt(blockNumber);

        final LogCaptor logCaptor = new LogCaptor(LogManager.getLogger(BlockNodeStreamingConnection.class));
        try {
            connection.initialize();
            connection.updateConnectionState(ConnectionState.ACTIVE); // starts the worker thread
            final Thread workerThread = workerThreadRef().get();
            assertThat(workerThread).isNotNull();
            assertThat(loaded.await(2, TimeUnit.SECONDS)).isTrue();

            connection.closeAtBlockBoundary(CloseReason.SHUTDOWN);
            closeRequested.set(true);

            assertThat(workerThread.join(Duration.ofSeconds(2))).isTrue();
        } finally {
            logCaptor.stopCapture();
        }
        assertThat(block.isClosed()).isTrue();
        assertThat(connection.currentState()).isEqualTo(ConnectionState.CLOSED);
        assertThat(connection.closeReason()).isEqualTo(CloseReason.SHUTDOWN);
        final ArgumentCaptor<PublishStreamRequestBytes> requestCaptor =
                ArgumentCaptor.forClass(PublishStreamRequestBytes.class);
        verify(requestCall, atLeast(3)).sendRequest(requestCaptor.capture(), anyBoolean());
        final List<PublishStreamRequestBytes> requests = requestCaptor.getAllValues();
        assertThat(requests.getLast().endStream()).isNotNull();
        assertThat(requests.getLast().endStream().endCode()).isEqualTo(EndStream.Code.RESET);
        assertThat(requests.get(requests.size() - 2).endOfBlock()).isNotNull();
        assertThat(requests.get(requests.size() - 2).endOfBlock().blockNumber()).isEqualTo(blockNumber);
        final List<BlockItem> items = new ArrayList<>();
        for (final PublishStreamRequestBytes request : requests.subList(0, requests.size() - 2)) {
            assertThat(request.blockItems()).isNotNull();
            request.blockItems().blockItems().forEach(b -> items.add(parse(b)));
        }
        assertThat(items).hasSize(3);
        assertThat(items.getFirst().blockHeader()).isNotNull();
        assertThat(items.getLast().blockProof()).isNotNull();
        assertThat(logCaptor.infoLogs()).noneMatch(log -> log.contains("Block boundary unreachable"));
        assertThat(logCaptor.infoLogs())
                .anyMatch(log -> log.contains("Block boundary reached; closing connection (finished sending block)"));
    }

    /**
     * Tests InterruptedException handling during pipeline operation.
     */
    @Test
    void testSendRequest_interruptedException() throws Exception {
        openConnectionAndResetMocks();
        connection.updateConnectionState(ConnectionState.ACTIVE);

        final CountDownLatch threadBlockingLatch = new CountDownLatch(1);
        final CountDownLatch waitLatch = new CountDownLatch(1);
        final AtomicReference<RuntimeException> exceptionRef = new AtomicReference<>();

        // Make the pipeline block until interrupted
        doAnswer(invocation -> {
                    threadBlockingLatch.countDown(); // Signal that we've started blocking
                    try {
                        waitLatch.await(); // Block until interrupted
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException("Interrupted", e);
                    }
                    return null;
                })
                .when(requestCall)
                .sendRequest(any(), anyBoolean());

        final PublishStreamRequestBytes request = createRequest(newBlockHeaderItem());

        // Send request in a separate thread
        final Thread testThread = Thread.ofVirtual().start(() -> {
            try {
                sendRequest(new PublisherBlockItemsRequest(request, 1L, 1, 1, false, false, 3_000, 1));
            } catch (final RuntimeException e) {
                exceptionRef.set(e);
            }
        });

        assertThat(threadBlockingLatch.await(2, TimeUnit.SECONDS))
                .as("Thread should start blocking")
                .isTrue();

        // Interrupt the thread
        testThread.interrupt();

        // Wait for thread to complete
        assertThat(testThread.join(Duration.ofSeconds(2))).isTrue();

        // Verify exception was thrown
        assertThat(exceptionRef.get()).isNotNull();
        assertThat(exceptionRef.get().getMessage()).contains("Interrupted while sending request to block node");
        assertThat(exceptionRef.get().getCause()).isInstanceOf(InterruptedException.class);
    }

    /**
     * Tests InterruptedException handling when pipeline.onComplete() is interrupted during close.
     * Uses mocks to simulate an interruption without actually waiting, making the test fast.
     */
    @Test
    void testClose_onCompleteInterruptedException() throws Exception {
        openConnectionAndResetMocks();
        connection.updateConnectionState(ConnectionState.ACTIVE);

        // Create a mock Future that will throw InterruptedException when get() is called
        @SuppressWarnings("unchecked")
        final Future<Object> mockFuture = mock(Future.class);
        final AtomicBoolean isFirstCall = new AtomicBoolean(true);
        doAnswer(_ -> {
                    // for the first call, let it pass - this is the sending of EndStream.RESET
                    if (isFirstCall.compareAndSet(true, false)) {
                        return null;
                    } else {
                        // subsequent calls are for the close operation and should fail
                        throw new InterruptedException("Simulated interruption");
                    }
                })
                .when(mockFuture)
                .get(anyLong(), any(TimeUnit.class));

        // Set up the pipelineExecutor to return mock future
        doReturn(mockFuture).when(pipelineExecutor).submit(any(Runnable.class));

        // Close connection in a separate thread to verify interrupt status is restored
        final AtomicBoolean isInterrupted = new AtomicBoolean(false);
        final CountDownLatch latch = new CountDownLatch(1);
        Thread.ofVirtual().start(() -> {
            try {
                connection.close(CloseReason.CONNECTION_ERROR, true, EndStream.Code.RESET);
            } finally {
                isInterrupted.set(Thread.currentThread().isInterrupted());
                latch.countDown();
            }
        });

        // Wait for the close operation to complete
        assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();

        // Verify interruption was handled gracefully
        verify(mockFuture, times(2)).get(anyLong(), any(TimeUnit.class));
        verify(metrics).recordConnectionClosed(ConnectionType.BLOCK_STREAMING, CloseReason.CONNECTION_ERROR);

        // Connection should still be CLOSED despite interruption
        assertThat(connection.currentState()).isEqualTo(ConnectionState.CLOSED);

        assertThat(connection.closeReason()).isEqualTo(CloseReason.CONNECTION_ERROR);

        assertThat(isInterrupted.get()).isTrue();
    }

    @Test
    void testConnectionWorker_sendRequests() throws Exception {
        openConnectionAndResetMocks();
        final AtomicReference<Thread> workerThreadRef = workerThreadRef();
        workerThreadRef.set(null); // clear the fake worker thread
        final AtomicLong streamingBlockNumber = streamingBlockNumber();

        streamingBlockNumber.set(10);

        final BlockState block = new BlockState(10, 2_000L);

        doReturn(block).when(bufferService).getBlockState(10);

        final ArgumentCaptor<PublishStreamRequestBytes> requestCaptor =
                ArgumentCaptor.forClass(PublishStreamRequestBytes.class);

        connection.updateConnectionState(ConnectionState.ACTIVE);
        // sleep to let the worker detect the state change and start doing work
        Thread.sleep(100);

        // add the header to the block, then wait for the max request delay... a request with the header should be sent
        final BlockItem item1 = newBlockHeaderItem();
        block.addItem(item1);

        Thread.sleep(400);
        verify(requestCall, atLeastOnce()).sendRequest(requestCaptor.capture(), anyBoolean());
        final List<PublishStreamRequestBytes> requests1 = requestCaptor.getAllValues();
        reset(requestCall);

        assertThat(requests1).hasSize(1);
        assertRequestContainsItems(requests1.getFirst(), item1);

        // add multiple small items to the block and wait for them to be sent in one batch
        final BlockItem item2 = newBlockTxItem(15);
        final BlockItem item3 = newBlockTxItem(20);
        final BlockItem item4 = newBlockTxItem(50);
        block.addItem(item2);
        block.addItem(item3);
        block.addItem(item4);

        Thread.sleep(400);

        verify(requestCall, atLeastOnce()).sendRequest(requestCaptor.capture(), anyBoolean());
        final List<PublishStreamRequestBytes> requests2 = requestCaptor.getAllValues();
        reset(requestCall);
        requests2.removeAll(requests1);
        assertRequestContainsItems(requests2, item2, item3, item4);

        // add a large item and a smaller item
        final BlockItem item5 = newBlockTxItem(2_097_000);
        final BlockItem item6 = newBlockTxItem(1_000_250);
        block.addItem(item5);
        block.addItem(item6);

        Thread.sleep(500);

        verify(requestCall, times(2)).sendRequest(requestCaptor.capture(), anyBoolean());
        final List<PublishStreamRequestBytes> requests3 = requestCaptor.getAllValues();
        reset(requestCall);
        requests3.removeAll(requests1);
        requests3.removeAll(requests2);
        // there should be two requests since the items together exceed the max per request
        assertThat(requests3).hasSize(2);
        assertRequestContainsItems(requests3, item5, item6);

        // now add some more items and the block proof, then close the block
        // after these requests are sent, we should see the worker loop move to the next block
        final BlockItem item7 = newBlockTxItem(100);
        final BlockItem item8 = newBlockTxItem(250);
        final BlockItem item9 = newPreProofBlockStateChangesItem();
        final BlockItem item10 = newBlockProofItem(10, 1_420_910);
        block.addItem(item7);
        block.addItem(item8);
        block.addItem(item9);
        block.addItem(item10);
        block.closeBlock();

        Thread.sleep(500);

        verify(requestCall, atLeastOnce()).sendRequest(requestCaptor.capture(), anyBoolean());
        final List<PublishStreamRequestBytes> requests4 = requestCaptor.getAllValues();
        final int totalRequestsSent = requests4.size();
        final int endOfBlockRequest = 1;

        reset(requestCall);
        requests4.removeAll(requests1);
        requests4.removeAll(requests2);
        requests4.removeAll(requests3);
        assertRequestContainsItems(requests4, item7, item8, item9, item10);
        assertThat(requests4.getLast()).isEqualTo(createRequest(10));

        assertThat(streamingBlockNumber).hasValue(11);

        // Stop the worker thread before verifying no more interactions to avoid race conditions
        connection.updateConnectionState(ConnectionState.CLOSING);
        final Thread workerThread = workerThreadRef.get();
        if (workerThread != null) {
            assertThat(workerThread.join(Duration.ofSeconds(2))).isTrue();
        }

        verify(metrics, times(endOfBlockRequest))
                .recordPublisherRequestSent(ConnectionType.BLOCK_STREAMING, RequestOneOfType.END_OF_BLOCK);
        verify(metrics, times(totalRequestsSent - endOfBlockRequest))
                .recordPublisherRequestSent(ConnectionType.BLOCK_STREAMING, RequestOneOfType.BLOCK_ITEMS);
        verify(metrics, times(totalRequestsSent - endOfBlockRequest)).recordBlockItemsSent(anyInt());
        verify(metrics, times(totalRequestsSent)).recordRequestLatency(eq(ConnectionType.BLOCK_STREAMING), anyLong());
        verify(stats).recordBlockProofSent(eq(10L), any(Instant.class));
        verify(bufferService, atLeastOnce()).getBlockState(10);
        verify(bufferService, atLeastOnce()).getBlockState(11);
        verify(bufferService, atLeastOnce()).getEarliestAvailableBlockNumber();
        verify(metrics, atLeastOnce()).recordStreamingBlockNumber(anyLong());
        verify(metrics, atLeastOnce()).recordRequestBlockItemCount(anyInt());
        verify(metrics, atLeastOnce()).recordRequestBytes(eq(ConnectionType.BLOCK_STREAMING), anyLong());
        verify(metrics, atLeastOnce()).recordLatestBlockEndOfBlockSent(anyLong());
        verify(metrics, atLeastOnce()).recordHeaderSentToBlockEndSentLatency(anyLong());
        verify(connectionManager).notifyConnectionActive(connection);
        verifyNoMoreInteractions(metrics);
        verifyNoMoreInteractions(bufferService);
        verifyNoMoreInteractions(connectionManager);
        verifyNoMoreInteractions(requestCall);
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void testConnectionWorker_sendRequests_tooManyTimeouts() throws Exception {
        /*
        This test verifies that after 3 timeouts sending a request, the connection is closed. This test forces the
        timeout on "large" requests. Smaller requests are allowed to succeed, but large ones will time out.
         */
        final TestConfigBuilder cfgBuilder = createDefaultConfigProvider()
                .withValue("blockNode.operationTimeout.baseMillis", "1000")
                .withValue("blockNode.operationTimeout.microsPerKilobyte", "250")
                .withValue("blockNode.operationTimeout.maxMillis", "5000")
                .withValue("blockNode.operationTimeout.maxTimeoutsPerWindow", "3")
                .withValue("blockNode.operationTimeout.timeoutWindowDuration", "60s")
                .withValue("blockNode.maxRequestDelay", "25ms");
        configProvider = createConfigProvider(cfgBuilder);
        connection = new BlockNodeStreamingConnection(
                configProvider,
                new BlockNode(
                        configProvider,
                        nodeConfig,
                        globalActiveStreamingConnectionCount,
                        globalActiveObservingConnectionCount,
                        new BlockNodeStats()),
                connectionManager,
                bufferService,
                metrics,
                pipelineExecutor,
                null,
                clientFactory,
                NODE_ID,
                streamingObs);

        lenient().doReturn(requestCall).when(grpcServiceClient).publishBlockStream(connection);
        openConnectionAndResetMocks();
        final AtomicReference<Thread> workerThreadRef = workerThreadRef();
        workerThreadRef.set(null); // clear the fake worker thread
        final AtomicLong streamingBlockNumber = streamingBlockNumber();
        streamingBlockNumber.set(10);

        final BlockNodeConfiguration config = connection.configuration();
        // sanity check to make sure the sizes we are about to use are within the scope of the soft and hard limits
        assertThat(config.messageSizeSoftLimitBytes()).isEqualTo(2_097_152L); // soft limit = 2 MB
        assertThat(config.messageSizeHardLimitBytes()).isEqualTo(37_748_736L); // hard limit = 36 MB

        final BlockState block = new BlockState(10, 2_000L);
        doReturn(block).when(bufferService).getBlockState(10);

        doAnswer(inv -> {
                    final PublishStreamRequestBytes req = inv.getArgument(0);
                    final BlockItemSetBytes itemSet = req.blockItems();
                    if (itemSet != null) {
                        final List<Bytes> items = itemSet.blockItems();
                        long size = 0;
                        for (final Bytes bytes : items) {
                            size += bytes.length();
                        }

                        // if the request is large, then time it out
                        if (size > 5_000_000L) {
                            try {
                                Thread.sleep(10_000);
                            } catch (final InterruptedException _) {
                                // ignore
                            }
                        }
                    }

                    return null;
                })
                .when(requestCall)
                .sendRequest(any(PublishStreamRequestBytes.class), anyBoolean());

        final CountDownLatch waitLatch = new CountDownLatch(1);
        final ArgumentCaptor<CloseReason> closeReasonCaptor = ArgumentCaptor.forClass(CloseReason.class);
        doAnswer(_ -> {
                    waitLatch.countDown();
                    return null;
                })
                .when(metrics)
                .recordConnectionClosed(any(ConnectionType.class), closeReasonCaptor.capture());

        // Buffer every item before the worker starts, so each attempt batches the items the same way. If items are
        // added while the worker runs, a pause longer than maxRequestDelay between two adds sends the earlier items
        // in a request of their own, which changes the request counts verified below.
        block.addItem(newBlockHeaderItem());
        block.addItem(newBlockTxItem(10_240)); // 10 KB
        block.addItem(newBlockTxItem(5_242_880)); // 5 MB

        connection.updateConnectionState(ConnectionState.ACTIVE);

        assertThat(waitLatch.await(20, TimeUnit.SECONDS)).isTrue();

        assertThat(closeReasonCaptor.getValue()).isEqualTo(CloseReason.TIMEOUT);
        assertThat(connection.currentState().isTerminal()).isTrue();

        verify(metrics).recordConnectionClosed(ConnectionType.BLOCK_STREAMING, CloseReason.TIMEOUT);
        verify(metrics, times(3)).recordOperationTimeout(ConnectionType.BLOCK_STREAMING);
        verify(metrics, times(3)).recordRequestSendFailure(ConnectionType.BLOCK_STREAMING);
        verify(metrics, times(3)).recordStreamingBlockNumber(10L);
        verify(metrics, times(6))
                .recordPublisherRequestSent(ConnectionType.BLOCK_STREAMING, RequestOneOfType.BLOCK_ITEMS);
        verify(metrics).recordPublisherRequestSent(ConnectionType.BLOCK_STREAMING, RequestOneOfType.END_STREAM);
        verify(metrics, times(6)).recordBlockItemsSent(anyInt());
        verify(metrics, times(6)).recordRequestBlockItemCount(anyInt());
        verify(metrics, times(7)).recordRequestBytes(eq(ConnectionType.BLOCK_STREAMING), anyLong());
        verify(metrics, times(4)).recordRequestLatency(eq(ConnectionType.BLOCK_STREAMING), anyLong());
        verify(metrics).recordPublisherRequestEndStreamSent(ConnectionType.BLOCK_STREAMING, EndStream.Code.ERROR);
        verify(requestCall, times(7)).sendRequest(any(PublishStreamRequestBytes.class), anyBoolean());
        verify(requestCall).completeRequests();
        verifyNoMoreInteractions(requestCall);
        verifyNoMoreInteractions(metrics);
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void testConnectionWorker_sendBlockEnd_timeout() throws Exception {
        final TestConfigBuilder cfgBuilder = createDefaultConfigProvider()
                .withValue("blockNode.operationTimeout.baseMillis", "1000")
                .withValue("blockNode.operationTimeout.microsPerKilobyte", "250")
                .withValue("blockNode.operationTimeout.maxMillis", "5000")
                .withValue("blockNode.operationTimeout.maxTimeoutsPerWindow", "3")
                .withValue("blockNode.operationTimeout.timeoutWindowDuration", "60s")
                .withValue("blockNode.maxRequestDelay", "25ms");
        configProvider = createConfigProvider(cfgBuilder);
        connection = new BlockNodeStreamingConnection(
                configProvider,
                new BlockNode(
                        configProvider,
                        nodeConfig,
                        globalActiveStreamingConnectionCount,
                        globalActiveObservingConnectionCount,
                        new BlockNodeStats()),
                connectionManager,
                bufferService,
                metrics,
                pipelineExecutor,
                null,
                clientFactory,
                NODE_ID,
                streamingObs);

        lenient().doReturn(requestCall).when(grpcServiceClient).publishBlockStream(connection);
        openConnectionAndResetMocks();
        final AtomicReference<Thread> workerThreadRef = workerThreadRef();
        workerThreadRef.set(null); // clear the fake worker thread
        final AtomicLong streamingBlockNumber = streamingBlockNumber();
        streamingBlockNumber.set(10);

        final BlockState block = new BlockState(10, 2_000L);
        doReturn(block).when(bufferService).getBlockState(10);
        doReturn(new BlockState(11, 2_000L)).when(bufferService).getBlockState(11);

        final AtomicBoolean isFirstBlockEnd = new AtomicBoolean(true);
        doAnswer(inv -> {
                    final PublishStreamRequestBytes req = inv.getArgument(0);
                    if (req.endOfBlock() != null && isFirstBlockEnd.compareAndSet(true, false)) {
                        // timeout the first EndOfBlock send
                        try {
                            Thread.sleep(10_000);
                        } catch (final InterruptedException _) {
                            // ignore
                        }
                    }

                    return null;
                })
                .when(requestCall)
                .sendRequest(any(PublishStreamRequestBytes.class), anyBoolean());

        final CountDownLatch waitLatch = new CountDownLatch(1);
        doAnswer(_ -> {
                    waitLatch.countDown();
                    return null;
                })
                .when(metrics)
                .recordLatestBlockEndOfBlockSent(10);

        final ArgumentCaptor<PublishStreamRequestBytes> requestCaptor =
                ArgumentCaptor.forClass(PublishStreamRequestBytes.class);

        final Bytes header = BlockItem.PROTOBUF.toBytes(newBlockHeaderItem(10));
        final Bytes item1 = BlockItem.PROTOBUF.toBytes(newBlockTxItem(10_240)); // 10 KB item
        final Bytes item2 = BlockItem.PROTOBUF.toBytes(newBlockTxItem(5_242_880)); // 5 MB item
        final Bytes footer = BlockItem.PROTOBUF.toBytes(newBlockFooter());
        final Bytes proof = BlockItem.PROTOBUF.toBytes(newBlockProofItem(10, 1024));
        // Buffer every item before the worker starts, so each attempt batches the items the same way. If items are
        // added while the worker runs, a pause longer than maxRequestDelay between two adds sends the earlier items
        // in a request of their own, which changes the request counts verified below.
        block.addSerializedItem(header, BlockItem.ItemOneOfType.BLOCK_HEADER);
        block.addSerializedItem(item1, BlockItem.ItemOneOfType.SIGNED_TRANSACTION);
        block.addSerializedItem(item2, BlockItem.ItemOneOfType.SIGNED_TRANSACTION);
        block.addSerializedItem(footer, BlockItem.ItemOneOfType.BLOCK_FOOTER);
        block.addSerializedItem(proof, BlockItem.ItemOneOfType.BLOCK_PROOF);
        block.closeBlock();

        connection.updateConnectionState(ConnectionState.ACTIVE);

        assertThat(waitLatch.await(20, TimeUnit.SECONDS)).isTrue();
        assertThat(connection.currentState()).isEqualTo(ConnectionState.ACTIVE);

        /*
        For the block, we expect a total of 4 requests:
        Request 1: Header + Item 1
        Request 2: Item 2
        Request 3: Footer + Proof
        Request 4: Block End

        The first time we try to send the block end, we will artificially cause a timeout. This will cause the block to
        be resent in its entirety. Because of this, we expect a total of 8 requests to be sent with requests 1-4 and
        requests 5-8 being replicas of each other.
         */
        verify(requestCall, times(8)).sendRequest(requestCaptor.capture(), anyBoolean());
        final List<PublishStreamRequestBytes> requests = requestCaptor.getAllValues();
        assertThat(requests).hasSize(8);
        final PublishStreamRequestBytes req1 = requests.get(0);
        assertThat(req1.blockItems()).isNotNull();
        assertThat(req1.blockItems().blockItems()).containsExactly(header, item1);
        final PublishStreamRequestBytes req2 = requests.get(1);
        assertThat(req2.blockItems()).isNotNull();
        assertThat(req2.blockItems().blockItems()).containsExactly(item2);
        final PublishStreamRequestBytes req3 = requests.get(2);
        assertThat(req3.blockItems()).isNotNull();
        assertThat(req3.blockItems().blockItems()).containsExactly(footer, proof);
        final PublishStreamRequestBytes req4 = requests.get(3);
        assertThat(req4.endOfBlock()).isNotNull();
        final PublishStreamRequestBytes req5 = requests.get(4);
        assertThat(req5.blockItems()).isNotNull();
        assertThat(req5.blockItems().blockItems()).containsExactly(header, item1);
        final PublishStreamRequestBytes req6 = requests.get(5);
        assertThat(req6.blockItems()).isNotNull();
        assertThat(req6.blockItems().blockItems()).containsExactly(item2);
        final PublishStreamRequestBytes req7 = requests.get(6);
        assertThat(req7.blockItems()).isNotNull();
        assertThat(req7.blockItems().blockItems()).containsExactly(footer, proof);
        final PublishStreamRequestBytes req8 = requests.get(7);
        assertThat(req8.endOfBlock()).isNotNull();

        // recording of the block end being sent will only happen once, since the other time failed
        verify(metrics, times(2))
                .recordPublisherRequestSent(ConnectionType.BLOCK_STREAMING, RequestOneOfType.END_OF_BLOCK);
        // similarly, there are only 7 out of 8 successful requests that will have latency recorded
        verify(metrics, times(7)).recordRequestLatency(eq(ConnectionType.BLOCK_STREAMING), anyLong());
        verify(metrics, times(6))
                .recordPublisherRequestSent(ConnectionType.BLOCK_STREAMING, RequestOneOfType.BLOCK_ITEMS);
        verify(metrics, times(6)).recordBlockItemsSent(anyInt());
        verify(metrics, times(6)).recordRequestBlockItemCount(anyInt());
        verify(metrics, times(8)).recordRequestBytes(eq(ConnectionType.BLOCK_STREAMING), anyLong());
        verify(metrics).recordRequestSendFailure(ConnectionType.BLOCK_STREAMING);
        verify(metrics).recordOperationTimeout(ConnectionType.BLOCK_STREAMING);
        verify(metrics, times(2)).recordStreamingBlockNumber(10);
        verify(metrics).recordHeaderSentToBlockEndSentLatency(anyLong());
        verify(requestCall, times(8)).sendRequest(any(PublishStreamRequestBytes.class), anyBoolean());
        verifyNoMoreInteractions(requestCall);
        verifyNoMoreInteractions(metrics);
    }

    @ParameterizedTest
    @MethodSource("calculateRequestTimeoutParams")
    void testConnectionWorker_calculateRequestTimeout(final long payloadSize, final long expectedTimeoutMillis)
            throws Throwable {
        final TestConfigBuilder cfgBuilder = createDefaultConfigProvider()
                .withValue("blockNode.operationTimeout.baseMillis", "2000")
                .withValue("blockNode.operationTimeout.microsPerKilobyte", "250")
                .withValue("blockNode.operationTimeout.maxMillis", "30000");
        configProvider = createConfigProvider(cfgBuilder);
        connection = new BlockNodeStreamingConnection(
                configProvider,
                new BlockNode(
                        configProvider,
                        nodeConfig,
                        globalActiveStreamingConnectionCount,
                        globalActiveObservingConnectionCount,
                        new BlockNodeStats()),
                connectionManager,
                bufferService,
                metrics,
                pipelineExecutor,
                null,
                clientFactory,
                NODE_ID,
                streamingObs);

        final long timeoutMillis = invokeCalculateRequestTimestamp(payloadSize);
        assertThat(timeoutMillis).isEqualTo(expectedTimeoutMillis);
    }

    static Stream<Arguments> calculateRequestTimeoutParams() {
        return Stream.of(
                Arguments.of(100L, 2_000L), // 100 B
                Arguments.of(1_024L, 2_000L), // 1 KB
                Arguments.of(10_240L, 2_002L), // 10 KB
                Arguments.of(102_400L, 2_025L), // 100 KB
                Arguments.of(256_000L, 2_062L), // 250 KB
                Arguments.of(512_000L, 2_125L), // 512 KB
                Arguments.of(1_048_576L, 2_256L), // 1 MB
                Arguments.of(2_097_152L, 2_512L), // 2 MB
                Arguments.of(5_242_880L, 3_280L), // 5 MB
                Arguments.of(10_485_760L, 4_560L), // 10 MB
                Arguments.of(15_728_640L, 5_840L), // 15 MB
                Arguments.of(20_971_520L, 7_120L), // 20 MB
                Arguments.of(26_214_400L, 8_400L), // 25 MB
                Arguments.of(41_943_040L, 12_240L), // 40 MB
                Arguments.of(52_428_800L, 14_800L), // 50 MB
                Arguments.of(62_914_560L, 17_360L), // 60 MB
                Arguments.of(78_643_200L, 21_200L), // 75 MB
                Arguments.of(104_857_600L, 27_600L), // 100 MB
                Arguments.of(131_072_000L, 30_000L), // 125 MB
                Arguments.of(157_286_400L, 30_000L), // 150 MB
                Arguments.of(183_500_800L, 30_000L), // 175 MB
                Arguments.of(209_715_200L, 30_000L), // 200 MB
                Arguments.of(235_929_600L, 30_000L), // 225 MB
                Arguments.of(262_144_000L, 30_000L) // 250 MB
                );
    }

    // Utilities

    private BlockNodeStreamingConnection newConnectionStartingAt(final long blockNumber) {
        final BlockNodeStreamingConnection newConnection = new BlockNodeStreamingConnection(
                configProvider,
                new BlockNode(
                        configProvider,
                        nodeConfig,
                        globalActiveStreamingConnectionCount,
                        globalActiveObservingConnectionCount,
                        new BlockNodeStats()),
                connectionManager,
                bufferService,
                metrics,
                pipelineExecutor,
                blockNumber,
                clientFactory,
                NODE_ID,
                streamingObs);
        lenient().doReturn(requestCall).when(grpcServiceClient).publishBlockStream(newConnection);
        return newConnection;
    }

    private void openConnectionAndResetMocks() {
        connection.initialize();
        // reset the mocks interactions to remove tracked interactions as a result of starting the connection
        reset(connectionManager, requestCall, bufferService, metrics);
    }

    private AtomicLong streamingBlockNumber() {
        return (AtomicLong) streamingBlockNumberHandle.get(connection);
    }

    @SuppressWarnings("unchecked")
    private AtomicReference<Thread> workerThreadRef() {
        return (AtomicReference<Thread>) workerThreadRefHandle.get(connection);
    }

    private long invokeCalculateRequestTimestamp(final long payloadSizeInBytes) throws Throwable {
        return (long) calculateRequestTimeoutHandle.invoke(connection, payloadSizeInBytes);
    }

    private SendRequestResult sendRequest(final PublisherRequest request) {
        return sendRequest(connection, request);
    }

    private SendRequestResult sendRequest(
            final BlockNodeStreamingConnection connection, final PublisherRequest request) {
        try {
            return (SendRequestResult) sendRequestHandle.invoke(connection, request);
        } catch (final Throwable e) {
            if (e instanceof final RuntimeException re) {
                throw re;
            } else {
                throw new RuntimeException(e);
            }
        }
    }

    private void assertRequestContainsItems(final PublishStreamRequestBytes request, final BlockItem... expectedItems) {
        assertRequestContainsItems(List.of(request), expectedItems);
    }

    private void assertRequestContainsItems(
            final List<PublishStreamRequestBytes> requests, final BlockItem... expectedItems) {
        final List<Bytes> actualItems = new ArrayList<>();
        for (final PublishStreamRequestBytes request : requests) {
            final BlockItemSetBytes bis = request.blockItems();
            if (bis != null) {
                actualItems.addAll(bis.blockItems());
            }
        }

        assertThat(actualItems).hasSize(expectedItems.length);

        for (int i = 0; i < actualItems.size(); ++i) {
            final Bytes actualItem = actualItems.get(i);
            final Bytes expectedItem = toBytes(expectedItems[i]);
            assertThat(actualItem)
                    .withFailMessage("Block item at index " + i + " different. Expected: " + expectedItem
                            + " but found " + actualItem)
                    .isEqualTo(expectedItem);
        }
    }

    private Bytes toBytes(final BlockItem item) {
        return BlockItem.PROTOBUF.toBytes(item);
    }

    private BlockItem parse(final Bytes bytes) {
        try {
            return BlockItem.PROTOBUF.parse(bytes);
        } catch (final com.hedera.pbj.runtime.ParseException e) {
            throw new RuntimeException(e);
        }
    }
}
