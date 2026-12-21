// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.blocks.impl.streaming;

import static com.hedera.node.app.blocks.impl.streaming.BlockTestUtils.generateBlockItems;
import static com.hedera.node.app.blocks.impl.streaming.BlockTestUtils.generateRandomBlocks;
import static com.hedera.node.app.blocks.impl.streaming.BlockTestUtils.newBlockHeader;
import static com.hedera.node.app.blocks.impl.streaming.BlockTestUtils.writeBlockToDisk;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.doubleThat;
import static org.mockito.ArgumentMatchers.longThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.hedera.hapi.block.internal.BufferedBlock;
import com.hedera.hapi.block.stream.BlockItem;
import com.hedera.hapi.block.stream.BlockItem.ItemOneOfType;
import com.hedera.hapi.block.stream.output.BlockHeader;
import com.hedera.node.app.blocks.impl.streaming.BlockBufferService.PruneResult;
import com.hedera.node.app.blocks.impl.streaming.config.BlockNodeEndpoint;
import com.hedera.node.app.blocks.impl.streaming.obs.BlockStreamingObs;
import com.hedera.node.app.metrics.BlockStreamMetrics;
import com.hedera.node.config.ConfigProvider;
import com.hedera.node.config.VersionedConfigImpl;
import com.hedera.node.config.VersionedConfiguration;
import com.hedera.node.config.data.BlockBufferConfig;
import com.hedera.node.config.data.BlockStreamConfig;
import com.hedera.node.config.testfixtures.HederaTestConfigBuilder;
import com.hedera.node.config.types.BlockStreamWriterMode;
import com.hedera.node.config.types.StreamMode;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.config.api.Configuration;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodHandles.Lookup;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Method;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.time.Instant;
import java.util.AbstractList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.MockedConstruction;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class BlockBufferServiceTest extends BlockNodeCommunicationTestBase {

    private static final String testDir = "testDir";
    private static final File testDirFile = new File(testDir);
    private static final int ACK_EXPIRATION_SECONDS = 3;

    private static final VarHandle execSvcHandle;
    private static final VarHandle blockBufferHandle;
    private static final VarHandle backPressureFutureRefHandle;
    private static final VarHandle lastPruningResultRefHandle;
    private static final VarHandle isStartedHandle;
    private static final MethodHandle checkBufferHandle;
    private static final MethodHandle persistBufferHandle;
    private static final MethodHandle maxBufferedBytesHandle;

    static {
        try {
            final Class<?> cls = BlockBufferService.class;
            final Lookup lookup = MethodHandles.privateLookupIn(cls, MethodHandles.lookup());

            blockBufferHandle = lookup.findVarHandle(cls, "blockBuffer", ConcurrentMap.class);
            execSvcHandle = lookup.findVarHandle(cls, "execSvc", ScheduledExecutorService.class);
            backPressureFutureRefHandle =
                    lookup.findVarHandle(cls, "backpressureCompletableFutureRef", AtomicReference.class);
            lastPruningResultRefHandle = lookup.findVarHandle(cls, "lastPruningResultRef", AtomicReference.class);
            isStartedHandle = lookup.findVarHandle(cls, "isStarted", AtomicBoolean.class);

            final Method checkBufferMethod = cls.getDeclaredMethod("checkBuffer");
            checkBufferMethod.setAccessible(true);
            checkBufferHandle = lookup.unreflect(checkBufferMethod);

            final Method persisBufferMethod = cls.getDeclaredMethod("persistBuffer");
            persisBufferMethod.setAccessible(true);
            persistBufferHandle = lookup.unreflect(persisBufferMethod);

            final Method maxBufferedBytesMethod = cls.getDeclaredMethod("maxBufferedBytes");
            maxBufferedBytesMethod.setAccessible(true);
            maxBufferedBytesHandle = lookup.unreflect(maxBufferedBytesMethod);
        } catch (final Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static final long TEST_BLOCK_NUMBER = 1L;
    private static final long TEST_BLOCK_NUMBER2 = 2L;

    @Mock
    private ConfigProvider configProvider;

    @Mock
    private VersionedConfiguration versionedConfiguration;

    @Mock
    private BlockStreamConfig blockStreamConfig;

    @Mock
    private BlockBufferConfig blockBufferConfig;

    @Mock
    private BlockStreamMetrics blockStreamMetrics;

    @Mock
    private BlockStreamingObs streamingObs;

    private BlockNodeEndpoint bn1StreamingEndpoint;
    private BlockNodeEndpoint bn2StreamingEndpoint;
    private BlockNodeEndpoint bn3StreamingEndpoint;
    private BlockNodeEndpoint bn4StreamingEndpoint;

    private BlockBufferService blockBufferService;

    @BeforeEach
    void beforeEach() throws IOException {
        cleanupDirectory();

        final Configuration config = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", "GRPC")
                .withValue("blockStream.buffer.isBufferPersistenceEnabled", false)
                .withValue("blockStream.buffer.minAcksRequiredPerBlock", 1)
                .getOrCreateConfig();

        lenient().when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(config, 1));

        bn1StreamingEndpoint = new BlockNodeEndpoint("10.0.0.1", 10);
        bn2StreamingEndpoint = new BlockNodeEndpoint("10.0.0.1", 11);
        bn3StreamingEndpoint = new BlockNodeEndpoint("10.0.0.2", 10);
        bn4StreamingEndpoint = new BlockNodeEndpoint("10.0.0.3", 10);
    }

    @AfterEach
    void afterEach() throws InterruptedException, IOException {
        final CompletableFuture<Boolean> f =
                backpressureCompletableFutureRef(blockBufferService).getAndSet(null);
        if (f != null) {
            f.complete(false);
        }

        // stop the async pruning thread(s)
        final ScheduledExecutorService execSvc = (ScheduledExecutorService) execSvcHandle.get(blockBufferService);
        if (execSvc != null) {
            execSvc.shutdownNow();
            assertThat(execSvc.awaitTermination(3, TimeUnit.SECONDS)).isTrue();
        }

        cleanupDirectory();
    }

    @AfterAll
    static void afterAll() {
        Mockito.clearAllCaches();
    }

    @Test
    void testAcknowledgeBlock_mixedAcks() throws Throwable {
        // set up the buffer with 10 unacked block and requiring 3 ACKs
        setupState(10, false, 3);

        // have each block node acknowledge a different block

        // BN1 ACKs block 5, but since there is just 1 ACK, nothing is truly ACKed yet
        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(-1L);
        assertThat(blockBufferService.acknowledgeBlock(5, bn1StreamingEndpoint)).isEqualTo(-1L);
        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(-1L);

        /*
        Current ACKs:

         5+
        BN1

        Min Required ACKs: 3
        Current ACK high watermark: -1 (not enough ACKs)
         */

        // BN2 ACKs block 7, but since there is just 2 ACKs, nothing is truly ACKed yet
        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(-1L);
        assertThat(blockBufferService.acknowledgeBlock(7, bn2StreamingEndpoint)).isEqualTo(-1L);
        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(-1L);

        /*
        Current ACKs:

              7+
              6~
         5+   5~
        BN1  BN2

        Min Required ACKs: 3
        Current ACK high watermark: -1 (not enough ACKs)
         */

        // BN3 ACKs block 9, there are now 3 ACKs, with the lowest common block being block 5... which is the new
        // highest ACKed block
        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(-1L);
        assertThat(blockBufferService.acknowledgeBlock(9, bn3StreamingEndpoint)).isEqualTo(5L);
        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(5L);

        /*
        Current ACKs:

                   9+
                   8~
              7+   7~
              6~   6~
         5+   5~   5~ <---- new ACK high watermark
        BN1  BN2  BN3

        Min Required ACKs: 3
        Current ACK high watermark: 5
         */

        // BN4 ACKs block 8, since there are now 4 ACKs, the third-highest ACK will be the newest high watermark,
        // which in this case is bock 7
        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(5L);
        assertThat(blockBufferService.acknowledgeBlock(8, bn4StreamingEndpoint)).isEqualTo(7L);
        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(7L);

        /*
        Current ACKs:

                   9+
                   8~   8+
              7+   7~   7~ <---- new ACK high watermark
              6~   6~   6~
         5+   5~   5~   5~
        BN1  BN2  BN3  BN4

        Min Required ACKs: 3
        Current ACK high watermark: 7
         */

        verify(blockStreamMetrics).recordLatestBlockAcked(5L);
        verify(blockStreamMetrics).recordLatestBlockAcked(7L);
        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testAcknowledgeBlock_simple_success() throws Throwable {
        // set up the buffer with 1 unacked block and requiring 3 ACKs
        setupState(1, false, 3);
        final long blockNumber = 1L;

        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(-1L);
        assertThat(blockBufferService.acknowledgeBlock(blockNumber, bn1StreamingEndpoint))
                .isEqualTo(-1L);
        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(-1L);
        assertThat(blockBufferService.acknowledgeBlock(blockNumber, bn2StreamingEndpoint))
                .isEqualTo(-1L);
        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(-1L);
        assertThat(blockBufferService.acknowledgeBlock(blockNumber, bn3StreamingEndpoint))
                .isEqualTo(blockNumber);
        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(blockNumber);

        verify(blockStreamMetrics).recordLatestBlockAcked(blockNumber);
        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testAcknowledgeBlock_outOfOrderAcks() throws Throwable {
        // set up the buffer with 1 unacked block and requiring 3 ACKs
        setupState(1, false, 3);
        final long blockNumber = 1L;

        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(-1L);
        assertThat(blockBufferService.acknowledgeBlock(blockNumber, bn1StreamingEndpoint))
                .isEqualTo(-1L);
        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(-1L);
        assertThat(blockBufferService.acknowledgeBlock(blockNumber, bn2StreamingEndpoint))
                .isEqualTo(-1L);
        // make BN2 send an acknowledgement for block 0 after it has already acknowledged block 1
        // the older acknowledgement should be ignored
        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(-1L);
        assertThat(blockBufferService.acknowledgeBlock(blockNumber - 1, bn2StreamingEndpoint))
                .isEqualTo(-1L);
        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(-1L);
        assertThat(blockBufferService.acknowledgeBlock(blockNumber, bn3StreamingEndpoint))
                .isEqualTo(blockNumber);
        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(blockNumber);

        verify(blockStreamMetrics).recordLatestBlockAcked(blockNumber);
        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testAcknowledgeBlock_duplicateOrigin() throws Throwable {
        // set up the buffer with 1 unacked block and requiring 3 ACKs
        setupState(1, false, 3);
        final long blockNumber = 1L;

        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(-1L);
        assertThat(blockBufferService.acknowledgeBlock(blockNumber, bn1StreamingEndpoint))
                .isEqualTo(-1L);
        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(-1L);
        assertThat(blockBufferService.acknowledgeBlock(blockNumber, bn2StreamingEndpoint))
                .isEqualTo(-1L);
        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(-1L);
        // re-acknowledge from BN2... this should not be counted again since an ack from the node was already received
        assertThat(blockBufferService.acknowledgeBlock(blockNumber, bn2StreamingEndpoint))
                .isEqualTo(-1L);
        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(-1L);
        assertThat(blockBufferService.acknowledgeBlock(blockNumber, bn3StreamingEndpoint))
                .isEqualTo(blockNumber);
        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(blockNumber);

        verify(blockStreamMetrics).recordLatestBlockAcked(blockNumber);
        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testAcknowledgeBlock_streamingDisabled() {
        final Configuration mockConfig = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", BlockStreamWriterMode.FILE) // disables buffer
                .getOrCreateConfig();
        given(configProvider.getConfiguration()).willReturn(new VersionedConfigImpl(mockConfig, 1));

        // Create a new instance
        blockBufferService = initBufferService(configProvider);

        final long blockNumber = 1L;

        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(-1L);
        assertThat(blockBufferService.acknowledgeBlock(blockNumber, bn1StreamingEndpoint))
                .isEqualTo(-1L);
        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(-1L);
        assertThat(blockBufferService.acknowledgeBlock(blockNumber, bn2StreamingEndpoint))
                .isEqualTo(-1L);
        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(-1L);
        assertThat(blockBufferService.acknowledgeBlock(blockNumber, bn3StreamingEndpoint))
                .isEqualTo(-1L);
        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(-1L);

        // even though there were three ACKs from different BNs, since the streaming is disabled, nothing should happen

        verifyNoInteractions(blockStreamMetrics);
    }

    @Test
    void testAcknowledgeBlock_serviceNotStarted() throws Throwable {
        setupState(1, false, 3);
        final long blockNumber = 1L;

        isStarted(blockBufferService).set(false);

        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(-1L);
        assertThat(blockBufferService.acknowledgeBlock(blockNumber, bn1StreamingEndpoint))
                .isEqualTo(-1L);
        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(-1L);
        assertThat(blockBufferService.acknowledgeBlock(blockNumber, bn2StreamingEndpoint))
                .isEqualTo(-1L);
        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(-1L);
        assertThat(blockBufferService.acknowledgeBlock(blockNumber, bn3StreamingEndpoint))
                .isEqualTo(-1L);
        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(-1L);

        // even though there were three ACKs from different BNs, since the service is not running, nothing should happen

        verifyNoInteractions(blockStreamMetrics);
    }

    @Test
    void testNotifyBlockNodeDisconnected_repeatedDisconnectMustNotReviveExpiredAck() throws Throwable {
        setupState(2, false, 2); // Require two distinct origins

        blockBufferService.acknowledgeBlock(1L, bn1StreamingEndpoint);
        blockBufferService.notifyBlockNodeDisconnected(bn1StreamingEndpoint);
        Thread.sleep((ACK_EXPIRATION_SECONDS + 1) * 1_000L);

        // BN1's ACK expired, so BN2 alone cannot satisfy the threshold.
        assertThat(blockBufferService.acknowledgeBlock(1L, bn2StreamingEndpoint))
                .isEqualTo(-1L);

        // Another connection attempt closes without a fresh ACK from BN1.
        blockBufferService.notifyBlockNodeDisconnected(bn1StreamingEndpoint);

        // BN1's expired contribution must remain excluded.
        assertThat(blockBufferService.acknowledgeBlock(1L, bn2StreamingEndpoint))
                .isEqualTo(-1L); // Currently fails: actual watermark is 1
    }

    @Test
    void testNotifyBlockNodeDisconnected_untrackedBlockNode() throws Throwable {
        setupState(2, false, 2);

        // "disconnect" BN1 and then wait a few seconds
        blockBufferService.notifyBlockNodeDisconnected(bn1StreamingEndpoint);
        Thread.sleep((ACK_EXPIRATION_SECONDS + 1) * 1_000);
        // now submit an ACK for the block from a different node
        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(-1L);
        assertThat(blockBufferService.acknowledgeBlock(1L, bn2StreamingEndpoint))
                .isEqualTo(-1L);
        // submit another ACK from a different block node... there are now two valid ACKs
        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(-1L);
        assertThat(blockBufferService.acknowledgeBlock(1L, bn3StreamingEndpoint))
                .isEqualTo(1L);
        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(1L);

        verify(blockStreamMetrics).recordLatestBlockAcked(1L);
        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testNotifyBlockNodeDisconnected_validBlockNode() throws Throwable {
        setupState(2, false, 2);

        // submit an acknowledgement from BN1
        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(-1L);
        assertThat(blockBufferService.acknowledgeBlock(1L, bn1StreamingEndpoint))
                .isEqualTo(-1L);
        // "disconnect" BN1 and then wait a few seconds
        blockBufferService.notifyBlockNodeDisconnected(bn1StreamingEndpoint);
        Thread.sleep((ACK_EXPIRATION_SECONDS + 1) * 1_000);
        // now submit a second ACK for the block from a different node
        // since the first ACK is now expired, it should not be truly ACKed
        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(-1L);
        assertThat(blockBufferService.acknowledgeBlock(1L, bn2StreamingEndpoint))
                .isEqualTo(-1L);
        // submit another ACK from a different block node... there are now two valid ACKs
        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(-1L);
        assertThat(blockBufferService.acknowledgeBlock(1L, bn3StreamingEndpoint))
                .isEqualTo(1L);
        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(1L);

        verify(blockStreamMetrics).recordLatestBlockAcked(1L);
        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testNotifyBlockNodeDisconnected_expirationClearedOnNewAck() throws Throwable {
        setupState(2, false, 2);

        // submit an acknowledgement from BN1
        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(-1L);
        assertThat(blockBufferService.acknowledgeBlock(1L, bn1StreamingEndpoint))
                .isEqualTo(-1L);
        // "disconnect" BN1 and then wait a few seconds
        blockBufferService.notifyBlockNodeDisconnected(bn1StreamingEndpoint);
        Thread.sleep((ACK_EXPIRATION_SECONDS + 1) * 1_000);
        // now submit a second ACK for the block from a different node
        // since the first ACK is now expired, it should not be truly ACKed
        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(-1L);
        assertThat(blockBufferService.acknowledgeBlock(1L, bn2StreamingEndpoint))
                .isEqualTo(-1L);
        // submit another ACK from the first block node
        // the BN should be counted again towards the minimum required ACKs
        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(-1L);
        assertThat(blockBufferService.acknowledgeBlock(1L, bn1StreamingEndpoint))
                .isEqualTo(1L);
        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(1L);

        verify(blockStreamMetrics).recordLatestBlockAcked(1L);
        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testNotifyBlockNodeDisconnected_expirationSetButNotYetElapsed() throws Throwable {
        setupState(2, false, 2);

        // submit an acknowledgement from BN1
        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(-1L);
        assertThat(blockBufferService.acknowledgeBlock(1L, bn1StreamingEndpoint))
                .isEqualTo(-1L);
        // "disconnect" BN1 and then wait a second... not long enough for the expiration to fully kick in though
        blockBufferService.notifyBlockNodeDisconnected(bn1StreamingEndpoint);
        Thread.sleep(1_000);
        // now submit a second ACK for the block from a different node
        // since the first ACK is still pending expiration, it should still be truly ACKed
        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(-1L);
        assertThat(blockBufferService.acknowledgeBlock(1L, bn2StreamingEndpoint))
                .isEqualTo(1L);
        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(1L);

        verify(blockStreamMetrics).recordLatestBlockAcked(1L);
        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testOpenNewBlock() {
        blockBufferService = initBufferService(configProvider);
        // when
        blockBufferService.openBlock(TEST_BLOCK_NUMBER);

        // then
        assertThat(blockBufferService.getLastBlockNumberProduced()).isEqualTo(TEST_BLOCK_NUMBER);
        assertThat(blockBufferService.getEarliestAvailableBlockNumber()).isEqualTo(TEST_BLOCK_NUMBER);

        final BlockState block = blockBufferService.getBlockState(TEST_BLOCK_NUMBER);
        assertThat(block).isNotNull();
        assertThat(block.blockNumber()).isEqualTo(TEST_BLOCK_NUMBER);

        verify(blockStreamMetrics).recordLatestBlockOpened(TEST_BLOCK_NUMBER);
        verify(blockStreamMetrics).recordBlockOpened();
        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testCleanUp_NotCompletedBlockState_ShouldNotBeRemoved() {
        blockBufferService = initBufferService(configProvider);
        // given
        blockBufferService.openBlock(TEST_BLOCK_NUMBER);

        // when
        blockBufferService.acknowledgeBlock(TEST_BLOCK_NUMBER, bn1StreamingEndpoint);

        // then
        // not completed states should not be removed
        assertThat(blockBufferService.isAcked(TEST_BLOCK_NUMBER)).isTrue();
        final BlockState actualBlockState = blockBufferService.getBlockState(TEST_BLOCK_NUMBER);
        assertThat(actualBlockState).isNotNull();

        verify(blockStreamMetrics).recordLatestBlockOpened(TEST_BLOCK_NUMBER);
        verify(blockStreamMetrics).recordBlockOpened();
        verify(blockStreamMetrics).recordLatestBlockAcked(TEST_BLOCK_NUMBER);
        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testCleanUp_CompletedNotExpiredBlockState_ShouldNotBeRemoved() {
        blockBufferService = initBufferService(configProvider);
        // given
        // expiry period set to zero in order for completed state to be cleared
        blockBufferService.openBlock(TEST_BLOCK_NUMBER);
        final BlockState block = blockBufferService.getBlockState(TEST_BLOCK_NUMBER);
        assertThat(block).isNotNull();

        block.closeBlock();

        // when
        blockBufferService.acknowledgeBlock(TEST_BLOCK_NUMBER, bn1StreamingEndpoint);

        // then
        // completed states should be removed
        assertThat(blockBufferService.getBlockState(TEST_BLOCK_NUMBER)).isNotNull();

        verify(blockStreamMetrics).recordLatestBlockOpened(TEST_BLOCK_NUMBER);
        verify(blockStreamMetrics).recordBlockOpened();
        verify(blockStreamMetrics).recordLatestBlockAcked(TEST_BLOCK_NUMBER);
        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testMaintainMultipleBlockStates() {
        blockBufferService = initBufferService(configProvider);
        // when
        blockBufferService.openBlock(TEST_BLOCK_NUMBER);
        blockBufferService.openBlock(TEST_BLOCK_NUMBER2);

        assertThat(blockBufferService.getEarliestAvailableBlockNumber()).isEqualTo(TEST_BLOCK_NUMBER);
        assertThat(blockBufferService.getLastBlockNumberProduced()).isEqualTo(TEST_BLOCK_NUMBER2);
        final BlockState block1 = blockBufferService.getBlockState(TEST_BLOCK_NUMBER);
        assertThat(block1).isNotNull();
        assertThat(block1.blockNumber()).isEqualTo(TEST_BLOCK_NUMBER);

        final BlockState block2 = blockBufferService.getBlockState(TEST_BLOCK_NUMBER2);
        assertThat(block2).isNotNull();
        assertThat(block2.blockNumber()).isEqualTo(TEST_BLOCK_NUMBER2);

        verify(blockStreamMetrics).recordLatestBlockOpened(TEST_BLOCK_NUMBER);
        verify(blockStreamMetrics).recordLatestBlockOpened(TEST_BLOCK_NUMBER2);
        verify(blockStreamMetrics, times(2)).recordBlockOpened();
        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testHandleNonExistentBlockState() {
        blockBufferService = initBufferService(configProvider);
        // when
        final BlockState blockState = blockBufferService.getBlockState(999L);

        // then
        assertThat(blockState).isNull();

        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testCompletedExpiredBlockStateIsRemovedUpToSpecificBlockNumber() {
        // given
        // mock the number of batch items by modifying the default config
        final Configuration mockConfig = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withValue("blockStream.writerMode", "GRPC")
                .withValue("blockStream.buffer.isBufferPersistenceEnabled", false)
                .getOrCreateConfig();
        given(configProvider.getConfiguration()).willReturn(new VersionedConfigImpl(mockConfig, 1));

        // make BlockBufferService use the mocked config
        blockBufferService = initBufferService(configProvider);
        blockBufferService.openBlock(TEST_BLOCK_NUMBER);
        blockBufferService.openBlock(TEST_BLOCK_NUMBER2);
        final BlockState block1 = blockBufferService.getBlockState(TEST_BLOCK_NUMBER);
        final BlockState block2 = blockBufferService.getBlockState(TEST_BLOCK_NUMBER2);

        assertThat(block1).isNotNull();
        assertThat(block2).isNotNull();

        block1.closeBlock();
        block2.closeBlock();

        // when
        blockBufferService.acknowledgeBlock(TEST_BLOCK_NUMBER, bn1StreamingEndpoint);

        // then
        assertThat(blockBufferService.isAcked(TEST_BLOCK_NUMBER)).isTrue();
        assertThat(blockBufferService.isAcked(TEST_BLOCK_NUMBER2)).isFalse();

        verify(blockStreamMetrics).recordLatestBlockOpened(TEST_BLOCK_NUMBER);
        verify(blockStreamMetrics).recordLatestBlockOpened(TEST_BLOCK_NUMBER2);
        verify(blockStreamMetrics, times(2)).recordBlockOpened();
        verify(blockStreamMetrics).recordLatestBlockAcked(TEST_BLOCK_NUMBER);
        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testAcknowledgedThroughFutureCompletesImmediatelyWhenNoBlocksProduced() {
        // given
        blockBufferService = initBufferService(configProvider);

        // when
        final CompletableFuture<Void> future = blockBufferService.acknowledgedThroughFuture(-1L);

        // then
        assertThat(future).isCompleted();
        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testAcknowledgedThroughFutureCompletesImmediatelyWhenBlockAlreadyAcked() {
        // given
        blockBufferService = initBufferService(configProvider);
        blockBufferService.openBlock(TEST_BLOCK_NUMBER);
        blockBufferService.acknowledgeBlock(TEST_BLOCK_NUMBER, bn1StreamingEndpoint);
        reset(blockStreamMetrics);

        // when
        final CompletableFuture<Void> future = blockBufferService.acknowledgedThroughFuture(TEST_BLOCK_NUMBER);

        // then
        assertThat(future).isCompleted();
        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testAcknowledgedThroughFutureCompletesWhenBlockIsAcked() {
        // given
        blockBufferService = initBufferService(configProvider);
        blockBufferService.openBlock(TEST_BLOCK_NUMBER);
        blockBufferService.openBlock(TEST_BLOCK_NUMBER2);
        reset(blockStreamMetrics);

        // when
        final CompletableFuture<Void> future = blockBufferService.acknowledgedThroughFuture(TEST_BLOCK_NUMBER2);

        // then
        assertThat(future).isNotCompleted();

        blockBufferService.acknowledgeBlock(TEST_BLOCK_NUMBER, bn1StreamingEndpoint);
        assertThat(future).isNotCompleted();

        blockBufferService.acknowledgeBlock(TEST_BLOCK_NUMBER2, bn1StreamingEndpoint);
        assertThat(future).isCompleted();

        verify(blockStreamMetrics).recordLatestBlockAcked(TEST_BLOCK_NUMBER);
        verify(blockStreamMetrics).recordLatestBlockAcked(TEST_BLOCK_NUMBER2);
        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testAcknowledgedThroughFutureSupportsBlockNotYetOpened() {
        // The freeze wait registers its future with the freeze block's number taken from the
        // BlockStreamManager, which can be ahead of this buffer's lastProducedBlockNumber
        // (openBlock arrives on the async pipeline); the future must hold until the ack
        // watermark reaches that exact block rather than resolve against the lagging counter.
        // given
        blockBufferService = initBufferService(configProvider);
        blockBufferService.openBlock(TEST_BLOCK_NUMBER);

        // when: the wait targets a block the buffer has not opened yet
        final CompletableFuture<Void> future = blockBufferService.acknowledgedThroughFuture(TEST_BLOCK_NUMBER2);

        // then
        assertThat(blockBufferService.getLastBlockNumberProduced()).isEqualTo(TEST_BLOCK_NUMBER);
        assertThat(future).isNotCompleted();

        blockBufferService.acknowledgeBlock(TEST_BLOCK_NUMBER, bn1StreamingEndpoint);
        assertThat(future).isNotCompleted();

        // the lagging block reaches the buffer and is acknowledged
        blockBufferService.openBlock(TEST_BLOCK_NUMBER2);
        blockBufferService.acknowledgeBlock(TEST_BLOCK_NUMBER2, bn1StreamingEndpoint);
        assertThat(future).isCompleted();
    }

    @Test
    void testAcknowledgedThroughFuture_multipleAcksRequired() throws Throwable {
        // create 3 unacked blocks for setup that requires 2 ACKs
        setupState(3, false, 2);

        final CompletableFuture<Void> future = blockBufferService.acknowledgedThroughFuture(3);

        assertThat(blockBufferService.acknowledgeBlock(1, bn1StreamingEndpoint)).isEqualTo(-1L);
        assertThat(blockBufferService.acknowledgeBlock(4, bn2StreamingEndpoint)).isEqualTo(1L);

        // there has been 1 ACK received for block 3, but since we require 2 ACKs, the future should not yet complete
        assertThat(future).isNotCompleted();

        // include another acknowledgement from a different BN, but still waiting for enough ACKs for block 3
        assertThat(blockBufferService.acknowledgeBlock(2, bn3StreamingEndpoint)).isEqualTo(2L);
        assertThat(future).isNotCompleted();

        // now add another ACK from BN3 for block 3 - this will cause block 3 to now be fully ACKed since we've
        // received 2 ACKs for it
        assertThat(blockBufferService.acknowledgeBlock(3, bn3StreamingEndpoint)).isEqualTo(3L);
        assertThat(future).isCompleted();
    }

    @Test
    void testAcknowledgedThroughFutureCompletesWhenAckJumpsPastBlock() {
        // given
        blockBufferService = initBufferService(configProvider);
        blockBufferService.openBlock(TEST_BLOCK_NUMBER);
        blockBufferService.openBlock(TEST_BLOCK_NUMBER2);
        reset(blockStreamMetrics);

        // when
        final CompletableFuture<Void> firstBlockFuture =
                blockBufferService.acknowledgedThroughFuture(TEST_BLOCK_NUMBER);
        final CompletableFuture<Void> secondBlockFuture =
                blockBufferService.acknowledgedThroughFuture(TEST_BLOCK_NUMBER2);

        // then
        assertThat(firstBlockFuture).isNotCompleted();
        assertThat(secondBlockFuture).isNotCompleted();

        blockBufferService.acknowledgeBlock(TEST_BLOCK_NUMBER2 + 1, bn1StreamingEndpoint);

        assertThat(firstBlockFuture).isCompleted();
        assertThat(secondBlockFuture).isCompleted();

        verify(blockStreamMetrics).recordLatestBlockAcked(TEST_BLOCK_NUMBER2 + 1);
        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testGetCurrentBlockNumberWhenNoNewBlockIsOpened() {
        // given
        blockBufferService = initBufferService(configProvider);

        // when and then
        // -1 is a sentinel value indicating no block has been opened
        assertThat(blockBufferService.getLastBlockNumberProduced()).isEqualTo(-1);

        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testGetCurrentBlockNumberWhenNewBlockIsOpened() {
        // given
        blockBufferService = initBufferService(configProvider);
        blockBufferService.openBlock(TEST_BLOCK_NUMBER2);

        // when and then
        assertThat(blockBufferService.getLastBlockNumberProduced()).isEqualTo(TEST_BLOCK_NUMBER2);

        verify(blockStreamMetrics).recordLatestBlockOpened(TEST_BLOCK_NUMBER2);
        verify(blockStreamMetrics).recordBlockOpened();
        verifyNoMoreInteractions(blockStreamMetrics);
    }

    // Negative And Edge Test Cases
    @Test
    void testOpenBlockWithNegativeBlockNumber() {
        // given
        blockBufferService = initBufferService(configProvider);

        // when and then
        assertThatThrownBy(() -> blockBufferService.openBlock(-1L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Block number must be non-negative");

        // -1 is a sentinel value indicating no block has been opened
        assertThat(blockBufferService.getLastBlockNumberProduced()).isEqualTo(-1L);

        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testAddNullBlockItem() {
        blockBufferService = initBufferService(configProvider);
        // given
        blockBufferService.openBlock(TEST_BLOCK_NUMBER);

        // when and then
        assertThatThrownBy(
                        () -> blockBufferService.addItem(TEST_BLOCK_NUMBER, null, BlockItem.ItemOneOfType.BLOCK_HEADER))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("serializedItem must not be null");

        verify(blockStreamMetrics).recordLatestBlockOpened(TEST_BLOCK_NUMBER);
        verify(blockStreamMetrics).recordBlockOpened();
        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testAddBlockItemToNonExistentBlockState() {
        // given
        blockBufferService = initBufferService(configProvider);

        // when and then
        assertDoesNotThrow(() -> addItem(
                blockBufferService, TEST_BLOCK_NUMBER, BlockItem.newBuilder().build()));

        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testGetNonExistentBlockState() {
        // given
        blockBufferService = initBufferService(configProvider);

        // when and then
        assertThat(blockBufferService.getBlockState(TEST_BLOCK_NUMBER)).isNull();

        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testBuffer() throws Throwable {
        final int maxBlocks = 5;
        final Configuration config = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", "GRPC")
                .withValue("blockStream.streamMode", "BLOCKS")
                .withValue("blockStream.blockPeriod", Duration.ofSeconds(1))
                .withValue("blockStream.buffer.maxBlocks", maxBlocks)
                .withValue("blockStream.buffer.isBufferPersistenceEnabled", false)
                .getOrCreateConfig();
        when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(config, 1));

        blockBufferService = initBufferService(configProvider);
        final ConcurrentMap<Long, BlockState> buffer = blockBuffer(blockBufferService);

        // add some blocks, but don't ack them
        blockBufferService.openBlock(1L);
        blockBufferService.closeBlock(1L);
        blockBufferService.openBlock(2L);
        blockBufferService.closeBlock(2L);
        blockBufferService.openBlock(3L);
        blockBufferService.closeBlock(3L);
        blockBufferService.openBlock(4L);
        blockBufferService.closeBlock(4L);

        // prune the buffer, nothing should be removed since nothing is acked and we are not yet saturated
        checkBufferHandle.invoke(blockBufferService);

        PruneResult lastPruningResult = lastPruningResultRef(blockBufferService).get();
        assertThat(lastPruningResult).isNotNull();

        assertThat(lastPruningResult.saturationInfo().isSaturated()).isFalse();
        verify(blockStreamMetrics).recordBufferSaturation(80.0); // the buffer is 80% saturated
        verify(blockStreamMetrics).recordUnackedBlocksSaturation(80.0D);
        verify(blockStreamMetrics).recordUnackedBytesSaturation(0.0D);
        verify(blockStreamMetrics).recordInProgressBlocksSaturation(0.0D);
        verify(blockStreamMetrics).recordLatestBlockOpened(1L);
        verify(blockStreamMetrics).recordLatestBlockOpened(2L);
        verify(blockStreamMetrics).recordLatestBlockOpened(3L);
        verify(blockStreamMetrics).recordLatestBlockOpened(4L);
        verify(blockStreamMetrics, times(4)).recordBlockOpened();
        verify(blockStreamMetrics, times(4)).recordBlockClosed();
        verify(blockStreamMetrics).recordBackPressureActionStage();
        verify(blockStreamMetrics).recordNumberOfBlocksPruned(0);
        verify(blockStreamMetrics).recordBufferOldestBlock(1L);
        verify(blockStreamMetrics).recordBufferNewestBlock(4L);
        verify(blockStreamMetrics).recordBufferedBlocks(4);
        verify(blockStreamMetrics).recordBufferedBlocksPendingAck(4);
        verify(blockStreamMetrics).recordBufferSizeInBytes(anyLong());
        verify(blockStreamMetrics).recordMinimumAcknowledgementsRequired(anyLong());
        assertThat(buffer).hasSize(4);

        // reset the block stream metrics mock to capture the next interaction that has the same value as before
        verifyBlockSizingMetrics();
        verifyNoMoreInteractions(blockStreamMetrics);
        reset(blockStreamMetrics);

        // add another block and prune again, this will cause the buffer to be fully saturated
        blockBufferService.openBlock(5L);
        blockBufferService.closeBlock(5L);
        checkBufferHandle.invoke(blockBufferService);
        // the buffer is now marked as saturated because multiple blocks have not been acked yet and they are expired
        lastPruningResult = lastPruningResultRef(blockBufferService).get();
        assertThat(lastPruningResult).isNotNull();
        assertThat(lastPruningResult.saturationInfo().isSaturated()).isTrue();

        verify(blockStreamMetrics).recordLatestBlockOpened(5L);
        verify(blockStreamMetrics).recordBlockOpened();
        verify(blockStreamMetrics).recordBlockClosed();
        verify(blockStreamMetrics).recordBufferSaturation(100.0); // the buffer is 100% saturated
        verify(blockStreamMetrics).recordUnackedBlocksSaturation(100.0D);
        verify(blockStreamMetrics).recordUnackedBytesSaturation(0.0D);
        verify(blockStreamMetrics).recordInProgressBlocksSaturation(0.0D);
        verify(blockStreamMetrics).recordBackPressureActive();
        verify(blockStreamMetrics).recordNumberOfBlocksPruned(0);
        verify(blockStreamMetrics).recordBufferOldestBlock(1L);
        verify(blockStreamMetrics).recordBufferNewestBlock(5L);
        verify(blockStreamMetrics).recordBufferedBlocks(5);
        verify(blockStreamMetrics).recordBufferedBlocksPendingAck(5);
        verify(blockStreamMetrics).recordBufferSizeInBytes(anyLong());
        verify(blockStreamMetrics).recordMinimumAcknowledgementsRequired(anyLong());

        // reset the block stream metrics mock to capture the next interaction that has the same value as before
        verifyBlockSizingMetrics();
        verifyNoMoreInteractions(blockStreamMetrics);
        reset(blockStreamMetrics);

        assertThat(buffer).hasSize(5);

        // "overflow" the buffer
        blockBufferService.openBlock(6L);
        blockBufferService.closeBlock(6L);
        checkBufferHandle.invoke(blockBufferService);
        lastPruningResult = lastPruningResultRef(blockBufferService).get();
        assertThat(lastPruningResult).isNotNull();
        assertThat(lastPruningResult.saturationInfo().isSaturated()).isTrue();
        verify(blockStreamMetrics).recordBufferSaturation(120.0); // the buffer is 120% saturated
        verify(blockStreamMetrics).recordUnackedBlocksSaturation(120.0D);
        verify(blockStreamMetrics).recordUnackedBytesSaturation(0.0D);
        verify(blockStreamMetrics).recordInProgressBlocksSaturation(0.0D);
        verify(blockStreamMetrics).recordLatestBlockOpened(6L);
        verify(blockStreamMetrics).recordBlockOpened();
        verify(blockStreamMetrics).recordBlockClosed();
        verify(blockStreamMetrics).recordNumberOfBlocksPruned(0);
        verify(blockStreamMetrics).recordBufferOldestBlock(1L);
        verify(blockStreamMetrics).recordBufferNewestBlock(6L);
        verify(blockStreamMetrics).recordBufferedBlocks(6);
        verify(blockStreamMetrics).recordBufferedBlocksPendingAck(6);
        verify(blockStreamMetrics).recordBufferSizeInBytes(anyLong());
        verify(blockStreamMetrics).recordMinimumAcknowledgementsRequired(anyLong());

        verifyBlockSizingMetrics();
        verifyNoMoreInteractions(blockStreamMetrics);
        reset(blockStreamMetrics);
        assertThat(buffer).hasSize(6);

        assertThat(blockBufferService.getEarliestAvailableBlockNumber()).isEqualTo(1L);
        // ack up to block 3
        blockBufferService.acknowledgeBlock(3L, bn1StreamingEndpoint);
        verify(blockStreamMetrics).recordLatestBlockAcked(3L);

        // now blocks 1-3 are acked
        assertThat(blockBufferService.isAcked(1L)).isTrue();
        assertThat(blockBufferService.isAcked(2L)).isTrue();
        assertThat(blockBufferService.isAcked(3L)).isTrue();

        // now that multiple blocks are acked, run pruning again and verify we are no longer saturated
        checkBufferHandle.invoke(blockBufferService);
        lastPruningResult = lastPruningResultRef(blockBufferService).get();
        assertThat(lastPruningResult).isNotNull();
        assertThat(lastPruningResult.saturationInfo().isSaturated()).isFalse();
        verify(blockStreamMetrics).recordBufferSaturation(60.0); // the buffer is 60% saturated
        verify(blockStreamMetrics).recordUnackedBlocksSaturation(60.0D);
        verify(blockStreamMetrics).recordUnackedBytesSaturation(0.0D);
        verify(blockStreamMetrics).recordInProgressBlocksSaturation(0.0D);
        verify(blockStreamMetrics).recordLatestBlockAcked(3L);
        verify(blockStreamMetrics).recordNumberOfBlocksPruned(1);
        verify(blockStreamMetrics).recordBackPressureActionStage();
        verify(blockStreamMetrics).recordBufferOldestBlock(2L);
        verify(blockStreamMetrics).recordBufferNewestBlock(6L);
        verify(blockStreamMetrics).recordBufferedBlocks(5);
        verify(blockStreamMetrics).recordBufferedBlocksPendingAck(3);
        verify(blockStreamMetrics).recordBufferSizeInBytes(anyLong());
        verify(blockStreamMetrics).recordMinimumAcknowledgementsRequired(anyLong());

        verifyNoMoreInteractions(blockStreamMetrics);
        reset(blockStreamMetrics);

        assertThat(buffer).hasSize(5);
        assertThat(blockBufferService.getEarliestAvailableBlockNumber()).isEqualTo(2L);

        // ack up to block 6, run pruning, and verify the buffer is not saturated
        blockBufferService.acknowledgeBlock(6L, bn1StreamingEndpoint);
        checkBufferHandle.invoke(blockBufferService);
        lastPruningResult = lastPruningResultRef(blockBufferService).get();
        assertThat(lastPruningResult).isNotNull();
        assertThat(lastPruningResult.saturationInfo().isSaturated()).isFalse();
        verify(blockStreamMetrics).recordBufferSaturation(0.0); // the buffer is 0% saturated
        verify(blockStreamMetrics).recordUnackedBlocksSaturation(0.0D);
        verify(blockStreamMetrics).recordUnackedBytesSaturation(0.0D);
        verify(blockStreamMetrics).recordInProgressBlocksSaturation(0.0D);
        verify(blockStreamMetrics).recordLatestBlockAcked(6L);
        verify(blockStreamMetrics).recordNumberOfBlocksPruned(0);
        verify(blockStreamMetrics).recordBackPressureDisabled();
        verify(blockStreamMetrics).recordBufferOldestBlock(2L);
        verify(blockStreamMetrics).recordBufferNewestBlock(6L);
        verify(blockStreamMetrics).recordBufferedBlocks(5);
        verify(blockStreamMetrics).recordBufferedBlocksPendingAck(0);
        verify(blockStreamMetrics).recordBufferSizeInBytes(anyLong());
        verify(blockStreamMetrics).recordMinimumAcknowledgementsRequired(anyLong());

        verifyNoMoreInteractions(blockStreamMetrics);
        reset(blockStreamMetrics);
        assertThat(buffer).hasSize(5);

        // indicates that there are no blocks available in the buffer
        assertThat(blockBufferService.getEarliestAvailableBlockNumber()).isEqualTo(2L);

        // now add another block without acking and ensure the buffer is partially saturated
        blockBufferService.openBlock(7L);
        blockBufferService.closeBlock(7L);
        checkBufferHandle.invoke(blockBufferService);
        lastPruningResult = lastPruningResultRef(blockBufferService).get();
        assertThat(lastPruningResult).isNotNull();
        assertThat(lastPruningResult.saturationInfo().isSaturated()).isFalse();
        verify(blockStreamMetrics).recordLatestBlockOpened(7L);
        verify(blockStreamMetrics).recordBlockOpened();
        verify(blockStreamMetrics).recordBlockClosed();
        verify(blockStreamMetrics).recordBufferSaturation(20.0); // the buffer is 20% saturated
        verify(blockStreamMetrics).recordUnackedBlocksSaturation(20.0D);
        verify(blockStreamMetrics).recordUnackedBytesSaturation(0.0D);
        verify(blockStreamMetrics).recordInProgressBlocksSaturation(0.0D);
        verify(blockStreamMetrics).recordNumberOfBlocksPruned(1);
        verify(blockStreamMetrics).recordBackPressureDisabled();
        verify(blockStreamMetrics).recordBufferOldestBlock(3L);
        verify(blockStreamMetrics).recordBufferNewestBlock(7L);
        verify(blockStreamMetrics).recordBufferedBlocks(5);
        verify(blockStreamMetrics).recordBufferedBlocksPendingAck(1);
        verify(blockStreamMetrics).recordBufferSizeInBytes(anyLong());
        verify(blockStreamMetrics).recordMinimumAcknowledgementsRequired(anyLong());

        verifyBlockSizingMetrics();
        verifyNoMoreInteractions(blockStreamMetrics);
        reset(blockStreamMetrics);
        assertThat(buffer).hasSize(5);
        assertThat(blockBufferService.getEarliestAvailableBlockNumber()).isEqualTo(3L);
    }

    @Test
    void testUnacknowledgedBlocksWalk() throws Throwable {
        final Configuration config = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", "GRPC")
                .withValue("blockStream.streamMode", "BLOCKS")
                .withValue("blockStream.blockPeriod", Duration.ofSeconds(1))
                .withValue("blockStream.buffer.maxBlocks", 20)
                .withValue("blockStream.buffer.isBufferPersistenceEnabled", false)
                .getOrCreateConfig();
        when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(config, 1));

        blockBufferService = initBufferService(configProvider);

        // Step 1: produce (open + close) blocks 1..6 without acking -> 6 outstanding.
        for (long n = 1; n <= 6; n++) {
            blockBufferService.openBlock(n);
            blockBufferService.closeBlock(n);
        }
        checkBufferHandle.invoke(blockBufferService);
        verify(blockStreamMetrics).recordBufferedBlocksPendingAck(6);
        assertThat(lastPruningResultRef(blockBufferService).get().checkInfo().blocksPendingAck())
                .isEqualTo(6);
        reset(blockStreamMetrics);

        // Step 2: acknowledge through block 2 (BlockAcknowledgement) -> outstanding drops to 4.
        blockBufferService.acknowledgeBlock(2L, bn1StreamingEndpoint);
        checkBufferHandle.invoke(blockBufferService);
        verify(blockStreamMetrics).recordBufferedBlocksPendingAck(4);
        reset(blockStreamMetrics);

        // Step 3: acknowledge through block 4 -> outstanding drops to 2 (blocks 5, 6).
        blockBufferService.acknowledgeBlock(4L, bn1StreamingEndpoint);
        checkBufferHandle.invoke(blockBufferService);
        verify(blockStreamMetrics).recordBufferedBlocksPendingAck(2);
        reset(blockStreamMetrics);

        // Step 4: a non-acknowledgement handshake event (SkipBlock/ResendBlock/BehindPublisher) repositions the
        // stream cursor but does not change the buffer's ack watermark, and an in-progress (opened but not yet
        // closed) block is excluded from the count. Outstanding must stay at 2.
        blockBufferService.openBlock(7L); // opened, not closed -> in progress, not pending-ack
        checkBufferHandle.invoke(blockBufferService);
        verify(blockStreamMetrics).recordBufferedBlocksPendingAck(2);
        reset(blockStreamMetrics);

        // Step 5: complete block 7 and add block 8 -> outstanding grows to 4 (blocks 5, 6, 7, 8).
        blockBufferService.closeBlock(7L);
        blockBufferService.openBlock(8L);
        blockBufferService.closeBlock(8L);
        checkBufferHandle.invoke(blockBufferService);
        verify(blockStreamMetrics).recordBufferedBlocksPendingAck(4);
        reset(blockStreamMetrics);

        // Step 6: acknowledge through block 8 (catch-up) -> nothing outstanding.
        blockBufferService.acknowledgeBlock(8L, bn1StreamingEndpoint);
        checkBufferHandle.invoke(blockBufferService);
        verify(blockStreamMetrics).recordBufferedBlocksPendingAck(0);
        reset(blockStreamMetrics);

        // Step 7: produce blocks 9, 10 then receive an acknowledgement for a block BEYOND the last produced (this
        // consensus node was behind its peers, so the block node jumps it ahead) -> still nothing outstanding.
        blockBufferService.openBlock(9L);
        blockBufferService.closeBlock(9L);
        blockBufferService.openBlock(10L);
        blockBufferService.closeBlock(10L);
        blockBufferService.acknowledgeBlock(15L, bn1StreamingEndpoint);
        checkBufferHandle.invoke(blockBufferService);
        verify(blockStreamMetrics).recordBufferedBlocksPendingAck(0);
        assertThat(lastPruningResultRef(blockBufferService).get().checkInfo().blocksPendingAck())
                .isZero();
    }

    private void verifyBlockSizingMetrics() {
        verify(blockStreamMetrics, atLeastOnce()).recordBlockItemsPerBlock(anyInt());
        verify(blockStreamMetrics, atLeastOnce()).recordBlockBytes(anyLong());
    }

    @Test
    void testFutureBlockAcked() throws Throwable {
        /*
         * There is a scenario where a block node (BN) may have a later block than what the active consensus node (CN)
         * has. For example, if a CN goes down then another CN node may send blocks to the BN. When the original
         * CN reconnects to the BN, the BN may indicate that it has later blocks from another CN.
         */

        final Configuration config = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", "GRPC")
                .withValue("blockStream.streamMode", "BOTH")
                .withValue("blockStream.buffer.maxBlocks", 1)
                .withValue("blockStream.buffer.isBufferPersistenceEnabled", false)
                .getOrCreateConfig();
        when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(config, 1));

        blockBufferService = initBufferService(configProvider);
        blockBufferService.openBlock(1L);

        // Block 1 has been added. Now lets ack up to block 5
        blockBufferService.acknowledgeBlock(5L, bn1StreamingEndpoint);

        // Since we've acked up to block 5, the block we opened _and_ any blocks we've yet to process up to 5 should
        // be considered acked
        assertThat(blockBufferService.isAcked(1L)).isTrue();
        assertThat(blockBufferService.isAcked(2L)).isTrue();
        assertThat(blockBufferService.isAcked(3L)).isTrue();
        assertThat(blockBufferService.isAcked(4L)).isTrue();
        assertThat(blockBufferService.isAcked(5L)).isTrue();
        assertThat(blockBufferService.isAcked(6L)).isFalse(); // only blocks up to 5 have been acked

        // Since we've acked up to block 5, that also means any blocks up to 5 will also be pruned as soon as they
        // expire
        // Add some more blocks, then check after pruning
        blockBufferService.openBlock(2L);
        blockBufferService.openBlock(3L);
        blockBufferService.openBlock(4L);
        blockBufferService.openBlock(5L);
        blockBufferService.openBlock(6L);

        // verify the earliest block in the buffer is 1
        assertThat(blockBufferService.getEarliestAvailableBlockNumber()).isEqualTo(1L);

        // close the blocks
        blockBufferService.closeBlock(1L);
        blockBufferService.closeBlock(2L);
        blockBufferService.closeBlock(3L);
        blockBufferService.closeBlock(4L);
        blockBufferService.closeBlock(5L);
        blockBufferService.closeBlock(6L);

        // Add another block to trigger the prune, then verify the state... there should only be block 7 buffered
        blockBufferService.openBlock(7L);

        checkBufferHandle.invoke(blockBufferService);

        final ConcurrentMap<Long, BlockState> buffer = blockBuffer(blockBufferService);
        assertThat(buffer).hasSize(1);
        assertThat(buffer.get(7L)).isNotNull();

        // verify the earliest block in the buffer is 6 after pruning the acked ones
        assertThat(blockBufferService.getEarliestAvailableBlockNumber()).isEqualTo(7L);
    }

    @Test
    void testBufferBackpressure() throws Throwable {
        // wait for the period to create one block is greater than prune interval for this test to work as expected
        final Duration workerInterval = Duration.ofSeconds(1);
        final Configuration config = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.buffer.maxBlocks", 1)
                .withValue("blockStream.buffer.workerInterval", workerInterval)
                .withValue("blockStream.writerMode", BlockStreamWriterMode.GRPC)
                .withValue("blockStream.buffer.isBufferPersistenceEnabled", false)
                .withValue("blockStream.streamMode", StreamMode.BLOCKS)
                .getOrCreateConfig();
        when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(config, 1));

        blockBufferService = initBufferService(configProvider, true);

        final CountDownLatch startLatch = new CountDownLatch(1);
        final CountDownLatch doneLatch = new CountDownLatch(1);
        final AtomicLong waitDurationMs = new AtomicLong(0L);
        final AtomicReference<Throwable> exceptionRef = new AtomicReference<>(null);

        ForkJoinPool.commonPool().execute(() -> {
            try {
                startLatch.await();

                final long start = System.currentTimeMillis();
                blockBufferService.ensureNewBlocksPermitted();
                final long durationMs = System.currentTimeMillis() - start;
                waitDurationMs.set(durationMs);
            } catch (final Exception e) {
                exceptionRef.set(e);
            } finally {
                doneLatch.countDown();
            }
        });

        // create some blocks such that the buffer will be saturated
        blockBufferService.openBlock(1L);
        blockBufferService.closeBlock(1L);
        blockBufferService.openBlock(2L);
        blockBufferService.closeBlock(2L);
        blockBufferService.openBlock(3L);
        blockBufferService.closeBlock(3L);

        assertThat(blockBufferService.getEarliestAvailableBlockNumber()).isEqualTo(1L);

        // Auto-pruning is enabled and since the prune internal is less than the period to create one block, by waiting
        // for the block TTL
        // period, plus some extra time, the pruning should detect that the buffer is saturated and enable backpressure
        Thread.sleep(Duration.ofSeconds(2).plusMillis(250));
        // Now start the thread we spawned earlier and have this current thread sleep for a couple seconds to prove the
        // other thread is blocked
        startLatch.countDown();
        Thread.sleep(2_000);
        // ack the blocks and wait for some more time... this should allow the
        blockBufferService.acknowledgeBlock(3L, bn1StreamingEndpoint);
        Thread.sleep(1_000);
        // wait for the spawned thread to complete
        assertThat(doneLatch.await(3, TimeUnit.SECONDS)).isTrue();

        // the spawned thread has completed, now verify state
        assertThat(exceptionRef).hasNullValue(); // no exception should have occurred
        // between the time the spawned thread was started and the time the buffer was marked as not being saturated
        // should be at least 2 seconds - since we slept for that long before doing the ack
        assertThat(waitDurationMs).hasValueGreaterThan(2_000L);

        verify(blockStreamMetrics).recordLatestBlockOpened(1L);
        verify(blockStreamMetrics).recordLatestBlockOpened(2L);
        verify(blockStreamMetrics).recordLatestBlockOpened(3L);
        verify(blockStreamMetrics, times(3)).recordBlockOpened();
        verify(blockStreamMetrics, times(3)).recordBlockClosed();
        verify(blockStreamMetrics).recordLatestBlockAcked(3L);
        verify(blockStreamMetrics, atLeastOnce()).recordNumberOfBlocksPruned(anyInt());
        verify(blockStreamMetrics, atLeastOnce()).recordBufferSaturation(anyDouble());
        verify(blockStreamMetrics, atLeastOnce()).recordUnackedBlocksSaturation(anyDouble());
        verify(blockStreamMetrics, atLeastOnce()).recordUnackedBytesSaturation(anyDouble());
        verify(blockStreamMetrics, atLeastOnce()).recordInProgressBlocksSaturation(anyDouble());
        verify(blockStreamMetrics, atLeastOnce()).recordBackPressureActive();
        verify(blockStreamMetrics, atLeastOnce()).recordBackPressureDisabled();
        verify(blockStreamMetrics, atLeastOnce()).recordBufferOldestBlock(anyLong());
        verify(blockStreamMetrics, atLeastOnce()).recordBufferNewestBlock(anyLong());
        verify(blockStreamMetrics, atLeastOnce()).recordBlockItemsPerBlock(anyInt());
        verify(blockStreamMetrics, atLeastOnce()).recordBlockBytes(anyLong());
        verify(blockStreamMetrics, atLeastOnce()).recordBufferedBlocks(anyInt());
        verify(blockStreamMetrics, atLeastOnce()).recordBufferedBlocksPendingAck(anyInt());
        verify(blockStreamMetrics, atLeastOnce()).recordBufferSizeInBytes(anyLong());
        verify(blockStreamMetrics, atLeastOnce()).recordMinimumAcknowledgementsRequired(anyLong());
        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void saturatedBufferPrunesInsteadOfBackPressuringWithFileAndGrpcWriter() throws Throwable {
        final Configuration config = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.buffer.maxBlocks", 1)
                .withValue("blockStream.buffer.workerInterval", Duration.ofSeconds(1))
                .withValue("blockStream.writerMode", BlockStreamWriterMode.FILE_AND_GRPC)
                .withValue("blockStream.buffer.isBufferPersistenceEnabled", false)
                .withValue("blockStream.streamMode", StreamMode.BLOCKS)
                .getOrCreateConfig();
        when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(config, 1));

        blockBufferService = initBufferService(configProvider, true);

        // saturate the buffer with unacknowledged blocks
        blockBufferService.openBlock(1L);
        blockBufferService.closeBlock(1L);
        blockBufferService.openBlock(2L);
        blockBufferService.closeBlock(2L);
        blockBufferService.openBlock(3L);
        blockBufferService.closeBlock(3L);

        // let the worker run, as in testBufferBackpressure
        Thread.sleep(Duration.ofSeconds(2).plusMillis(250));

        // the oldest unacknowledged blocks were pruned, and new blocks are never held back
        assertThat(blockBufferService.getEarliestAvailableBlockNumber()).isEqualTo(3L);
        assertTimeoutPreemptively(Duration.ofSeconds(1), blockBufferService::ensureNewBlocksPermitted);
        verify(blockStreamMetrics, never()).recordBackPressureActive();
        verify(blockStreamMetrics, atLeastOnce()).recordNumberOfBlocksPruned(anyInt());
    }

    @Test
    void constructorShouldNotSchedulePruningWhenStreamingToBlockNodesDisabled() {
        // Configure streamToBlockNodes to return false
        final Configuration mockConfig = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", BlockStreamWriterMode.FILE)
                .withValue("blockStream.buffer.isBufferPersistenceEnabled", false)
                .getOrCreateConfig();
        given(configProvider.getConfiguration()).willReturn(new VersionedConfigImpl(mockConfig, 1));

        // Create a new instance
        blockBufferService = initBufferService(configProvider);

        // Get the executor service via reflection
        final ScheduledExecutorService execSvc = (ScheduledExecutorService) execSvcHandle.get(blockBufferService);

        assertThat(execSvc).isNull();
        verifyNoInteractions(blockStreamMetrics);
    }

    @Test
    void testOpenBlockShouldNotNotifyBlockNodeConnectionManagerWhenStreamingToBlockNodesDisabled() {
        // Configure streamToBlockNodes to return false
        final Configuration mockConfig = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", BlockStreamWriterMode.FILE)
                .withValue("blockStream.buffer.isBufferPersistenceEnabled", false)
                .getOrCreateConfig();
        given(configProvider.getConfiguration()).willReturn(new VersionedConfigImpl(mockConfig, 1));

        // Create a new instance
        blockBufferService = initBufferService(configProvider);

        // Call openBlock
        blockBufferService.openBlock(TEST_BLOCK_NUMBER);

        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testBlockBufferNoBackpressureWhenStreamModeNotBlocksAndStreaming() throws Throwable {
        final Configuration config = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", "FILE_AND_GRPC")
                .withValue("blockStream.streamMode", "BOTH")
                .withValue("blockStream.blockPeriod", Duration.ofSeconds(1))
                .withValue("blockStream.buffer.maxBlocks", 10)
                .withValue("blockStream.buffer.pruneInterval", Duration.ZERO)
                .withValue("blockStream.buffer.actionStageThreshold", 50.0)
                .withValue("blockStream.buffer.actionGracePeriod", Duration.ofSeconds(2))
                .withValue("blockStream.buffer.recoveryThreshold", 100.0)
                .getOrCreateConfig();
        when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(config, 1));

        blockBufferService = initBufferService(configProvider);

        // The buffer will become fully saturated after 10 blocks
        for (int i = 1; i <= 10; ++i) {
            blockBufferService.openBlock(i);
            blockBufferService.closeBlock(i);
        }

        checkBufferHandle.invoke(blockBufferService);

        final PruneResult initialPruningResult =
                lastPruningResultRef(blockBufferService).get();
        assertThat(initialPruningResult).isNotNull();
        assertThat(initialPruningResult.saturationInfo().isSaturated()).isTrue();
        assertThat(initialPruningResult.pruneInfo().prunedBlockCount()).isZero();
        assertThat(initialPruningResult.checkInfo().blocksPendingAck()).isEqualTo(10);

        // back pressure should NOT be enabled
        final AtomicReference<CompletableFuture<Boolean>> backPressureFutureRef =
                backpressureCompletableFutureRef(blockBufferService);

        assertThat(backPressureFutureRef).hasNullValue();

        verify(blockStreamMetrics, times(10)).recordLatestBlockOpened(anyLong());
        verify(blockStreamMetrics, times(10)).recordBlockOpened();
        verify(blockStreamMetrics, times(10)).recordBlockClosed();
        verify(blockStreamMetrics).recordBufferSaturation(100.0D);
        verify(blockStreamMetrics).recordUnackedBlocksSaturation(100.0D);
        verify(blockStreamMetrics).recordUnackedBytesSaturation(anyDouble());
        verify(blockStreamMetrics).recordInProgressBlocksSaturation(0.0D);
        verify(blockStreamMetrics).recordNumberOfBlocksPruned(0);
        verify(blockStreamMetrics).recordBufferOldestBlock(1L);
        verify(blockStreamMetrics).recordBufferNewestBlock(10L);
        verify(blockStreamMetrics, atLeastOnce()).recordBlockItemsPerBlock(anyInt());
        verify(blockStreamMetrics, atLeastOnce()).recordBlockBytes(anyLong());
        verify(blockStreamMetrics).recordBufferedBlocks(10);
        verify(blockStreamMetrics).recordBufferedBlocksPendingAck(10);
        verify(blockStreamMetrics).recordBufferSizeInBytes(anyLong());
        verify(blockStreamMetrics).recordMinimumAcknowledgementsRequired(anyLong());
        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testOpenBlock_streamingDisabled() {
        when(configProvider.getConfiguration()).thenReturn(versionedConfiguration);
        when(blockBufferConfig.bufferDirectory()).thenReturn(testDir);
        when(versionedConfiguration.getConfigData(BlockStreamConfig.class)).thenReturn(blockStreamConfig);
        when(versionedConfiguration.getConfigData(BlockBufferConfig.class)).thenReturn(blockBufferConfig);
        blockBufferService = initBufferService(configProvider);
        final ConcurrentMap<Long, BlockState> buffer = blockBuffer(blockBufferService);

        blockBufferService.openBlock(10L);

        assertThat(buffer).isEmpty();

        verifyNoInteractions(blockStreamMetrics);
    }

    @Test
    void testAddItem_streamingDisabled() {
        when(configProvider.getConfiguration()).thenReturn(versionedConfiguration);
        when(versionedConfiguration.getConfigData(BlockStreamConfig.class)).thenReturn(blockStreamConfig);
        when(blockBufferConfig.bufferDirectory()).thenReturn(testDir);
        when(versionedConfiguration.getConfigData(BlockBufferConfig.class)).thenReturn(blockBufferConfig);
        blockBufferService = initBufferService(configProvider);
        final ConcurrentMap<Long, BlockState> buffer = blockBuffer(blockBufferService);

        final BlockItem item = BlockItem.newBuilder()
                .blockHeader(BlockHeader.newBuilder().number(10L).build())
                .build();

        addItem(blockBufferService, 10L, item);

        assertThat(buffer).isEmpty();

        verifyNoInteractions(blockStreamMetrics);
    }

    @Test
    void testCloseBlock_streamingDisabled() {
        when(configProvider.getConfiguration()).thenReturn(versionedConfiguration);
        when(versionedConfiguration.getConfigData(BlockStreamConfig.class)).thenReturn(blockStreamConfig);
        when(blockBufferConfig.bufferDirectory()).thenReturn(testDir);
        when(versionedConfiguration.getConfigData(BlockBufferConfig.class)).thenReturn(blockBufferConfig);
        blockBufferService = initBufferService(configProvider);

        blockBufferService.closeBlock(10L);

        verifyNoInteractions(blockStreamMetrics);
    }

    @Test
    void testEnsureNewBlocksPermitted_streamingDisabled() throws InterruptedException {
        when(configProvider.getConfiguration()).thenReturn(versionedConfiguration);
        when(versionedConfiguration.getConfigData(BlockStreamConfig.class)).thenReturn(blockStreamConfig);
        when(blockBufferConfig.bufferDirectory()).thenReturn(testDir);
        when(versionedConfiguration.getConfigData(BlockBufferConfig.class)).thenReturn(blockBufferConfig);
        blockBufferService = initBufferService(configProvider);
        final AtomicReference<CompletableFuture<Boolean>> backPressureFutureRef =
                backpressureCompletableFutureRef(blockBufferService);

        backPressureFutureRef.set(new CompletableFuture<>());

        final CountDownLatch doneLatch = new CountDownLatch(1);

        ForkJoinPool.commonPool().execute(() -> {
            blockBufferService.ensureNewBlocksPermitted();
            doneLatch.countDown();
        });

        assertThat(doneLatch.await(1, TimeUnit.SECONDS)).isTrue();

        verifyNoInteractions(blockStreamMetrics);
    }

    @Test
    void testCheckBuffer_fromBelowActionStageToSaturated() throws Throwable {
        setupState(2, false);

        checkBufferHandle.invoke(blockBufferService);

        BlockBufferSaturationInfo saturationInfo = blockBufferService.latestBufferSaturationInfo();
        assertThat(saturationInfo).isNotNull();
        assertThat(saturationInfo.isAtActionStage()).isFalse();
        assertThat(saturationInfo.maxSaturationPercent()).isEqualTo(20.0D);

        PruneResult pruneResult = lastPruningResultRef(blockBufferService).get();
        assertThat(pruneResult).isNotNull();
        assertThat(pruneResult.saturationInfo().isSaturated()).isFalse();
        assertThat(pruneResult.checkInfo().blocksPendingAck()).isEqualTo(2);

        // 2 blocks are unacked, add 8 more to fill the buffer
        for (int i = 3; i <= 10; ++i) {
            blockBufferService.openBlock(i);
            blockBufferService.closeBlock(i);
        }

        checkBufferHandle.invoke(blockBufferService);

        saturationInfo = blockBufferService.latestBufferSaturationInfo();
        assertThat(saturationInfo).isNotNull();
        assertThat(saturationInfo.isAtActionStage()).isTrue();
        assertThat(saturationInfo.maxSaturationPercent()).isEqualTo(100.0D);

        pruneResult = lastPruningResultRef(blockBufferService).get();
        assertThat(pruneResult).isNotNull();
        assertThat(pruneResult.saturationInfo().isSaturated()).isTrue();
        assertThat(pruneResult.checkInfo().blocksPendingAck()).isEqualTo(10);

        // back pressure should be enabled
        final AtomicReference<CompletableFuture<Boolean>> backPressureFutureRef =
                backpressureCompletableFutureRef(blockBufferService);
        assertThat(backPressureFutureRef).doesNotHaveNullValue();
        assertThat(backPressureFutureRef.get()).isNotCompleted();

        verify(blockStreamMetrics, times(8)).recordLatestBlockOpened(anyLong());
        verify(blockStreamMetrics, times(8)).recordBlockOpened();
        verify(blockStreamMetrics, times(8)).recordBlockClosed();
        verify(blockStreamMetrics, atLeastOnce()).recordBackPressureActive();
        verify(blockStreamMetrics, atLeastOnce()).recordBufferSaturation(100.0D);
        verify(blockStreamMetrics).recordBackPressureDisabled();
        verify(blockStreamMetrics, times(2)).recordBufferSaturation(anyDouble());
        verify(blockStreamMetrics, times(2)).recordUnackedBlocksSaturation(anyDouble());
        verify(blockStreamMetrics, times(2)).recordUnackedBytesSaturation(anyDouble());
        verify(blockStreamMetrics, times(2)).recordInProgressBlocksSaturation(anyDouble());
        verify(blockStreamMetrics, times(2)).recordNumberOfBlocksPruned(0);
        verify(blockStreamMetrics, times(2)).recordBufferOldestBlock(anyLong());
        verify(blockStreamMetrics, times(2)).recordBufferNewestBlock(anyLong());
        verify(blockStreamMetrics, atLeastOnce()).recordBlockItemsPerBlock(anyInt());
        verify(blockStreamMetrics, atLeastOnce()).recordBlockBytes(anyLong());
        verify(blockStreamMetrics, times(2)).recordBufferedBlocks(anyInt());
        verify(blockStreamMetrics, times(2)).recordBufferedBlocksPendingAck(anyInt());
        verify(blockStreamMetrics, times(2)).recordBufferSizeInBytes(anyLong());
        verify(blockStreamMetrics, times(2)).recordMinimumAcknowledgementsRequired(anyLong());
        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testCheckBuffer_fromBelowActionStageToActionStage() throws Throwable {
        setupState(2, false);

        checkBufferHandle.invoke(blockBufferService);

        PruneResult pruneResult = lastPruningResultRef(blockBufferService).get();
        assertThat(pruneResult).isNotNull();
        assertThat(pruneResult.saturationInfo().isSaturated()).isFalse();
        assertThat(pruneResult.checkInfo().blocksPendingAck()).isEqualTo(2);

        BlockBufferSaturationInfo saturationInfo = blockBufferService.latestBufferSaturationInfo();
        assertThat(saturationInfo).isNotNull();
        assertThat(saturationInfo.isAtActionStage()).isFalse();
        assertThat(saturationInfo.maxSaturationPercent()).isEqualTo(20.0D);

        // 2 blocks are unacked, add 5 more to trigger the action stage
        for (int i = 3; i <= 7; ++i) {
            blockBufferService.openBlock(i);
            blockBufferService.closeBlock(i);
            verify(blockStreamMetrics).recordLatestBlockOpened(i);
        }

        checkBufferHandle.invoke(blockBufferService);

        pruneResult = lastPruningResultRef(blockBufferService).get();
        assertThat(pruneResult).isNotNull();
        assertThat(pruneResult.saturationInfo().isSaturated()).isFalse();
        assertThat(pruneResult.checkInfo().blocksPendingAck()).isEqualTo(7);
        assertThat(pruneResult.saturationInfo().maxSaturationPercent()).isEqualTo(70.0D);

        saturationInfo = blockBufferService.latestBufferSaturationInfo();
        assertThat(saturationInfo).isNotNull();
        assertThat(saturationInfo.isAtActionStage()).isTrue();
        assertThat(saturationInfo.maxSaturationPercent()).isEqualTo(70.0D);

        // back pressure should NOT be enabled
        final AtomicReference<CompletableFuture<Boolean>> backPressureFutureRef =
                backpressureCompletableFutureRef(blockBufferService);
        assertThat(backPressureFutureRef).hasNullValue();

        verify(blockStreamMetrics, times(5)).recordBlockOpened();
        verify(blockStreamMetrics, times(5)).recordBlockClosed();
        verify(blockStreamMetrics)
                .recordBufferSaturation(pruneResult.saturationInfo().maxSaturationPercent());
        verify(blockStreamMetrics).recordBackPressureDisabled();
        verify(blockStreamMetrics).recordBackPressureActionStage();
        verify(blockStreamMetrics, times(2)).recordBufferSaturation(anyDouble());
        verify(blockStreamMetrics, times(2)).recordUnackedBlocksSaturation(anyDouble());
        verify(blockStreamMetrics, times(2)).recordUnackedBytesSaturation(anyDouble());
        verify(blockStreamMetrics, times(2)).recordInProgressBlocksSaturation(anyDouble());
        verify(blockStreamMetrics, times(2)).recordNumberOfBlocksPruned(0);
        verify(blockStreamMetrics, times(2)).recordBufferOldestBlock(anyLong());
        verify(blockStreamMetrics, times(2)).recordBufferNewestBlock(anyLong());
        verify(blockStreamMetrics, atLeastOnce()).recordBlockItemsPerBlock(anyInt());
        verify(blockStreamMetrics, atLeastOnce()).recordBlockBytes(anyLong());
        verify(blockStreamMetrics, times(2)).recordBufferedBlocks(anyInt());
        verify(blockStreamMetrics, times(2)).recordBufferedBlocksPendingAck(anyInt());
        verify(blockStreamMetrics, times(2)).recordBufferSizeInBytes(anyLong());
        verify(blockStreamMetrics, times(2)).recordMinimumAcknowledgementsRequired(anyLong());
        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testCheckBuffer_fromBelowActionStageToBelowActionStage() throws Throwable {
        setupState(2, false);

        checkBufferHandle.invoke(blockBufferService);

        PruneResult pruneResult = lastPruningResultRef(blockBufferService).get();
        assertThat(pruneResult).isNotNull();
        assertThat(pruneResult.saturationInfo().isSaturated()).isFalse();
        assertThat(pruneResult.checkInfo().blocksPendingAck()).isEqualTo(2);

        BlockBufferSaturationInfo saturationInfo = blockBufferService.latestBufferSaturationInfo();
        assertThat(saturationInfo).isNotNull();
        assertThat(saturationInfo.isAtActionStage()).isFalse();
        assertThat(saturationInfo.maxSaturationPercent()).isEqualTo(20.0D);

        // 2 blocks are unacked, add 2 more to stay below the action stage
        for (int i = 3; i <= 4; ++i) {
            blockBufferService.openBlock(i);
            blockBufferService.closeBlock(i);
        }

        checkBufferHandle.invoke(blockBufferService);

        pruneResult = lastPruningResultRef(blockBufferService).get();
        assertThat(pruneResult).isNotNull();
        assertThat(pruneResult.saturationInfo().isSaturated()).isFalse();
        assertThat(pruneResult.checkInfo().blocksPendingAck()).isEqualTo(4);

        saturationInfo = blockBufferService.latestBufferSaturationInfo();
        assertThat(saturationInfo).isNotNull();
        assertThat(saturationInfo.isAtActionStage()).isFalse();
        assertThat(saturationInfo.maxSaturationPercent()).isEqualTo(40.0D);

        // back pressure should NOT be enabled
        final AtomicReference<CompletableFuture<Boolean>> backPressureFutureRef =
                backpressureCompletableFutureRef(blockBufferService);
        assertThat(backPressureFutureRef).hasNullValue();

        verify(blockStreamMetrics).recordLatestBlockOpened(3L);
        verify(blockStreamMetrics).recordLatestBlockOpened(4L);
        verify(blockStreamMetrics, times(2)).recordBlockOpened();
        verify(blockStreamMetrics, times(2)).recordBlockClosed();
        verify(blockStreamMetrics, times(2)).recordBufferSaturation(anyDouble());
        verify(blockStreamMetrics, times(2)).recordUnackedBlocksSaturation(anyDouble());
        verify(blockStreamMetrics, times(2)).recordUnackedBytesSaturation(anyDouble());
        verify(blockStreamMetrics, times(2)).recordInProgressBlocksSaturation(anyDouble());
        verify(blockStreamMetrics, times(2)).recordBackPressureDisabled();
        verify(blockStreamMetrics, times(2)).recordNumberOfBlocksPruned(0);
        verify(blockStreamMetrics, times(2)).recordBufferOldestBlock(anyLong());
        verify(blockStreamMetrics, times(2)).recordBufferNewestBlock(anyLong());
        verify(blockStreamMetrics, atLeastOnce()).recordBlockItemsPerBlock(anyInt());
        verify(blockStreamMetrics, atLeastOnce()).recordBlockBytes(anyLong());
        verify(blockStreamMetrics, times(2)).recordBufferedBlocks(anyInt());
        verify(blockStreamMetrics, times(2)).recordBufferedBlocksPendingAck(anyInt());
        verify(blockStreamMetrics, times(2)).recordBufferSizeInBytes(anyLong());
        verify(blockStreamMetrics, times(2)).recordMinimumAcknowledgementsRequired(anyLong());
        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testCheckBuffer_fromActionStageToSaturated() throws Throwable {
        setupState(7, true);

        checkBufferHandle.invoke(blockBufferService);

        PruneResult pruneResult = lastPruningResultRef(blockBufferService).get();
        assertThat(pruneResult).isNotNull();
        assertThat(pruneResult.saturationInfo().isSaturated()).isFalse();
        assertThat(pruneResult.checkInfo().blocksPendingAck()).isEqualTo(7);

        BlockBufferSaturationInfo saturationInfo = blockBufferService.latestBufferSaturationInfo();
        assertThat(saturationInfo).isNotNull();
        assertThat(saturationInfo.isAtActionStage()).isTrue();
        assertThat(saturationInfo.maxSaturationPercent()).isEqualTo(70.0D);

        // 7 blocks are unacked, add 3 more to fill the buffer
        blockBufferService.openBlock(8);
        blockBufferService.closeBlock(8);
        blockBufferService.openBlock(9);
        blockBufferService.closeBlock(9);
        blockBufferService.openBlock(10);
        blockBufferService.closeBlock(10);

        checkBufferHandle.invoke(blockBufferService);

        pruneResult = lastPruningResultRef(blockBufferService).get();
        assertThat(pruneResult).isNotNull();
        assertThat(pruneResult.saturationInfo().isSaturated()).isTrue();
        assertThat(pruneResult.checkInfo().blocksPendingAck()).isEqualTo(10);

        saturationInfo = blockBufferService.latestBufferSaturationInfo();
        assertThat(saturationInfo).isNotNull();
        assertThat(saturationInfo.isAtActionStage()).isTrue();
        assertThat(saturationInfo.maxSaturationPercent()).isEqualTo(100.0D);

        // back pressure should be enabled
        final AtomicReference<CompletableFuture<Boolean>> backPressureFutureRef =
                backpressureCompletableFutureRef(blockBufferService);
        assertThat(backPressureFutureRef).doesNotHaveNullValue();
        assertThat(backPressureFutureRef.get()).isNotCompleted();

        verify(blockStreamMetrics).recordLatestBlockOpened(8L);
        verify(blockStreamMetrics).recordLatestBlockOpened(9L);
        verify(blockStreamMetrics).recordLatestBlockOpened(10L);
        verify(blockStreamMetrics, times(3)).recordBlockOpened();
        verify(blockStreamMetrics, times(3)).recordBlockClosed();
        verify(blockStreamMetrics, times(2)).recordBufferSaturation(anyDouble());
        verify(blockStreamMetrics, times(2)).recordUnackedBlocksSaturation(anyDouble());
        verify(blockStreamMetrics, times(2)).recordUnackedBytesSaturation(anyDouble());
        verify(blockStreamMetrics, times(2)).recordInProgressBlocksSaturation(anyDouble());
        verify(blockStreamMetrics).recordBackPressureActive();
        verify(blockStreamMetrics).recordBackPressureActionStage();
        verify(blockStreamMetrics, times(2)).recordNumberOfBlocksPruned(0);
        verify(blockStreamMetrics, times(2)).recordBufferOldestBlock(anyLong());
        verify(blockStreamMetrics, times(2)).recordBufferNewestBlock(anyLong());
        verify(blockStreamMetrics, atLeastOnce()).recordBlockItemsPerBlock(anyInt());
        verify(blockStreamMetrics, atLeastOnce()).recordBlockBytes(anyLong());
        verify(blockStreamMetrics, times(2)).recordBufferedBlocks(anyInt());
        verify(blockStreamMetrics, times(2)).recordBufferedBlocksPendingAck(anyInt());
        verify(blockStreamMetrics, times(2)).recordBufferSizeInBytes(anyLong());
        verify(blockStreamMetrics, times(2)).recordMinimumAcknowledgementsRequired(anyLong());
        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testCheckBuffer_fromActionStageToActionStage() throws Throwable {
        setupState(7, true);

        checkBufferHandle.invoke(blockBufferService);

        PruneResult pruneResult = lastPruningResultRef(blockBufferService).get();
        assertThat(pruneResult).isNotNull();
        assertThat(pruneResult.saturationInfo().isSaturated()).isFalse();
        assertThat(pruneResult.checkInfo().blocksPendingAck()).isEqualTo(7);

        BlockBufferSaturationInfo saturationInfo = blockBufferService.latestBufferSaturationInfo();
        assertThat(saturationInfo).isNotNull();
        assertThat(saturationInfo.isAtActionStage()).isTrue();
        assertThat(saturationInfo.maxSaturationPercent()).isEqualTo(70.0D);

        // 7 blocks are unacked, add 1 more but don't fill the buffer
        blockBufferService.openBlock(8);
        blockBufferService.closeBlock(8);

        checkBufferHandle.invoke(blockBufferService);

        pruneResult = lastPruningResultRef(blockBufferService).get();
        assertThat(pruneResult).isNotNull();
        assertThat(pruneResult.saturationInfo().isSaturated()).isFalse();
        assertThat(pruneResult.checkInfo().blocksPendingAck()).isEqualTo(8);

        saturationInfo = blockBufferService.latestBufferSaturationInfo();
        assertThat(saturationInfo).isNotNull();
        assertThat(saturationInfo.isAtActionStage()).isTrue();
        assertThat(saturationInfo.maxSaturationPercent()).isEqualTo(80.0D);

        // back pressure should NOT be enabled
        final AtomicReference<CompletableFuture<Boolean>> backPressureFutureRef =
                backpressureCompletableFutureRef(blockBufferService);
        assertThat(backPressureFutureRef).hasNullValue();

        verify(blockStreamMetrics).recordLatestBlockOpened(8L);
        verify(blockStreamMetrics).recordBlockOpened();
        verify(blockStreamMetrics).recordBlockClosed();
        verify(blockStreamMetrics).recordBufferSaturation(80.0D);
        verify(blockStreamMetrics, times(2)).recordBufferSaturation(anyDouble());
        verify(blockStreamMetrics, times(2)).recordUnackedBlocksSaturation(anyDouble());
        verify(blockStreamMetrics, times(2)).recordUnackedBytesSaturation(anyDouble());
        verify(blockStreamMetrics, times(2)).recordInProgressBlocksSaturation(anyDouble());
        verify(blockStreamMetrics, times(2)).recordBackPressureActionStage();
        verify(blockStreamMetrics, times(2)).recordNumberOfBlocksPruned(0);
        verify(blockStreamMetrics, times(2)).recordBufferOldestBlock(1L);
        verify(blockStreamMetrics, times(2)).recordBufferNewestBlock(anyLong());
        verify(blockStreamMetrics, atLeastOnce()).recordBlockItemsPerBlock(anyInt());
        verify(blockStreamMetrics, atLeastOnce()).recordBlockBytes(anyLong());
        verify(blockStreamMetrics, times(2)).recordBufferedBlocks(anyInt());
        verify(blockStreamMetrics, times(2)).recordBufferedBlocksPendingAck(anyInt());
        verify(blockStreamMetrics, times(2)).recordBufferSizeInBytes(anyLong());
        verify(blockStreamMetrics, times(2)).recordMinimumAcknowledgementsRequired(anyLong());
        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testCheckBuffer_fromActionStageToBelowActionStage() throws Throwable {
        setupState(7, true);

        checkBufferHandle.invoke(blockBufferService);

        PruneResult pruneResult = lastPruningResultRef(blockBufferService).get();
        assertThat(pruneResult).isNotNull();
        assertThat(pruneResult.saturationInfo().isSaturated()).isFalse();
        assertThat(pruneResult.checkInfo().blocksPendingAck()).isEqualTo(7);

        BlockBufferSaturationInfo saturationInfo = blockBufferService.latestBufferSaturationInfo();
        assertThat(saturationInfo).isNotNull();
        assertThat(saturationInfo.isAtActionStage()).isTrue();
        assertThat(saturationInfo.maxSaturationPercent()).isEqualTo(70.0D);

        // 7 blocks are unacked, ack up to block 5 so we will fall below the action stage
        blockBufferService.acknowledgeBlock(5L, bn1StreamingEndpoint);

        checkBufferHandle.invoke(blockBufferService);

        pruneResult = lastPruningResultRef(blockBufferService).get();
        assertThat(pruneResult).isNotNull();
        assertThat(pruneResult.saturationInfo().isSaturated()).isFalse();
        assertThat(pruneResult.checkInfo().blocksPendingAck()).isEqualTo(2);

        saturationInfo = blockBufferService.latestBufferSaturationInfo();
        assertThat(saturationInfo).isNotNull();
        assertThat(saturationInfo.isAtActionStage()).isFalse();
        assertThat(saturationInfo.maxSaturationPercent()).isEqualTo(20.0D);

        // back pressure should NOT be enabled
        final AtomicReference<CompletableFuture<Boolean>> backPressureFutureRef =
                backpressureCompletableFutureRef(blockBufferService);
        assertThat(backPressureFutureRef).hasNullValue();

        verify(blockStreamMetrics).recordLatestBlockAcked(5L);
        verify(blockStreamMetrics, times(2)).recordBufferSaturation(anyDouble());
        verify(blockStreamMetrics, times(2)).recordUnackedBlocksSaturation(anyDouble());
        verify(blockStreamMetrics, times(2)).recordUnackedBytesSaturation(anyDouble());
        verify(blockStreamMetrics, times(2)).recordInProgressBlocksSaturation(anyDouble());
        verify(blockStreamMetrics).recordBackPressureActionStage();
        verify(blockStreamMetrics).recordBackPressureDisabled();
        verify(blockStreamMetrics, times(2)).recordNumberOfBlocksPruned(anyInt());
        verify(blockStreamMetrics, times(2)).recordBufferOldestBlock(anyLong());
        verify(blockStreamMetrics, times(2)).recordBufferNewestBlock(anyLong());
        verify(blockStreamMetrics, times(2)).recordBufferedBlocks(anyInt());
        verify(blockStreamMetrics, times(2)).recordBufferedBlocksPendingAck(anyInt());
        verify(blockStreamMetrics, times(2)).recordBufferSizeInBytes(anyLong());
        verify(blockStreamMetrics, times(2)).recordMinimumAcknowledgementsRequired(anyLong());
        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testCheckBuffer_fromSaturatedToSaturated() throws Throwable {
        setupState(10, true);

        checkBufferHandle.invoke(blockBufferService);

        PruneResult pruneResult = lastPruningResultRef(blockBufferService).get();
        assertThat(pruneResult).isNotNull();
        assertThat(pruneResult.saturationInfo().isSaturated()).isTrue();
        assertThat(pruneResult.checkInfo().blocksPendingAck()).isEqualTo(10);

        BlockBufferSaturationInfo saturationInfo = blockBufferService.latestBufferSaturationInfo();
        assertThat(saturationInfo).isNotNull();
        assertThat(saturationInfo.isAtActionStage()).isTrue();
        assertThat(saturationInfo.maxSaturationPercent()).isEqualTo(100.0D);

        checkBufferHandle.invoke(blockBufferService);

        pruneResult = lastPruningResultRef(blockBufferService).get();
        assertThat(pruneResult).isNotNull();
        assertThat(pruneResult.saturationInfo().isSaturated()).isTrue();
        assertThat(pruneResult.checkInfo().blocksPendingAck()).isEqualTo(10);

        saturationInfo = blockBufferService.latestBufferSaturationInfo();
        assertThat(saturationInfo).isNotNull();
        assertThat(saturationInfo.isAtActionStage()).isTrue();
        assertThat(saturationInfo.maxSaturationPercent()).isEqualTo(100.0D);

        // back pressure should be enabled
        final AtomicReference<CompletableFuture<Boolean>> backPressureFutureRef =
                backpressureCompletableFutureRef(blockBufferService);
        assertThat(backPressureFutureRef).doesNotHaveNullValue();
        assertThat(backPressureFutureRef.get()).isNotCompleted();

        verify(blockStreamMetrics, times(2)).recordBufferSaturation(100.0D);
        verify(blockStreamMetrics, times(2)).recordUnackedBlocksSaturation(100.0D);
        verify(blockStreamMetrics, times(2)).recordUnackedBytesSaturation(anyDouble());
        verify(blockStreamMetrics, times(2)).recordInProgressBlocksSaturation(0.0D);
        verify(blockStreamMetrics, times(2)).recordNumberOfBlocksPruned(0);
        verify(blockStreamMetrics, times(2)).recordBufferOldestBlock(1L);
        verify(blockStreamMetrics, times(2)).recordBufferNewestBlock(10L);
        verify(blockStreamMetrics, times(2)).recordBufferedBlocks(10);
        verify(blockStreamMetrics, times(2)).recordBufferedBlocksPendingAck(10);
        verify(blockStreamMetrics, times(2)).recordBufferSizeInBytes(anyLong());
        verify(blockStreamMetrics, times(2)).recordMinimumAcknowledgementsRequired(anyLong());
        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testCheckBuffer_fromSaturatedToActionStage() throws Throwable {
        setupState(10, true);

        checkBufferHandle.invoke(blockBufferService);

        PruneResult pruneResult = lastPruningResultRef(blockBufferService).get();
        assertThat(pruneResult).isNotNull();
        assertThat(pruneResult.saturationInfo().isSaturated()).isTrue();
        assertThat(pruneResult.checkInfo().blocksPendingAck()).isEqualTo(10);

        BlockBufferSaturationInfo saturationInfo = blockBufferService.latestBufferSaturationInfo();
        assertThat(saturationInfo).isNotNull();
        assertThat(saturationInfo.isAtActionStage()).isTrue();
        assertThat(saturationInfo.maxSaturationPercent()).isEqualTo(100.0D);

        // ack block 4 to be between the action stage and being saturated
        blockBufferService.acknowledgeBlock(4L, bn1StreamingEndpoint);

        checkBufferHandle.invoke(blockBufferService);

        pruneResult = lastPruningResultRef(blockBufferService).get();
        assertThat(pruneResult).isNotNull();
        assertThat(pruneResult.saturationInfo().isSaturated()).isFalse();
        assertThat(pruneResult.checkInfo().blocksPendingAck()).isEqualTo(6);

        saturationInfo = blockBufferService.latestBufferSaturationInfo();
        assertThat(saturationInfo).isNotNull();
        assertThat(saturationInfo.isAtActionStage()).isTrue();
        assertThat(saturationInfo.maxSaturationPercent()).isEqualTo(60.0D);

        // back pressure should be enabled
        final AtomicReference<CompletableFuture<Boolean>> backPressureFutureRef =
                backpressureCompletableFutureRef(blockBufferService);
        assertThat(backPressureFutureRef).doesNotHaveNullValue();
        final CompletableFuture<Boolean> backPressureFuture = backPressureFutureRef.get();
        assertThat(backPressureFuture).isCompleted();
        assertThat(backPressureFuture.get()).isTrue(); // back pressure is not enabled

        verify(blockStreamMetrics).recordLatestBlockAcked(4L);
        verify(blockStreamMetrics, times(2)).recordBufferSaturation(anyDouble());
        verify(blockStreamMetrics, times(2)).recordUnackedBlocksSaturation(anyDouble());
        verify(blockStreamMetrics, times(2)).recordUnackedBytesSaturation(anyDouble());
        verify(blockStreamMetrics, times(2)).recordInProgressBlocksSaturation(anyDouble());
        verify(blockStreamMetrics).recordBackPressureActionStage();
        verify(blockStreamMetrics, times(2)).recordNumberOfBlocksPruned(anyInt());
        verify(blockStreamMetrics, times(2)).recordBufferOldestBlock(anyLong());
        verify(blockStreamMetrics, times(2)).recordBufferNewestBlock(anyLong());
        verify(blockStreamMetrics, times(2)).recordBufferedBlocks(anyInt());
        verify(blockStreamMetrics, times(2)).recordBufferedBlocksPendingAck(anyInt());
        verify(blockStreamMetrics, times(2)).recordBufferSizeInBytes(anyLong());
        verify(blockStreamMetrics, times(2)).recordMinimumAcknowledgementsRequired(anyLong());
        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testCheckBuffer_fromSaturatedToBelowActionStage() throws Throwable {
        setupState(10, true);

        checkBufferHandle.invoke(blockBufferService);

        PruneResult pruneResult = lastPruningResultRef(blockBufferService).get();
        assertThat(pruneResult).isNotNull();
        assertThat(pruneResult.saturationInfo().isSaturated()).isTrue();
        assertThat(pruneResult.checkInfo().blocksPendingAck()).isEqualTo(10);

        BlockBufferSaturationInfo saturationInfo = blockBufferService.latestBufferSaturationInfo();
        assertThat(saturationInfo).isNotNull();
        assertThat(saturationInfo.isAtActionStage()).isTrue();
        assertThat(saturationInfo.maxSaturationPercent()).isEqualTo(100.0D);

        // ack block 10 to allow the buffer to fall below the action stage
        blockBufferService.acknowledgeBlock(10L, bn1StreamingEndpoint);

        checkBufferHandle.invoke(blockBufferService);

        pruneResult = lastPruningResultRef(blockBufferService).get();
        assertThat(pruneResult).isNotNull();
        assertThat(pruneResult.saturationInfo().isSaturated()).isFalse();
        assertThat(pruneResult.checkInfo().blocksPendingAck()).isZero();

        saturationInfo = blockBufferService.latestBufferSaturationInfo();
        assertThat(saturationInfo).isNotNull();
        assertThat(saturationInfo.isAtActionStage()).isFalse();
        assertThat(saturationInfo.maxSaturationPercent()).isEqualTo(0.0D);

        // back pressure should be enabled
        final AtomicReference<CompletableFuture<Boolean>> backPressureFutureRef =
                backpressureCompletableFutureRef(blockBufferService);
        assertThat(backPressureFutureRef).doesNotHaveNullValue();
        final CompletableFuture<Boolean> backPressureFuture = backPressureFutureRef.get();
        assertThat(backPressureFuture).isCompleted();
        assertThat(backPressureFuture.get()).isTrue(); // back pressure is not enabled

        verify(blockStreamMetrics).recordLatestBlockAcked(10L);
        verify(blockStreamMetrics, times(2)).recordBufferSaturation(anyDouble());
        verify(blockStreamMetrics, times(2)).recordUnackedBlocksSaturation(anyDouble());
        verify(blockStreamMetrics, times(2)).recordUnackedBytesSaturation(anyDouble());
        verify(blockStreamMetrics, times(2)).recordInProgressBlocksSaturation(anyDouble());
        verify(blockStreamMetrics).recordBackPressureDisabled();
        verify(blockStreamMetrics, times(2)).recordNumberOfBlocksPruned(anyInt());
        verify(blockStreamMetrics, times(2)).recordBufferOldestBlock(anyLong());
        verify(blockStreamMetrics, times(2)).recordBufferNewestBlock(anyLong());
        verify(blockStreamMetrics, times(2)).recordBufferedBlocks(anyInt());
        verify(blockStreamMetrics, times(2)).recordBufferedBlocksPendingAck(anyInt());
        verify(blockStreamMetrics, times(2)).recordBufferSizeInBytes(anyLong());
        verify(blockStreamMetrics, times(2)).recordMinimumAcknowledgementsRequired(anyLong());
        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testCheckBuffer_disableBackPressureIfRecovered() throws Throwable {
        final Configuration config = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", "GRPC")
                .withValue("blockStream.streamMode", "BLOCKS")
                .withValue("blockStream.blockPeriod", Duration.ofSeconds(1))
                .withValue("blockStream.buffer.maxBlocks", 10)
                .withValue("blockStream.buffer.recoveryThreshold", 70.0)
                .withValue("blockStream.buffer.isBufferPersistenceEnabled", false)
                .withValue("blockStream.buffer.minAcksRequiredPerBlock", 2)
                .getOrCreateConfig();
        when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(config, 1));

        blockBufferService = initBufferService(configProvider);

        // saturate the buffer
        for (int i = 0; i < 10; ++i) {
            blockBufferService.openBlock(i);
            blockBufferService.closeBlock(i);
            verify(blockStreamMetrics).recordLatestBlockOpened(i);
        }

        checkBufferHandle.invoke(blockBufferService);

        final PruneResult pruneResult1 =
                lastPruningResultRef(blockBufferService).get();
        assertThat(pruneResult1).isNotNull();
        assertThat(pruneResult1.saturationInfo().isSaturated()).isTrue();
        assertThat(pruneResult1.saturationInfo().maxSaturationPercent()).isEqualTo(100.0);

        final BlockBufferSaturationInfo saturationInfo1 = blockBufferService.latestBufferSaturationInfo();
        assertThat(saturationInfo1).isNotNull();
        assertThat(saturationInfo1.isAtActionStage()).isTrue();
        assertThat(saturationInfo1.maxSaturationPercent()).isEqualTo(100.0D);

        verify(blockStreamMetrics, times(10)).recordBlockOpened();
        verify(blockStreamMetrics, times(10)).recordBlockClosed();
        verify(blockStreamMetrics).recordNumberOfBlocksPruned(0);
        verify(blockStreamMetrics).recordBufferSaturation(100.0D);
        verify(blockStreamMetrics).recordUnackedBlocksSaturation(100.0D);
        verify(blockStreamMetrics).recordUnackedBytesSaturation(anyDouble());
        verify(blockStreamMetrics).recordInProgressBlocksSaturation(0.0D);
        verify(blockStreamMetrics).recordBackPressureActive();
        verify(blockStreamMetrics).recordNumberOfBlocksPruned(0);
        verify(blockStreamMetrics).recordBufferOldestBlock(0L);
        verify(blockStreamMetrics).recordBufferNewestBlock(9L);
        verify(blockStreamMetrics).recordBufferedBlocks(10);
        verify(blockStreamMetrics).recordBufferedBlocksPendingAck(10);
        verify(blockStreamMetrics).recordBufferSizeInBytes(anyLong());
        verify(blockStreamMetrics).recordMinimumAcknowledgementsRequired(anyLong());
        verifyBlockSizingMetrics();
        verifyNoMoreInteractions(blockStreamMetrics);
        reset(blockStreamMetrics);

        final AtomicReference<CompletableFuture<Boolean>> backPressureFutureRef1 =
                backpressureCompletableFutureRef(blockBufferService);
        assertThat(backPressureFutureRef1).doesNotHaveNullValue();
        assertThat(backPressureFutureRef1.get()).isNotCompleted();

        // ACK two blocks, which should bring us to 80% saturation... still above the recovery threshold
        // Note: we require 2 ACKs per block, so after the first ACK backpressure should still be active
        assertThat(blockBufferService.acknowledgeBlock(1L, bn1StreamingEndpoint))
                .isEqualTo(-1L);

        checkBufferHandle.invoke(blockBufferService);

        // the buffer status should match the previous check
        final BlockBufferSaturationInfo saturationInfo1b = blockBufferService.latestBufferSaturationInfo();
        assertThat(saturationInfo1b).isNotNull();
        assertThat(saturationInfo1b.maxSaturationPercent()).isEqualTo(saturationInfo1.maxSaturationPercent());
        assertThat(saturationInfo1b.isAtActionStage()).isEqualTo(saturationInfo1.isAtActionStage());
        reset(blockStreamMetrics);

        // add the second ACK to advance the acknowledgement high watermark
        assertThat(blockBufferService.acknowledgeBlock(1L, bn2StreamingEndpoint))
                .isEqualTo(1L);

        checkBufferHandle.invoke(blockBufferService);

        final PruneResult pruneResult2 =
                lastPruningResultRef(blockBufferService).get();
        assertThat(pruneResult2).isNotNull();
        assertThat(pruneResult2.saturationInfo().isSaturated()).isFalse();
        assertThat(pruneResult2.saturationInfo().maxSaturationPercent()).isEqualTo(80.0);

        final BlockBufferSaturationInfo saturationInfo2 = blockBufferService.latestBufferSaturationInfo();
        assertThat(saturationInfo2).isNotNull();
        assertThat(saturationInfo2.isAtActionStage()).isTrue();
        assertThat(saturationInfo2.maxSaturationPercent()).isEqualTo(80.0D);

        final AtomicReference<CompletableFuture<Boolean>> backPressureFutureRef2 =
                backpressureCompletableFutureRef(blockBufferService);
        assertThat(backPressureFutureRef2).doesNotHaveNullValue();
        assertThat(backPressureFutureRef2.get()).isNotCompleted();

        verify(blockStreamMetrics).recordLatestBlockAcked(1L);
        verify(blockStreamMetrics).recordBufferSaturation(80.0D);
        verify(blockStreamMetrics).recordUnackedBlocksSaturation(80.0D);
        verify(blockStreamMetrics).recordUnackedBytesSaturation(0.0D);
        verify(blockStreamMetrics).recordInProgressBlocksSaturation(0.0D);
        verify(blockStreamMetrics).recordBackPressureRecovering();
        verify(blockStreamMetrics).recordNumberOfBlocksPruned(0);
        verify(blockStreamMetrics).recordBufferOldestBlock(0L);
        verify(blockStreamMetrics).recordBufferNewestBlock(9L);
        verify(blockStreamMetrics).recordBufferedBlocks(10);
        verify(blockStreamMetrics).recordBufferedBlocksPendingAck(8);
        verify(blockStreamMetrics).recordBufferSizeInBytes(anyLong());
        verify(blockStreamMetrics).recordMinimumAcknowledgementsRequired(anyLong());
        verifyNoMoreInteractions(blockStreamMetrics);
        reset(blockStreamMetrics);

        // ACK one more block to get to the recovery threshold
        assertThat(blockBufferService.acknowledgeBlock(2L, bn1StreamingEndpoint))
                .isEqualTo(1L);

        checkBufferHandle.invoke(blockBufferService);

        // the buffer status should match the previous check
        final BlockBufferSaturationInfo saturationInfo2b = blockBufferService.latestBufferSaturationInfo();
        assertThat(saturationInfo2b).isNotNull();
        assertThat(saturationInfo2b.maxSaturationPercent()).isEqualTo(saturationInfo2.maxSaturationPercent());
        assertThat(saturationInfo2b.isAtActionStage()).isEqualTo(saturationInfo2.isAtActionStage());
        reset(blockStreamMetrics);

        // add another ACK to advance the acknowledgement high watermark
        assertThat(blockBufferService.acknowledgeBlock(2L, bn2StreamingEndpoint))
                .isEqualTo(2L);

        checkBufferHandle.invoke(blockBufferService);

        final PruneResult pruneResult3 =
                lastPruningResultRef(blockBufferService).get();
        assertThat(pruneResult3).isNotNull();
        assertThat(pruneResult3.saturationInfo().isSaturated()).isFalse();
        assertThat(pruneResult3.saturationInfo().maxSaturationPercent()).isEqualTo(70.0);

        final BlockBufferSaturationInfo saturationInfo3 = blockBufferService.latestBufferSaturationInfo();
        assertThat(saturationInfo3).isNotNull();
        assertThat(saturationInfo3.isAtActionStage()).isTrue();
        assertThat(saturationInfo3.maxSaturationPercent()).isEqualTo(70.0D);

        final AtomicReference<CompletableFuture<Boolean>> backPressureFutureRef3 =
                backpressureCompletableFutureRef(blockBufferService);
        assertThat(backPressureFutureRef3).doesNotHaveNullValue();
        assertThat(backPressureFutureRef3.get()).isCompletedWithValue(true);

        verify(blockStreamMetrics).recordLatestBlockAcked(2L);
        verify(blockStreamMetrics).recordBufferSaturation(70.0D);
        verify(blockStreamMetrics).recordUnackedBlocksSaturation(70.0D);
        verify(blockStreamMetrics).recordUnackedBytesSaturation(0.0D);
        verify(blockStreamMetrics).recordInProgressBlocksSaturation(0.0D);
        verify(blockStreamMetrics).recordBackPressureActionStage();
        verify(blockStreamMetrics).recordNumberOfBlocksPruned(0);
        verify(blockStreamMetrics).recordBufferOldestBlock(0L);
        verify(blockStreamMetrics).recordBufferNewestBlock(9L);
        verify(blockStreamMetrics).recordBufferedBlocks(10);
        verify(blockStreamMetrics).recordBufferedBlocksPendingAck(7);
        verify(blockStreamMetrics).recordBufferSizeInBytes(anyLong());
        verify(blockStreamMetrics).recordMinimumAcknowledgementsRequired(anyLong());
        verifyNoMoreInteractions(blockStreamMetrics);
        reset(blockStreamMetrics);

        // ACK remaining blocks
        assertThat(blockBufferService.acknowledgeBlock(10L, bn1StreamingEndpoint))
                .isEqualTo(2L);

        checkBufferHandle.invoke(blockBufferService);

        // the buffer status should match the previous check
        final BlockBufferSaturationInfo saturationInfo3b = blockBufferService.latestBufferSaturationInfo();
        assertThat(saturationInfo3b).isNotNull();
        assertThat(saturationInfo3b.maxSaturationPercent()).isEqualTo(saturationInfo3.maxSaturationPercent());
        assertThat(saturationInfo3b.isAtActionStage()).isEqualTo(saturationInfo3.isAtActionStage());
        reset(blockStreamMetrics);

        // add another ACK to advance the acknowledgement high watermark

        assertThat(blockBufferService.acknowledgeBlock(10L, bn2StreamingEndpoint))
                .isEqualTo(10L);

        checkBufferHandle.invoke(blockBufferService);

        final PruneResult pruneResult4 =
                lastPruningResultRef(blockBufferService).get();
        assertThat(pruneResult4).isNotNull();
        assertThat(pruneResult4.saturationInfo().isSaturated()).isFalse();
        assertThat(pruneResult4.saturationInfo().maxSaturationPercent()).isEqualTo(0.0);

        final BlockBufferSaturationInfo saturationInfo4 = blockBufferService.latestBufferSaturationInfo();
        assertThat(saturationInfo4).isNotNull();
        assertThat(saturationInfo4.isAtActionStage()).isFalse();
        assertThat(saturationInfo4.maxSaturationPercent()).isEqualTo(0.0D);

        final AtomicReference<CompletableFuture<Boolean>> backPressureFutureRef4 =
                backpressureCompletableFutureRef(blockBufferService);
        assertThat(backPressureFutureRef4).doesNotHaveNullValue();
        assertThat(backPressureFutureRef4.get()).isCompletedWithValue(true);

        verify(blockStreamMetrics).recordLatestBlockAcked(10L);
        verify(blockStreamMetrics).recordBufferSaturation(0.0D);
        verify(blockStreamMetrics).recordUnackedBlocksSaturation(0.0D);
        verify(blockStreamMetrics).recordUnackedBytesSaturation(0.0D);
        verify(blockStreamMetrics).recordInProgressBlocksSaturation(0.0D);
        verify(blockStreamMetrics).recordBackPressureDisabled();
        verify(blockStreamMetrics).recordNumberOfBlocksPruned(0);
        verify(blockStreamMetrics).recordBufferOldestBlock(0L);
        verify(blockStreamMetrics).recordBufferNewestBlock(9L);
        verify(blockStreamMetrics).recordBufferedBlocks(10);
        verify(blockStreamMetrics).recordBufferedBlocksPendingAck(0);
        verify(blockStreamMetrics).recordBufferSizeInBytes(anyLong());
        verify(blockStreamMetrics).recordMinimumAcknowledgementsRequired(anyLong());
        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testStartupLoadBufferFromDisk() throws Exception {
        final Configuration config = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", "GRPC")
                .withValue("blockStream.blockPeriod", Duration.ofSeconds(1))
                .withValue("blockStream.buffer.maxBlocks", 10)
                .withValue("blockStream.buffer.actionStageThreshold", 50.0)
                .withValue("blockStream.buffer.actionGracePeriod", Duration.ofSeconds(2))
                .withValue("blockStream.buffer.recoveryThreshold", 100.0)
                .withValue("blockStream.buffer.isBufferPersistenceEnabled", true)
                .withValue("blockStream.buffer.bufferDirectory", testDir)
                .getOrCreateConfig();
        when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(config, 1));

        final File blockDir = new File(testDirFile, Long.toString(Instant.now().toEpochMilli()));
        Files.createDirectories(blockDir.toPath());
        final List<BlockState> blocks = generateRandomBlocks(10);
        for (final BlockState block : blocks) {
            writeBlockToDisk(block, true, new File(blockDir, "block-" + block.blockNumber() + ".bin"));
        }

        blockBufferService = new BlockBufferService(configProvider, blockStreamMetrics, streamingObs);
        blockBufferService.start();

        final ConcurrentMap<Long, BlockState> buffer = blockBuffer(blockBufferService);
        assertThat(buffer).hasSize(10);

        for (final BlockState expectedBlock : blocks) {
            final BlockState actualBlock = buffer.get(expectedBlock.blockNumber());
            assertThat(actualBlock).isNotNull();
            assertThat(actualBlock.closedTimestamp()).isEqualTo(expectedBlock.closedTimestamp());
            assertThat(actualBlock.itemCount()).isEqualTo(expectedBlock.itemCount());

            for (int i = 0; i < expectedBlock.itemCount(); ++i) {
                assertThat(actualBlock.blockItem(i)).isEqualTo(expectedBlock.blockItem(i));
            }
        }
    }

    @Test
    void testStartWithCallerDecisionSchedulesTheWorkerWhateverTheCurrentConfigurationSays() {
        // The configuration in effect says streaming is off, but the caller knows the committed mode enables it
        final Configuration config = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", "FILE")
                .withValue("blockStream.buffer.isBufferPersistenceEnabled", false)
                .getOrCreateConfig();
        when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(config, 1));
        blockBufferService = new BlockBufferService(configProvider, blockStreamMetrics, streamingObs);

        blockBufferService.start(true);

        assertThat(isStarted(blockBufferService)).isTrue();
        final ScheduledExecutorService execSvc = (ScheduledExecutorService) execSvcHandle.get(blockBufferService);
        assertThat(execSvc).isNotNull();
        // The worker task is waiting for its first run
        assertThat(execSvc.shutdownNow()).hasSize(1);
    }

    @Test
    void testStartedServiceKeepsBufferingWhateverTheCurrentConfigurationSays() {
        // Started for a committed configuration that streams to block nodes
        blockBufferService = initBufferService(configProvider);
        final ConcurrentMap<Long, BlockState> buffer = blockBuffer(blockBufferService);
        blockBufferService.openBlock(TEST_BLOCK_NUMBER);

        // A transaction is now trying out a configuration that turns streaming off; it has not been committed, so
        // the service has not been shut down
        final Configuration tentativeConfig = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", "FILE")
                .withValue("blockStream.buffer.isBufferPersistenceEnabled", false)
                .getOrCreateConfig();
        when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(tentativeConfig, 2));

        // Items and block boundaries that arrive meanwhile are still buffered
        addItem(
                blockBufferService,
                TEST_BLOCK_NUMBER,
                BlockItem.newBuilder()
                        .blockHeader(BlockHeader.newBuilder()
                                .number(TEST_BLOCK_NUMBER)
                                .build())
                        .build());
        blockBufferService.closeBlock(TEST_BLOCK_NUMBER);
        blockBufferService.openBlock(TEST_BLOCK_NUMBER + 1);

        assertThat(buffer).containsOnlyKeys(TEST_BLOCK_NUMBER, TEST_BLOCK_NUMBER + 1);
        assertThat(buffer.get(TEST_BLOCK_NUMBER).itemCount()).isEqualTo(1);
        assertThat(buffer.get(TEST_BLOCK_NUMBER).isClosed()).isTrue();
        assertThat(blockBufferService.getLastBlockNumberProduced()).isEqualTo(TEST_BLOCK_NUMBER + 1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"FILE", "FILE_AND_GRPC"})
    void testAcknowledgementIsCountedAgainstTheHeldConfiguration(final String tentativeWriterMode) {
        // Two acknowledgements are required per block
        final Configuration committedConfig = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", "GRPC")
                .withValue("blockStream.buffer.isBufferPersistenceEnabled", false)
                .withValue("blockStream.buffer.minAcksRequiredPerBlock", 2)
                .getOrCreateConfig();
        when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(committedConfig, 1));
        blockBufferService = initBufferService(configProvider);
        blockBufferService.openBlock(TEST_BLOCK_NUMBER);
        blockBufferService.closeBlock(TEST_BLOCK_NUMBER);

        // A transaction is now trying out a configuration that lowers the requirement to one acknowledgement; it
        // has not been committed, and the committed configuration is held meanwhile
        blockBufferService.holdConfiguration(committedConfig);
        final Configuration tentativeConfig = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", tentativeWriterMode)
                .withValue("blockStream.buffer.isBufferPersistenceEnabled", false)
                .withValue("blockStream.buffer.minAcksRequiredPerBlock", 1)
                .getOrCreateConfig();
        lenient().when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(tentativeConfig, 2));

        // One acknowledgement is counted, but does not satisfy the committed requirement
        blockBufferService.acknowledgeBlock(TEST_BLOCK_NUMBER, bn1StreamingEndpoint);
        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(-1L);
        assertThat(blockBufferService.isAcked(TEST_BLOCK_NUMBER)).isFalse();

        // The update is rolled back and the configuration released; a second acknowledgement completes the two
        when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(committedConfig, 1));
        blockBufferService.releaseConfiguration();
        blockBufferService.acknowledgeBlock(TEST_BLOCK_NUMBER, bn2StreamingEndpoint);
        assertThat(blockBufferService.getHighestAckedBlockNumber()).isEqualTo(TEST_BLOCK_NUMBER);
    }

    @ParameterizedTest
    @ValueSource(strings = {"FILE", "FILE_AND_GRPC"})
    void testSaturatedBufferKeepsUnacknowledgedBlocksUnderTheHeldConfiguration(final String tentativeWriterMode)
            throws Throwable {
        // Block nodes are the only sink of the stream, so unacknowledged blocks must be kept even when over the limit
        final int maxBlocks = 2;
        final Configuration committedConfig = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", "GRPC")
                .withValue("blockStream.streamMode", "BLOCKS")
                .withValue("blockStream.buffer.maxBlocks", maxBlocks)
                .withValue("blockStream.buffer.isBufferPersistenceEnabled", false)
                .getOrCreateConfig();
        when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(committedConfig, 1));
        blockBufferService = initBufferService(configProvider);
        final ConcurrentMap<Long, BlockState> buffer = blockBuffer(blockBufferService);
        for (long blockNumber = 1; blockNumber <= 4; blockNumber++) {
            blockBufferService.openBlock(blockNumber);
            blockBufferService.closeBlock(blockNumber);
        }

        // A transaction is now trying out a configuration with a file writer, under which back pressure would be off
        // and unacknowledged blocks over the limit could be pruned; it has not been committed, and the committed
        // configuration is held meanwhile
        blockBufferService.holdConfiguration(committedConfig);
        final Configuration tentativeConfig = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", tentativeWriterMode)
                .withValue("blockStream.streamMode", "BLOCKS")
                .withValue("blockStream.buffer.maxBlocks", maxBlocks)
                .withValue("blockStream.buffer.isBufferPersistenceEnabled", false)
                .getOrCreateConfig();
        lenient().when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(tentativeConfig, 2));
        final PruneResult beforeCheck = lastPruningResultRef(blockBufferService).get();
        checkBufferHandle.invoke(blockBufferService);

        // The buffer was checked, under the held configuration, and kept every unacknowledged block
        assertThat(lastPruningResultRef(blockBufferService).get()).isNotSameAs(beforeCheck);
        assertThat(buffer).containsOnlyKeys(1L, 2L, 3L, 4L);
    }

    @Test
    void testHeldConfigurationIsTheFirstOneHeldUntilReleased() throws Throwable {
        final Configuration first = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", "GRPC")
                .withValue("blockStream.buffer.maxBytes", "100m")
                .getOrCreateConfig();
        final Configuration second = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", "GRPC")
                .withValue("blockStream.buffer.maxBytes", "250m")
                .getOrCreateConfig();
        when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(second, 2));
        blockBufferService = initBufferService(configProvider);

        blockBufferService.holdConfiguration(first);
        // A second update in the same transaction would hold what is by then a tentative configuration
        blockBufferService.holdConfiguration(second);
        assertThat(maxBufferedBytes(blockBufferService)).isEqualTo(BlockStreamingUtils.MB_TO_BYTES * 100L);

        blockBufferService.releaseConfiguration();
        assertThat(maxBufferedBytes(blockBufferService)).isEqualTo(BlockStreamingUtils.MB_TO_BYTES * 250L);
    }

    @Test
    void testReaderThatFoundNoHoldDoesNotUseAnUpdateAppliedBeforeItReadTheProvider() {
        final Configuration committed = bufferConfigurationWithMaxBytes("100m");
        final Configuration tentative = bufferConfigurationWithMaxBytes("250m");
        when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(committed, 1));
        blockBufferService = initBufferService(configProvider);
        // The reader has found no hold; before it reads the provider's configuration, a dispatch holds the committed
        // configuration and applies an update
        final AtomicBoolean dispatchRan = new AtomicBoolean();
        when(configProvider.getConfiguration()).thenAnswer(invocation -> {
            if (dispatchRan.compareAndSet(false, true)) {
                blockBufferService.holdConfiguration(committed);
            }
            return new VersionedConfigImpl(tentative, 2);
        });

        assertThat(blockBufferService.bufferConfig().maxBytes()).isEqualTo("100m");
        assertThat(dispatchRan).isTrue();
    }

    @Test
    void testReaderThatFoundNoHoldDoesNotUseAnUpdateRolledBackBeforeItReturned() {
        final Configuration committed = bufferConfigurationWithMaxBytes("100m");
        final Configuration tentative = bufferConfigurationWithMaxBytes("250m");
        final Configuration recovered = bufferConfigurationWithMaxBytes("100m");
        when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(committed, 1));
        blockBufferService = initBufferService(configProvider);
        // The reader has found no hold and reads the updated configuration; before it returns, the transaction rolls
        // back, the configuration is recovered and the hold is released, so no hold is there to correct the reader
        final AtomicBoolean transactionRan = new AtomicBoolean();
        when(configProvider.getConfiguration()).thenAnswer(invocation -> {
            if (transactionRan.compareAndSet(false, true)) {
                blockBufferService.holdConfiguration(committed);
                blockBufferService.releaseConfiguration();
                return new VersionedConfigImpl(tentative, 2);
            }
            return new VersionedConfigImpl(recovered, 3);
        });

        assertThat(blockBufferService.bufferConfig()).isSameAs(recovered.getConfigData(BlockBufferConfig.class));
        assertThat(transactionRan).isTrue();
    }

    private static Configuration bufferConfigurationWithMaxBytes(final String maxBytes) {
        return HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", "GRPC")
                .withValue("blockStream.buffer.maxBytes", maxBytes)
                .getOrCreateConfig();
    }

    @Test
    void testServiceThatIsNotStartedBuffersNothingWhateverTheCurrentConfigurationSays() {
        // The configuration in effect streams to block nodes, but no committed decision has started the service
        blockBufferService = new BlockBufferService(configProvider, blockStreamMetrics, streamingObs);

        blockBufferService.openBlock(TEST_BLOCK_NUMBER);
        addItem(
                blockBufferService,
                TEST_BLOCK_NUMBER,
                BlockItem.newBuilder()
                        .blockHeader(BlockHeader.newBuilder()
                                .number(TEST_BLOCK_NUMBER)
                                .build())
                        .build());
        blockBufferService.closeBlock(TEST_BLOCK_NUMBER);

        assertThat(blockBufferService.isStarted()).isFalse();
        assertThat(blockBuffer(blockBufferService)).isEmpty();
        verifyNoInteractions(blockStreamMetrics);
    }

    @Test
    void testStartWithCallerDecisionNotToStreamDoesNothing() {
        blockBufferService = new BlockBufferService(configProvider, blockStreamMetrics, streamingObs);

        blockBufferService.start(false);

        assertThat(isStarted(blockBufferService)).isFalse();
        assertThat(execSvcHandle.get(blockBufferService)).isNull();
    }

    @Test
    void testStartupRestoredBlocksAreEarliestAvailableBeforeFirstPrune() throws Exception {
        final Configuration config = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", "GRPC")
                .withValue("blockStream.blockPeriod", Duration.ofSeconds(1))
                .withValue("blockStream.buffer.workerInterval", Duration.ofMinutes(10))
                .withValue("blockStream.buffer.isBufferPersistenceEnabled", true)
                .withValue("blockStream.buffer.bufferDirectory", testDir)
                .getOrCreateConfig();
        when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(config, 1));

        final File blockDir = new File(testDirFile, Long.toString(Instant.now().toEpochMilli()));
        Files.createDirectories(blockDir.toPath());
        for (long blockNumber = 5; blockNumber <= 9; ++blockNumber) {
            final BlockState block = BlockTestUtils.generateRandomBlock(blockNumber);
            writeBlockToDisk(block, false, new File(blockDir, "block-" + blockNumber + ".bin"));
        }

        blockBufferService = new BlockBufferService(configProvider, blockStreamMetrics, streamingObs);
        blockBufferService.start();
        // the worker interval is long, so no prune runs before the assertion
        blockBufferService.openBlock(10L);

        assertThat(blockBuffer(blockBufferService)).containsOnlyKeys(5L, 6L, 7L, 8L, 9L, 10L);
        assertThat(blockBufferService.getEarliestAvailableBlockNumber()).isEqualTo(5L);
    }

    @Test
    void testStartupSkipsInvalidBlockOnDisk() throws Exception {
        final Configuration config = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", "GRPC")
                .withValue("blockStream.blockPeriod", Duration.ofSeconds(1))
                .withValue("blockStream.buffer.maxBlocks", 10)
                .withValue("blockStream.buffer.isBufferPersistenceEnabled", true)
                .withValue("blockStream.buffer.bufferDirectory", testDir)
                .getOrCreateConfig();
        when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(config, 1));

        final File blockDir = new File(testDirFile, Long.toString(Instant.now().toEpochMilli()));
        Files.createDirectories(blockDir.toPath());
        final List<BlockState> blocks = generateRandomBlocks(3);
        for (final BlockState block : blocks) {
            writeBlockToDisk(block, true, new File(blockDir, "block-" + block.blockNumber() + ".bin"));
        }

        // The file parses, but its second item starts with a varint that never terminates
        final BlockState invalidBlock = new BlockState(3L, 2_000L);
        invalidBlock.addItem(newBlockHeader(3L));
        invalidBlock.addSerializedItem(
                Bytes.wrap(new byte[] {(byte) 0x80}), BlockItem.ItemOneOfType.SIGNED_TRANSACTION);
        invalidBlock.closeBlock();
        writeBlockToDisk(invalidBlock, true, new File(blockDir, "block-3.bin"));

        blockBufferService = new BlockBufferService(configProvider, blockStreamMetrics, streamingObs);
        assertThatCode(blockBufferService::start).doesNotThrowAnyException();

        assertThat(blockBuffer(blockBufferService)).containsOnlyKeys(0L, 1L, 2L);
        // The worker is scheduled, so the service finished starting
        assertThat(execSvcHandle.get(blockBufferService)).isNotNull();
    }

    @Test
    void testStartupSkipsPersistDuringRestore() throws Exception {
        final Configuration config = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", "GRPC")
                .withValue("blockStream.blockPeriod", Duration.ofSeconds(1))
                .withValue("blockStream.buffer.maxBlocks", 10)
                .withValue("blockStream.buffer.isBufferPersistenceEnabled", true)
                .withValue("blockStream.buffer.bufferDirectory", testDir)
                .getOrCreateConfig();
        when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(config, 1));

        final File blockDir = new File(testDirFile, Long.toString(Instant.now().toEpochMilli()));
        Files.createDirectories(blockDir.toPath());
        for (final BlockState block : generateRandomBlocks(10)) {
            writeBlockToDisk(block, false, new File(blockDir, "block-" + block.blockNumber() + ".bin"));
        }
        final BlockBufferIO diskIO = new BlockBufferIO(testDir, 512);

        try (final MockedConstruction<BlockBufferIO> mockBufferIO = mockConstruction(
                BlockBufferIO.class,
                (bufferIO, ctx) -> when(bufferIO.read()).thenAnswer(_ -> {
                    final List<BufferedBlock> blocks = diskIO.read();
                    // a persist triggered by a saved state lands halfway through the restore
                    return new AbstractList<BufferedBlock>() {
                        @Override
                        public BufferedBlock get(final int index) {
                            if (index == blocks.size() / 2) {
                                blockBufferService.persistBuffer();
                            }
                            return blocks.get(index);
                        }

                        @Override
                        public int size() {
                            return blocks.size();
                        }
                    };
                }))) {
            blockBufferService = new BlockBufferService(configProvider, blockStreamMetrics, streamingObs);
            blockBufferService.start();

            // writing the half-restored buffer would replace the complete copy on disk
            verify(mockBufferIO.constructed().getFirst(), never()).write(anyList(), anyLong());
        }

        assertThat(blockBuffer(blockBufferService)).hasSize(10);
    }

    @Test
    void testStartupSchedulesWorkerWhenBufferRestoreFails() {
        final Configuration config = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", "GRPC")
                .withValue("blockStream.blockPeriod", Duration.ofSeconds(1))
                .withValue("blockStream.buffer.maxBlocks", 10)
                .withValue("blockStream.buffer.isBufferPersistenceEnabled", true)
                .withValue("blockStream.buffer.bufferDirectory", testDir)
                .getOrCreateConfig();
        when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(config, 1));

        // Reading the buffer directory fails with an unchecked exception, e.g. from the Files.list stream
        final UncheckedIOException readFailure = new UncheckedIOException(new IOException("listing failed"));
        try (final MockedConstruction<BlockBufferIO> mockBufferIO = mockConstruction(
                BlockBufferIO.class, (bufferIO, ctx) -> when(bufferIO.read()).thenThrow(readFailure))) {
            blockBufferService = new BlockBufferService(configProvider, blockStreamMetrics, streamingObs);
            assertThat(mockBufferIO.constructed()).hasSize(1);

            assertThatCode(blockBufferService::start).doesNotThrowAnyException();
        }

        assertThat(blockBuffer(blockBufferService)).isEmpty();
        // The worker is scheduled, so the service finished starting
        assertThat(execSvcHandle.get(blockBufferService)).isNotNull();
    }

    @Test
    void testStartupWithNoBlocksOnDisk() {
        final Configuration config = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", "GRPC")
                .withValue("blockStream.blockPeriod", Duration.ofSeconds(1))
                .withValue("blockStream.buffer.maxBlocks", 10)
                .withValue("blockStream.buffer.actionStageThreshold", 50.0)
                .withValue("blockStream.buffer.actionGracePeriod", Duration.ofSeconds(2))
                .withValue("blockStream.buffer.recoveryThreshold", 100.0)
                .withValue("blockStream.buffer.isBufferPersistenceEnabled", true)
                .withValue("blockStream.buffer.bufferDirectory", testDir)
                .getOrCreateConfig();
        when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(config, 1));

        blockBufferService = initBufferService(configProvider);

        final ConcurrentMap<Long, BlockState> buffer = blockBuffer(blockBufferService);
        assertThat(buffer).isEmpty();
    }

    @Test
    void testShutdown() throws Throwable {
        setupState(10, true);

        blockBufferService.shutdown();

        final ExecutorService execSvc = (ExecutorService) execSvcHandle.get(blockBufferService);
        assertThat(execSvc.isShutdown()).isTrue();

        final ConcurrentMap<Long, BlockState> buffer = blockBuffer(blockBufferService);
        assertThat(buffer).isEmpty();

        final AtomicReference<CompletableFuture<Boolean>> backPressureRef =
                backpressureCompletableFutureRef(blockBufferService);
        assertThat(backPressureRef).isNotNull();
        assertThat(backPressureRef.get()).isCompletedWithValue(true);

        // ensure opening a block doesn't do anything
        blockBufferService.openBlock(100L);

        assertThat(buffer).isEmpty();

        // calling shutdown again should not fail
        blockBufferService.shutdown();
    }

    @Test
    void testBufferRestart() throws Throwable {
        setupState(10, true);

        // shutdown the service
        blockBufferService.shutdown();

        final ExecutorService execSvc = (ExecutorService) execSvcHandle.get(blockBufferService);
        assertThat(execSvc.isShutdown()).isTrue();

        final ConcurrentMap<Long, BlockState> buffer = blockBuffer(blockBufferService);
        assertThat(buffer).isEmpty();

        final AtomicReference<CompletableFuture<Boolean>> backPressureRef =
                backpressureCompletableFutureRef(blockBufferService);
        assertThat(backPressureRef).isNotNull();
        assertThat(backPressureRef.get()).isCompletedWithValue(true);

        // restart it
        blockBufferService.start();

        blockBufferService.openBlock(25L);

        assertThat(buffer).hasSize(1);

        final ExecutorService execSvc2 = (ExecutorService) execSvcHandle.get(blockBufferService);
        assertThat(execSvc).isNotEqualTo(execSvc2); // a new executor service should have been initialized
        assertThat(execSvc2.isShutdown()).isFalse();
    }

    @Test
    void testPersistBuffer() throws Throwable {
        final Configuration config = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", "GRPC")
                .withValue("blockStream.streamMode", "BLOCKS")
                .withValue("blockStream.blockPeriod", Duration.ofSeconds(1))
                .withValue("blockStream.buffer.maxBlocks", 10)
                .withValue("blockStream.buffer.actionStageThreshold", 50.0)
                .withValue("blockStream.buffer.actionGracePeriod", Duration.ofSeconds(2))
                .withValue("blockStream.buffer.recoveryThreshold", 100.0)
                .withValue("blockStream.buffer.isBufferPersistenceEnabled", true)
                .withValue("blockStream.buffer.bufferDirectory", testDir)
                .getOrCreateConfig();
        when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(config, 1));

        Files.createDirectories(testDirFile.toPath());

        blockBufferService = initBufferService(configProvider);

        // Setup block 1
        final long BLOCK_1 = 1L;
        blockBufferService.openBlock(BLOCK_1);
        final List<BlockItem> block1Items = generateBlockItems(10, BLOCK_1, Set.of(1L));
        block1Items.forEach(item -> addItem(blockBufferService, BLOCK_1, item));
        blockBufferService.closeBlock(BLOCK_1);

        // Setup block 2
        final long BLOCK_2 = 2L;
        blockBufferService.openBlock(BLOCK_2);
        final List<BlockItem> block2Items = generateBlockItems(35, BLOCK_2, Set.of());
        block2Items.forEach(item -> addItem(blockBufferService, BLOCK_2, item));
        blockBufferService.closeBlock(BLOCK_2);

        // Setup block 3
        final long BLOCK_3 = 3L;
        blockBufferService.openBlock(BLOCK_3);
        final List<BlockItem> block3Items = generateBlockItems(38, BLOCK_3, Set.of(2L, 3L, 4L));
        block3Items.forEach(item -> addItem(blockBufferService, BLOCK_3, item));
        blockBufferService.closeBlock(BLOCK_3);

        // Setup block 4, don't close it
        final long BLOCK_4 = 4L;
        blockBufferService.openBlock(BLOCK_4);
        final List<BlockItem> block4Items = generateBlockItems(19, BLOCK_4, Set.of(5L, 6L));
        block4Items.forEach(item -> addItem(blockBufferService, BLOCK_4, item));

        // request the buffer be persisted
        blockBufferService.persistBuffer();

        // attempt to persist the buffer... this should work for only block 1, 2, and 3 since block 4 is not closed
        persistBufferHandle.invoke(blockBufferService);

        // verify blocks 1-3 on disk
        try (final Stream<Path> stream = Files.list(testDirFile.toPath())) {
            final List<Path> subDirs = stream.toList();
            assertThat(subDirs).hasSize(1);
            final Path subDir = subDirs.getFirst();

            try (final Stream<Path> subStream = Files.list(subDir)) {
                final List<Path> files = subStream.toList();
                assertThat(files).hasSize(3);
                final Set<String> expectedFileNames =
                        new HashSet<>(Set.of("block-1.bin", "block-2.bin", "block-3.bin"));
                final Set<String> actualFileNames =
                        files.stream().map(Path::toFile).map(File::getName).collect(Collectors.toSet());
                assertThat(actualFileNames).isEqualTo(expectedFileNames);
            }
        }

        // close block 4
        final BlockState block4 = blockBufferService.getBlockState(BLOCK_4);
        assertThat(block4).isNotNull();
        block4.closeBlock();

        // add another block with new rounds
        final long BLOCK_5 = 5L;
        blockBufferService.openBlock(BLOCK_5);
        final List<BlockItem> block5Items = generateBlockItems(12, BLOCK_5, Set.of(7L));
        block5Items.forEach(item -> addItem(blockBufferService, BLOCK_5, item));
        blockBufferService.closeBlock(BLOCK_5);

        // attempt to persist the buffer again, this time blocks 1-5 should be persisted since they are all closed
        persistBufferHandle.invoke(blockBufferService);
        try (final Stream<Path> stream = Files.list(testDirFile.toPath())) {
            final List<Path> subDirs = stream.toList();
            assertThat(subDirs).hasSize(1);
            final Path subDir = subDirs.getFirst();

            try (final Stream<Path> subStream = Files.list(subDir)) {
                final List<Path> files = subStream.toList();
                assertThat(files).hasSize(5);
                final Set<String> expectedFileNames = new HashSet<>(
                        Set.of("block-1.bin", "block-2.bin", "block-3.bin", "block-4.bin", "block-5.bin"));
                final Set<String> actualFileNames =
                        files.stream().map(Path::toFile).map(File::getName).collect(Collectors.toSet());
                assertThat(actualFileNames).isEqualTo(expectedFileNames);
            }
        }
    }

    @Test
    void testPersistBuffer_notEnabled() throws Throwable {
        final Configuration config = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", "GRPC")
                .withValue("blockStream.streamMode", "BLOCKS")
                .withValue("blockStream.blockPeriod", Duration.ofSeconds(1))
                .withValue("blockStream.buffer.isBufferPersistenceEnabled", false)
                .getOrCreateConfig();
        when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(config, 1));

        Files.createDirectories(testDirFile.toPath());

        blockBufferService = initBufferService(configProvider);

        // create a block
        final long BLOCK_1 = 1L;
        blockBufferService.openBlock(BLOCK_1);
        final List<BlockItem> block1Items = generateBlockItems(60, BLOCK_1, Set.of(10L, 11L));
        block1Items.forEach(item -> addItem(blockBufferService, BLOCK_1, item));
        blockBufferService.closeBlock(BLOCK_1);

        blockBufferService.persistBuffer();

        persistBufferHandle.invoke(blockBufferService);

        // verify nothing on disk
        try (final Stream<Path> stream = Files.list(testDirFile.toPath())) {
            assertThat(stream.count()).isZero();
        }
    }

    @Test
    void testPersistBuffer_notStarted() throws Throwable {
        final Configuration config = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", "GRPC")
                .withValue("blockStream.streamMode", "BLOCKS")
                .withValue("blockStream.blockPeriod", Duration.ofSeconds(1))
                .withValue("blockStream.buffer.isBufferPersistenceEnabled", true)
                .withValue("blockStream.buffer.bufferDirectory", testDir)
                .getOrCreateConfig();
        when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(config, 1));

        Files.createDirectories(testDirFile.toPath());

        // Create service but don't start it
        blockBufferService = new BlockBufferService(configProvider, blockStreamMetrics, streamingObs);
        // Note: not calling initBufferService which would set isStarted to true

        // Try to persist - should do nothing since not started
        blockBufferService.persistBuffer();
        persistBufferHandle.invoke(blockBufferService);

        // verify nothing on disk
        try (final Stream<Path> stream = Files.list(testDirFile.toPath())) {
            assertThat(stream.count()).isZero();
        }
    }

    @Test
    void testConcurrentPersistDoesNotLoseBlocks() throws Throwable {
        // Validates that concurrent persistBufferImpl() calls (periodic + freeze) don't lose blocks.
        // Without the persistLock, each call creates a separate directory and one's cleanupOldFiles
        // can delete the other's output, causing block data loss on restore.
        final Configuration config = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", "GRPC")
                .withValue("blockStream.streamMode", "BLOCKS")
                .withValue("blockStream.blockPeriod", Duration.ofSeconds(1))
                .withValue("blockStream.buffer.maxBlocks", 100)
                .withValue("blockStream.buffer.isBufferPersistenceEnabled", true)
                .withValue("blockStream.buffer.bufferDirectory", testDir)
                .getOrCreateConfig();
        when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(config, 1));

        Files.createDirectories(testDirFile.toPath());

        blockBufferService = initBufferService(configProvider);

        // Create 10 blocks
        for (long blockNum = 1; blockNum <= 10; blockNum++) {
            final long b = blockNum;
            blockBufferService.openBlock(b);
            final List<BlockItem> items = generateBlockItems(10, b, Set.of());
            items.forEach(item -> addItem(blockBufferService, b, item));
            blockBufferService.closeBlock(b);
        }

        // Run two concurrent persists (simulating periodic + freeze persist racing)
        final CountDownLatch startLatch = new CountDownLatch(1);
        final Thread t1 = new Thread(() -> {
            try {
                startLatch.await();
                persistBufferHandle.invoke(blockBufferService);
            } catch (Throwable e) {
                throw new RuntimeException(e);
            }
        });
        final Thread t2 = new Thread(() -> {
            try {
                startLatch.await();
                persistBufferHandle.invoke(blockBufferService);
            } catch (Throwable e) {
                throw new RuntimeException(e);
            }
        });

        t1.start();
        t2.start();
        startLatch.countDown();
        t1.join(10_000);
        t2.join(10_000);

        // Verify: exactly one directory with all 10 blocks
        try (final Stream<Path> stream = Files.list(testDirFile.toPath())) {
            final List<Path> subDirs = stream.toList();
            assertThat(subDirs).hasSize(1);
            final Path subDir = subDirs.getFirst();

            try (final Stream<Path> subStream = Files.list(subDir)) {
                final Set<String> actualFileNames =
                        subStream.map(Path::toFile).map(File::getName).collect(Collectors.toSet());
                final Set<String> expectedFileNames = new HashSet<>();
                for (long b = 1; b <= 10; b++) {
                    expectedFileNames.add("block-" + b + ".bin");
                }
                assertThat(actualFileNames).isEqualTo(expectedFileNames);
            }
        }
    }

    @Test
    void testAckedBlocksToRetain_aggressivePruneWhenAllAcked() throws Throwable {
        final Configuration config = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", "GRPC")
                .withValue("blockStream.streamMode", "BLOCKS")
                .withValue("blockStream.buffer.maxBlocks", 20)
                .withValue("blockStream.buffer.ackedBlocksToRetain", 3)
                .withValue("blockStream.buffer.isBufferPersistenceEnabled", false)
                .getOrCreateConfig();
        when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(config, 1));

        blockBufferService = initBufferService(configProvider);
        final ConcurrentMap<Long, BlockState> buffer = blockBuffer(blockBufferService);

        for (long b = 1L; b <= 10L; b++) {
            blockBufferService.openBlock(b);
            blockBufferService.closeBlock(b);
        }
        blockBufferService.acknowledgeBlock(10L, bn1StreamingEndpoint);

        checkBufferHandle.invoke(blockBufferService);

        // Threshold = 10 - 3 + 1 = 8; acked blocks strictly below 8 are pruned, leaving blocks 8..10,
        // i.e. exactly `ackedBlocksToRetain` of the most recent acked blocks.
        assertThat(buffer.keySet()).containsExactlyInAnyOrder(8L, 9L, 10L);

        final PruneResult result = lastPruningResultRef(blockBufferService).get();
        assertThat(result).isNotNull();
        // pruning acked blocks does not affect checkInfo().blocksPendingAck(), saturation stays at 0
        assertThat(result.checkInfo().blocksPendingAck()).isZero();
        assertThat(result.saturationInfo().maxSaturationPercent()).isZero();
        assertThat(result.saturationInfo().isSaturated()).isFalse();
        assertThat(result.pruneInfo().prunedBlockCount()).isEqualTo(7);

        verify(blockStreamMetrics, times(10)).recordLatestBlockOpened(anyLong());
        verify(blockStreamMetrics, times(10)).recordBlockOpened();
        verify(blockStreamMetrics, times(10)).recordBlockClosed();
        verify(blockStreamMetrics).recordLatestBlockAcked(10L);
        verify(blockStreamMetrics).recordBufferSaturation(0.0);
        verify(blockStreamMetrics).recordUnackedBlocksSaturation(0.0D);
        verify(blockStreamMetrics).recordUnackedBytesSaturation(0.0D);
        verify(blockStreamMetrics).recordInProgressBlocksSaturation(0.0D);
        verify(blockStreamMetrics).recordNumberOfBlocksPruned(7);
        verify(blockStreamMetrics).recordBufferOldestBlock(8L);
        verify(blockStreamMetrics).recordBufferNewestBlock(10L);
        verify(blockStreamMetrics).recordBackPressureDisabled();
        verify(blockStreamMetrics).recordBufferedBlocks(3);
        verify(blockStreamMetrics).recordBufferedBlocksPendingAck(0);
        verify(blockStreamMetrics).recordBufferSizeInBytes(anyLong());
        verify(blockStreamMetrics).recordMinimumAcknowledgementsRequired(anyLong());
        verifyBlockSizingMetrics();
        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testAckedBlocksToRetain_softLimitOverriddenByMaxBlocks() throws Throwable {
        // maxBlocks=5, minAcked=10. The soft floor wants to keep 10 acked blocks, but the buffer is
        // dominated by unacked blocks and over the hard ceiling. Acked blocks within the soft floor
        // must be evicted to make room.
        final Configuration config = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", "GRPC")
                .withValue("blockStream.streamMode", "BLOCKS")
                .withValue("blockStream.buffer.maxBlocks", 5)
                .withValue("blockStream.buffer.ackedBlocksToRetain", 10)
                .withValue("blockStream.buffer.isBufferPersistenceEnabled", false)
                .getOrCreateConfig();
        when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(config, 1));

        blockBufferService = initBufferService(configProvider);
        final ConcurrentMap<Long, BlockState> buffer = blockBuffer(blockBufferService);

        // produce 7 closed blocks and ack the first 3; total buffer size 7 > maxBlocks 5
        for (long b = 1L; b <= 7L; b++) {
            blockBufferService.openBlock(b);
            blockBufferService.closeBlock(b);
        }
        blockBufferService.acknowledgeBlock(3L, bn1StreamingEndpoint);

        checkBufferHandle.invoke(blockBufferService);

        // Threshold = 3 - 10 + 1 = -6; the soft floor is inert for positive block numbers, so only the
        // hard ceiling drives pruning. Blocks 1 and 2 are evicted to bring size back to maxBlocks=5
        // even though the soft floor (10) wanted to keep them. End state: [3, 4, 5, 6, 7].
        assertThat(buffer.keySet()).containsExactlyInAnyOrder(3L, 4L, 5L, 6L, 7L);
        final PruneResult result = lastPruningResultRef(blockBufferService).get();
        assertThat(result).isNotNull();
        assertThat(result.pruneInfo().prunedBlockCount()).isEqualTo(2);
        assertThat(result.checkInfo().blocksPendingAck()).isEqualTo(4);

        verify(blockStreamMetrics, times(7)).recordLatestBlockOpened(anyLong());
        verify(blockStreamMetrics, times(7)).recordBlockOpened();
        verify(blockStreamMetrics, times(7)).recordBlockClosed();
        verify(blockStreamMetrics).recordLatestBlockAcked(3L);
        verify(blockStreamMetrics).recordBufferSaturation(80.0);
        verify(blockStreamMetrics).recordUnackedBlocksSaturation(80.0D);
        verify(blockStreamMetrics).recordUnackedBytesSaturation(anyDouble());
        verify(blockStreamMetrics).recordInProgressBlocksSaturation(0.0D);
        verify(blockStreamMetrics).recordNumberOfBlocksPruned(2);
        verify(blockStreamMetrics).recordBufferOldestBlock(3L);
        verify(blockStreamMetrics).recordBufferNewestBlock(7L);
        verify(blockStreamMetrics).recordBackPressureActionStage();
        verify(blockStreamMetrics).recordBufferedBlocks(5);
        verify(blockStreamMetrics).recordBufferedBlocksPendingAck(4);
        verify(blockStreamMetrics).recordBufferSizeInBytes(anyLong());
        verify(blockStreamMetrics).recordMinimumAcknowledgementsRequired(anyLong());
        verifyBlockSizingMetrics();
        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testAckedBlocksToRetain_zeroRetainsNoAckedBlocks() throws Throwable {
        final Configuration config = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", "GRPC")
                .withValue("blockStream.streamMode", "BLOCKS")
                .withValue("blockStream.buffer.maxBlocks", 20)
                .withValue("blockStream.buffer.ackedBlocksToRetain", 0)
                .withValue("blockStream.buffer.isBufferPersistenceEnabled", false)
                .getOrCreateConfig();
        when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(config, 1));

        blockBufferService = initBufferService(configProvider);
        final ConcurrentMap<Long, BlockState> buffer = blockBuffer(blockBufferService);

        for (long b = 1L; b <= 5L; b++) {
            blockBufferService.openBlock(b);
            blockBufferService.closeBlock(b);
        }
        // ack blocks 1..4, leave 5 unacked
        blockBufferService.acknowledgeBlock(4L, bn1StreamingEndpoint);

        checkBufferHandle.invoke(blockBufferService);

        // Threshold = 4 - 0 + 1 = 5; all acked blocks (1..4) are strictly below 5 and pruned, leaving
        // zero acked blocks. Only the unacked block 5 remains.
        assertThat(buffer.keySet()).containsExactlyInAnyOrder(5L);
        final PruneResult result = lastPruningResultRef(blockBufferService).get();
        assertThat(result).isNotNull();
        assertThat(result.pruneInfo().prunedBlockCount()).isEqualTo(4);

        verify(blockStreamMetrics, times(5)).recordLatestBlockOpened(anyLong());
        verify(blockStreamMetrics, times(5)).recordBlockOpened();
        verify(blockStreamMetrics, times(5)).recordBlockClosed();
        verify(blockStreamMetrics).recordLatestBlockAcked(4L);
        verify(blockStreamMetrics).recordBufferSaturation(5.0);
        verify(blockStreamMetrics).recordUnackedBlocksSaturation(5.0D);
        verify(blockStreamMetrics).recordUnackedBytesSaturation(anyDouble());
        verify(blockStreamMetrics).recordInProgressBlocksSaturation(0.0D);
        verify(blockStreamMetrics).recordNumberOfBlocksPruned(4);
        verify(blockStreamMetrics).recordBufferOldestBlock(5L);
        verify(blockStreamMetrics).recordBufferNewestBlock(5L);
        verify(blockStreamMetrics).recordBackPressureDisabled();
        verify(blockStreamMetrics).recordBufferedBlocks(1);
        verify(blockStreamMetrics).recordBufferedBlocksPendingAck(1);
        verify(blockStreamMetrics).recordBufferSizeInBytes(anyLong());
        verify(blockStreamMetrics).recordMinimumAcknowledgementsRequired(anyLong());
        verifyBlockSizingMetrics();
        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testAckedBlocksToRetain_noPruningWhenNoAcksReceived() throws Throwable {
        // With no acks received yet, the soft-limit branch must be inert (and the threshold
        // subtraction must not underflow). Pruning should do nothing while the buffer is below the
        // hard ceiling.
        final Configuration config = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", "GRPC")
                .withValue("blockStream.streamMode", "BLOCKS")
                .withValue("blockStream.buffer.maxBlocks", 10)
                .withValue("blockStream.buffer.ackedBlocksToRetain", 3)
                .withValue("blockStream.buffer.isBufferPersistenceEnabled", false)
                .getOrCreateConfig();
        when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(config, 1));

        blockBufferService = initBufferService(configProvider);
        final ConcurrentMap<Long, BlockState> buffer = blockBuffer(blockBufferService);

        for (long b = 1L; b <= 4L; b++) {
            blockBufferService.openBlock(b);
            blockBufferService.closeBlock(b);
        }
        // intentionally never call acknowledgeBlock

        checkBufferHandle.invoke(blockBufferService);

        assertThat(buffer).hasSize(4);
        final PruneResult result = lastPruningResultRef(blockBufferService).get();
        assertThat(result).isNotNull();
        assertThat(result.pruneInfo().prunedBlockCount()).isZero();

        verify(blockStreamMetrics, times(4)).recordLatestBlockOpened(anyLong());
        verify(blockStreamMetrics, times(4)).recordBlockOpened();
        verify(blockStreamMetrics, times(4)).recordBlockClosed();
        verify(blockStreamMetrics).recordBufferSaturation(40.0);
        verify(blockStreamMetrics).recordUnackedBlocksSaturation(40.0D);
        verify(blockStreamMetrics).recordUnackedBytesSaturation(anyDouble());
        verify(blockStreamMetrics).recordInProgressBlocksSaturation(0.0D);
        verify(blockStreamMetrics).recordNumberOfBlocksPruned(0);
        verify(blockStreamMetrics).recordBufferOldestBlock(1L);
        verify(blockStreamMetrics).recordBufferNewestBlock(4L);
        verify(blockStreamMetrics).recordBackPressureDisabled();
        verify(blockStreamMetrics).recordBufferedBlocks(4);
        verify(blockStreamMetrics).recordBufferedBlocksPendingAck(4);
        verify(blockStreamMetrics).recordBufferSizeInBytes(anyLong());
        verify(blockStreamMetrics).recordMinimumAcknowledgementsRequired(anyLong());
        verifyBlockSizingMetrics();
        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testMaxBufferedBytes_invalidConfig() throws Throwable {
        final Configuration config = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", "GRPC")
                .withValue("blockStream.streamMode", "BLOCKS")
                .withValue("blockStream.buffer.isBufferPersistenceEnabled", false)
                .withValue("blockStream.buffer.maxBytes", "10GB")
                .getOrCreateConfig();
        when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(config, 1));

        blockBufferService = initBufferService(configProvider);

        final long actualMaxBytes = maxBufferedBytes(blockBufferService);
        final long expectedMaxBytes = BlockStreamingUtils.GB_TO_BYTES * 15L; // default is 15 GB

        assertThat(actualMaxBytes).isEqualTo(expectedMaxBytes);
    }

    @Test
    void testMaxBufferedBytes_cached() throws Throwable {
        final Configuration config = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", "GRPC")
                .withValue("blockStream.streamMode", "BLOCKS")
                .withValue("blockStream.buffer.isBufferPersistenceEnabled", false)
                .withValue("blockStream.buffer.maxBytes", "10M")
                .getOrCreateConfig();
        when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(config, 1));

        blockBufferService = initBufferService(configProvider);

        final long actualMaxBytes1 = maxBufferedBytes(blockBufferService);
        final long actualMaxBytes2 = maxBufferedBytes(blockBufferService);

        final long expectedMaxBytes = BlockStreamingUtils.MB_TO_BYTES * 10L; // 10 MB

        assertThat(actualMaxBytes1).isEqualTo(expectedMaxBytes);
        assertThat(actualMaxBytes2).isEqualTo(expectedMaxBytes);
    }

    @Test
    void testMaxBufferedBytes_emptyConfig() throws Throwable {
        final Configuration config = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", "GRPC")
                .withValue("blockStream.streamMode", "BLOCKS")
                .withValue("blockStream.buffer.isBufferPersistenceEnabled", false)
                .withValue("blockStream.buffer.maxBytes", "")
                .getOrCreateConfig();
        when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(config, 1));

        blockBufferService = initBufferService(configProvider);

        final long actualMaxBytes = maxBufferedBytes(blockBufferService);
        final long expectedMaxBytes = BlockStreamingUtils.GB_TO_BYTES * 15L; // default is 15 GB

        assertThat(actualMaxBytes).isEqualTo(expectedMaxBytes);
    }

    @Test
    void testMaxBufferedBytes_minSize() throws Throwable {
        final Configuration config = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", "GRPC")
                .withValue("blockStream.streamMode", "BLOCKS")
                .withValue("blockStream.buffer.isBufferPersistenceEnabled", false)
                .withValue("blockStream.buffer.maxBytes", "100k")
                .getOrCreateConfig();
        when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(config, 1));

        blockBufferService = initBufferService(configProvider);

        final long actualMaxBytes = maxBufferedBytes(blockBufferService);
        final long expectedMaxBytes = BlockStreamingUtils.MB_TO_BYTES * 10L; // default min is 10 MB

        assertThat(actualMaxBytes).isEqualTo(expectedMaxBytes);
    }

    @Test
    void testMaxBufferedBytes_updated() throws Throwable {
        final Configuration config1 = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", "GRPC")
                .withValue("blockStream.streamMode", "BLOCKS")
                .withValue("blockStream.buffer.isBufferPersistenceEnabled", false)
                .withValue("blockStream.buffer.maxBytes", "100m")
                .getOrCreateConfig();
        final Configuration config2 = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", "GRPC")
                .withValue("blockStream.streamMode", "BLOCKS")
                .withValue("blockStream.buffer.isBufferPersistenceEnabled", false)
                .withValue("blockStream.buffer.maxBytes", "250m")
                .getOrCreateConfig();
        /*
        Attention: This test may be flakey as changes are made it to the buffer service. This test depends on knowing
        the number of times the configuration is accessed, since we want to change the configuration at a certain time
        such that the first time the max bytes is parsed it resolved to 100 MB and then the subsequent call resolves to
        250 MB. If changes are made and this test fails, it is likely due to the configuration ordering. Update the
        lines below to add/remove return values.
         */
        when(configProvider.getConfiguration())
                .thenReturn(
                        new VersionedConfigImpl(config1, 1), // first config read should be 100 MB
                        new VersionedConfigImpl(config1, 1),
                        new VersionedConfigImpl(config1, 1),
                        new VersionedConfigImpl(config1, 1),
                        new VersionedConfigImpl(config2, 2) // second config read should be 250 MB
                        );

        blockBufferService = initBufferService(configProvider);

        final long actualMaxBytesPreUpdate = maxBufferedBytes(blockBufferService);
        final long expectedMaxBytesPreUpdate = BlockStreamingUtils.MB_TO_BYTES * 100L; // 100 MB

        assertThat(actualMaxBytesPreUpdate).isEqualTo(expectedMaxBytesPreUpdate);

        final long actualMaxBytesPostUpdate = maxBufferedBytes(blockBufferService);
        final long expectedMaxBytesPostUpdate = BlockStreamingUtils.MB_TO_BYTES * 250L; // 250 MB

        assertThat(actualMaxBytesPostUpdate).isEqualTo(expectedMaxBytesPostUpdate);
    }

    @Test
    void testCheckBuffer_maxBufferedBytes_allClosedBlocks_withBackPressureEnabled() throws Throwable {
        final Configuration config = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", "GRPC")
                .withValue("blockStream.streamMode", "BLOCKS") // enable back pressure
                .withValue("blockStream.buffer.isBufferPersistenceEnabled", false)
                .withValue("blockStream.buffer.maxBytes", "100M")
                .withValue("blockStream.buffer.maxBlocks", "100")
                .withValue("blockStream.buffer.ackedBlocksToRetain", "20")
                .getOrCreateConfig();
        when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(config, 1));

        blockBufferService = initBufferService(configProvider);

        // create 12 blocks that are 10 MB each, this should create a buffer that is 120 MB, 20 MB over the max 100 MB
        // don't acknowledge the blocks
        final long tenMB = BlockStreamingUtils.MB_TO_BYTES * 10L;
        for (int i = 0; i < 12; ++i) {
            blockBufferService.openBlock(i);
            final Bytes bytes = BlockItem.PROTOBUF.toBytes(newBlockTxItem((int) tenMB));
            blockBufferService.addItem(i, bytes, ItemOneOfType.SIGNED_TRANSACTION);
            blockBufferService.closeBlock(i);
        }

        checkBufferHandle.invoke(blockBufferService);

        final PruneResult pruneResultA =
                lastPruningResultRef(blockBufferService).get();

        assertThat(pruneResultA).isNotNull();
        assertThat(pruneResultA.config().maxBytes()).isEqualTo(BlockStreamingUtils.MB_TO_BYTES * 100L);
        assertThat(pruneResultA.checkInfo().blocksPendingAck()).isEqualTo(12);
        assertThat(pruneResultA.pruneInfo().prunedBlockCount()).isZero();
        assertThat(pruneResultA.pruneInfo().prunedByteCount()).isZero();
        assertThat(pruneResultA.liveBufferInfo().liveBlockCount()).isEqualTo(12);
        assertThat(pruneResultA.liveBufferInfo().liveByteCount()).isGreaterThanOrEqualTo(tenMB * 12L);
        assertThat(pruneResultA.saturationInfo().unackedBlocksSaturation().percentage())
                .isEqualTo(12.0D); // 12.0%
        assertThat(pruneResultA.saturationInfo().unackedBytesSaturation().percentage())
                .isEqualTo(120.0D); // 120.0%
        assertThat(pruneResultA.saturationInfo().maxSaturationPercent()).isEqualTo(120.0D); // 120.0%
        assertThat(pruneResultA.saturationInfo().isSaturated()).isTrue();

        final AtomicReference<CompletableFuture<Boolean>> backPressureFutureRef =
                backpressureCompletableFutureRef(blockBufferService);
        assertThat(backPressureFutureRef).doesNotHaveNullValue();
        assertThat(backPressureFutureRef.get()).isNotCompleted();

        // now acknowledge all the blocks... saturation should drop and back pressure should disengage
        blockBufferService.acknowledgeBlock(11L, bn1StreamingEndpoint);

        /*
        Given a transaction payload of 10 MB, the serialized size of a block is 10485765 bytes.
        This means the buffer has around 125829180 bytes total, with the max allowed being 104857600 bytes.
        In order to get under the max size, we will need to reclaim 3 blocks
         */
        checkBufferHandle.invoke(blockBufferService);

        final PruneResult pruneResultB =
                lastPruningResultRef(blockBufferService).get();

        assertThat(pruneResultB).isNotNull();
        assertThat(pruneResultB.config().maxBytes()).isEqualTo(BlockStreamingUtils.MB_TO_BYTES * 100L);
        assertThat(pruneResultB.checkInfo().blocksPendingAck()).isZero();
        assertThat(pruneResultB.pruneInfo().prunedBlockCount()).isEqualTo(3);
        assertThat(pruneResultB.pruneInfo().blocksPruned()).containsExactly(0L, 1L, 2L);
        // the total amount pruned will be a little over 30 MB (10 MB for each block's transaction data plus overhead)
        assertThat(pruneResultB.pruneInfo().prunedByteCount())
                .isGreaterThanOrEqualTo(BlockStreamingUtils.MB_TO_BYTES * 10L * 3L);
        assertThat(pruneResultB.liveBufferInfo().liveBlockCount()).isEqualTo(9);
        assertThat(pruneResultB.liveBufferInfo().liveByteCount()).isGreaterThanOrEqualTo(tenMB * 9L);
        assertThat(pruneResultB.saturationInfo().unackedBlocksSaturation().percentage())
                .isZero();
        assertThat(pruneResultB.saturationInfo().unackedBytesSaturation().percentage())
                .isZero();
        assertThat(pruneResultB.saturationInfo().maxSaturationPercent()).isZero();
        assertThat(pruneResultB.saturationInfo().isSaturated()).isFalse();

        assertThat(backPressureFutureRef).doesNotHaveNullValue();
        assertThat(backPressureFutureRef.get()).isCompleted();

        verify(blockStreamMetrics, times(12)).recordLatestBlockOpened(anyLong());
        verify(blockStreamMetrics, times(12)).recordBlockOpened();
        verify(blockStreamMetrics, times(12)).recordBlockClosed();
        verify(blockStreamMetrics, times(12)).recordBlockItemsPerBlock(1);
        verify(blockStreamMetrics, times(12)).recordBlockBytes(anyLong());
        verify(blockStreamMetrics, times(12)).recordBlockItemBytes(anyLong());
        verify(blockStreamMetrics).recordLatestBlockAcked(11L);
        verify(blockStreamMetrics).recordBufferSaturation(120.0D);
        verify(blockStreamMetrics).recordUnackedBlocksSaturation(12.0D);
        verify(blockStreamMetrics).recordUnackedBytesSaturation(120.0D);
        verify(blockStreamMetrics, times(2)).recordInProgressBlocksSaturation(0.0D);
        verify(blockStreamMetrics).recordBufferSaturation(0.0D);
        verify(blockStreamMetrics).recordUnackedBlocksSaturation(0.0D);
        verify(blockStreamMetrics).recordUnackedBytesSaturation(0.0D);
        verify(blockStreamMetrics).recordNumberOfBlocksPruned(0);
        verify(blockStreamMetrics).recordNumberOfBlocksPruned(3);
        verify(blockStreamMetrics).recordBufferOldestBlock(0L);
        verify(blockStreamMetrics).recordBufferOldestBlock(3L);
        verify(blockStreamMetrics, times(2)).recordBufferNewestBlock(11L);
        verify(blockStreamMetrics).recordBufferedBlocks(12);
        verify(blockStreamMetrics).recordBufferedBlocks(9);
        verify(blockStreamMetrics).recordBufferedBlocksPendingAck(12);
        verify(blockStreamMetrics).recordBufferedBlocksPendingAck(0);
        verify(blockStreamMetrics, times(2)).recordMinimumAcknowledgementsRequired(anyLong());
        verify(blockStreamMetrics)
                .recordBufferSizeInBytes(longThat(val -> val > BlockStreamingUtils.MB_TO_BYTES * 100L));
        verify(blockStreamMetrics)
                .recordBufferSizeInBytes(longThat(val -> val < BlockStreamingUtils.MB_TO_BYTES * 100L));
        verify(blockStreamMetrics).recordBackPressureActive();
        verify(blockStreamMetrics).recordBackPressureDisabled();
        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testCheckBuffer_maxBufferedBytes_allClosedBlocks_withBackPressureDisabled() throws Throwable {
        final Configuration config = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", "GRPC")
                .withValue("blockStream.streamMode", "BOTH") // disable back pressure
                .withValue("blockStream.buffer.isBufferPersistenceEnabled", false)
                .withValue("blockStream.buffer.maxBytes", "100M")
                .withValue("blockStream.buffer.maxBlocks", "100")
                .withValue("blockStream.buffer.ackedBlocksToRetain", "20")
                .getOrCreateConfig();
        when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(config, 1));

        blockBufferService = initBufferService(configProvider);

        // create 12 blocks that are 10 MB each, this should create a buffer that is 120 MB, 20 MB over the max 100 MB
        // don't acknowledge the blocks
        final long tenMB = BlockStreamingUtils.MB_TO_BYTES * 10L;
        for (int i = 0; i < 12; ++i) {
            blockBufferService.openBlock(i);
            final Bytes bytes = BlockItem.PROTOBUF.toBytes(newBlockTxItem((int) tenMB));
            blockBufferService.addItem(i, bytes, ItemOneOfType.SIGNED_TRANSACTION);
            blockBufferService.closeBlock(i);
        }

        checkBufferHandle.invoke(blockBufferService);

        final PruneResult pruneResult = lastPruningResultRef(blockBufferService).get();

        assertThat(pruneResult).isNotNull();
        assertThat(pruneResult.config().maxBytes()).isEqualTo(BlockStreamingUtils.MB_TO_BYTES * 100L);
        assertThat(pruneResult.checkInfo().blocksPendingAck()).isEqualTo(9);
        assertThat(pruneResult.pruneInfo().prunedBlockCount()).isEqualTo(3);
        assertThat(pruneResult.pruneInfo().blocksPruned()).containsExactly(0L, 1L, 2L);
        // the total amount pruned will be a little over 30 MB (10 MB for each block's transaction data plus overhead)
        assertThat(pruneResult.pruneInfo().prunedByteCount())
                .isGreaterThanOrEqualTo(BlockStreamingUtils.MB_TO_BYTES * 10L * 3L);
        assertThat(pruneResult.liveBufferInfo().liveBlockCount()).isEqualTo(9);
        assertThat(pruneResult.liveBufferInfo().liveByteCount()).isGreaterThanOrEqualTo(tenMB * 9L);
        // there are 9 unacked blocks out of a max of 100 blocks
        assertThat(pruneResult.saturationInfo().unackedBlocksSaturation().percentage())
                .isEqualTo(9.0D); // 9.0%
        // there are 9 unacked blocks, each around 10 MB, so a total of ~90 MB out of a max allowed of 100 MB
        // this should mean the bytes saturation is around 90%... use > 85% for verification since it may not be exact
        assertThat(pruneResult.saturationInfo().unackedBytesSaturation().percentage())
                .isGreaterThan(85.0D);
        assertThat(pruneResult.saturationInfo().maxSaturationPercent()).isGreaterThan(85.0D);
        assertThat(pruneResult.saturationInfo().isSaturated()).isFalse();
        assertThat(pruneResult.saturationInfo().isAtActionStage()).isTrue();

        final AtomicReference<CompletableFuture<Boolean>> backPressureFutureRef =
                backpressureCompletableFutureRef(blockBufferService);
        assertThat(backPressureFutureRef).hasNullValue();

        verify(blockStreamMetrics, times(12)).recordLatestBlockOpened(anyLong());
        verify(blockStreamMetrics, times(12)).recordBlockOpened();
        verify(blockStreamMetrics, times(12)).recordBlockClosed();
        verify(blockStreamMetrics, times(12)).recordBlockItemsPerBlock(1);
        verify(blockStreamMetrics, times(12)).recordBlockBytes(anyLong());
        verify(blockStreamMetrics, times(12)).recordBlockItemBytes(anyLong());
        verify(blockStreamMetrics).recordBufferSaturation(doubleThat(val -> val > 85.0D));
        verify(blockStreamMetrics).recordUnackedBlocksSaturation(9.0D);
        verify(blockStreamMetrics).recordUnackedBytesSaturation(doubleThat(val -> val > 85.0D));
        verify(blockStreamMetrics).recordInProgressBlocksSaturation(0.0D);
        verify(blockStreamMetrics).recordNumberOfBlocksPruned(3);
        verify(blockStreamMetrics).recordBufferOldestBlock(3L);
        verify(blockStreamMetrics).recordBufferNewestBlock(11L);
        verify(blockStreamMetrics).recordBufferedBlocks(9);
        verify(blockStreamMetrics).recordBufferedBlocksPendingAck(9);
        verify(blockStreamMetrics)
                .recordBufferSizeInBytes(longThat(val -> val < BlockStreamingUtils.MB_TO_BYTES * 100L));
        verify(blockStreamMetrics).recordBackPressureActionStage();
        verify(blockStreamMetrics).recordMinimumAcknowledgementsRequired(anyLong());
        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testCheckBuffer_maxBufferedBytes_inProgressBlockExceedsLimit() throws Throwable {
        final Configuration config = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", "GRPC")
                .withValue("blockStream.streamMode", "BOTH") // disable back pressure... easier test
                .withValue("blockStream.buffer.isBufferPersistenceEnabled", false)
                .withValue("blockStream.buffer.maxBytes", "100M")
                .withValue("blockStream.buffer.maxBlocks", "100")
                .withValue("blockStream.buffer.ackedBlocksToRetain", "20")
                .getOrCreateConfig();
        when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(config, 1));

        blockBufferService = initBufferService(configProvider);

        // create 5 blocks that are 10 MB each, this should create a buffer that is ~50 MB, under the max allowed
        // don't acknowledge the blocks
        final long tenMB = BlockStreamingUtils.MB_TO_BYTES * 10L;
        for (int i = 0; i < 5; ++i) {
            blockBufferService.openBlock(i);
            final Bytes bytes = BlockItem.PROTOBUF.toBytes(newBlockTxItem((int) tenMB));
            blockBufferService.addItem(i, bytes, ItemOneOfType.SIGNED_TRANSACTION);
            blockBufferService.closeBlock(i);
        }

        // create another block that has a 70 MB payload that will push the buffer over the limit
        // don't close or acknowledge the block to ensure that it is marked "in progress"
        {
            blockBufferService.openBlock(5);
            final Bytes bytes = BlockItem.PROTOBUF.toBytes(newBlockTxItem((int) (tenMB * 7)));
            blockBufferService.addItem(5, bytes, ItemOneOfType.SIGNED_TRANSACTION);
        }

        checkBufferHandle.invoke(blockBufferService);

        final PruneResult pruneResult = lastPruningResultRef(blockBufferService).get();

        assertThat(pruneResult).isNotNull();
        assertThat(pruneResult.config().maxBytes()).isEqualTo(BlockStreamingUtils.MB_TO_BYTES * 100L);
        // pending blocks should be 5 since we don't count the in progress block as pending acknowledgment
        assertThat(pruneResult.checkInfo().blocksPendingAck()).isEqualTo(2);
        assertThat(pruneResult.pruneInfo().prunedBlockCount()).isEqualTo(3);
        assertThat(pruneResult.pruneInfo().blocksPruned()).containsExactly(0L, 1L, 2L);
        // the total amount pruned will be a little over 30 MB (10 MB for each block's transaction data plus overhead)
        assertThat(pruneResult.pruneInfo().prunedByteCount())
                .isGreaterThanOrEqualTo(BlockStreamingUtils.MB_TO_BYTES * 10L * 3L);
        assertThat(pruneResult.liveBufferInfo().liveBlockCount()).isEqualTo(3);
        assertThat(pruneResult.liveBufferInfo().liveByteCount()).isGreaterThanOrEqualTo((tenMB * 2L) + (tenMB * 7L));
        // there are 2 unacked blocks out of a max of 100 blocks
        assertThat(pruneResult.saturationInfo().unackedBlocksSaturation().percentage())
                .isEqualTo(2.0D); // 2.0%
        // there are 2 unacked blocks, each around 10 MB, so a total of ~20 MB out of a max allowed of 100 MB
        // this should mean the bytes saturation is around 20%... use > 15% for verification since it may not be exact
        assertThat(pruneResult.saturationInfo().unackedBytesSaturation().percentage())
                .isGreaterThan(15.0D)
                .isLessThan(25.0D);
        assertThat(pruneResult.saturationInfo().maxSaturationPercent())
                .isGreaterThan(15.0D)
                .isLessThan(25.0D);
        assertThat(pruneResult.saturationInfo().isSaturated()).isFalse();
        assertThat(pruneResult.saturationInfo().isAtActionStage()).isFalse();

        final AtomicReference<CompletableFuture<Boolean>> backPressureFutureRef =
                backpressureCompletableFutureRef(blockBufferService);
        assertThat(backPressureFutureRef).hasNullValue();

        verify(blockStreamMetrics).recordMinimumAcknowledgementsRequired(anyLong());
        verify(blockStreamMetrics, times(6)).recordLatestBlockOpened(anyLong());
        verify(blockStreamMetrics, times(6)).recordBlockOpened();
        verify(blockStreamMetrics, times(5)).recordBlockClosed();
        verify(blockStreamMetrics, times(5)).recordBlockItemsPerBlock(1);
        verify(blockStreamMetrics, times(5)).recordBlockBytes(anyLong());
        verify(blockStreamMetrics, times(6)).recordBlockItemBytes(anyLong());
        verify(blockStreamMetrics).recordBufferSaturation(doubleThat(val -> val > 15.0D && val < 25.0D));
        verify(blockStreamMetrics).recordUnackedBlocksSaturation(2.0D);
        verify(blockStreamMetrics).recordUnackedBytesSaturation(doubleThat(val -> val > 15.0D && val < 25.0D));
        verify(blockStreamMetrics).recordInProgressBlocksSaturation(0.0D);
        verify(blockStreamMetrics).recordNumberOfBlocksPruned(3);
        verify(blockStreamMetrics).recordBufferOldestBlock(3L);
        verify(blockStreamMetrics).recordBufferNewestBlock(5L);
        verify(blockStreamMetrics).recordBufferedBlocks(3);
        verify(blockStreamMetrics).recordBufferedBlocksPendingAck(2);
        verify(blockStreamMetrics)
                .recordBufferSizeInBytes(longThat(val -> val < BlockStreamingUtils.MB_TO_BYTES * 100L));
        verify(blockStreamMetrics).recordBackPressureDisabled();
        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testCheckBuffer_maxBufferedBytes_inProgressBlockExceedsLimit_singleBlock() throws Throwable {
        final Configuration config = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", "GRPC")
                .withValue("blockStream.streamMode", "BLOCKS")
                .withValue("blockStream.buffer.isBufferPersistenceEnabled", false)
                .withValue("blockStream.buffer.maxBytes", "100M")
                .withValue("blockStream.buffer.maxBlocks", "100")
                .withValue("blockStream.buffer.ackedBlocksToRetain", "20")
                .withValue("blockStream.buffer.maxInProgressBlocks", "5")
                .getOrCreateConfig();
        when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(config, 1));

        blockBufferService = initBufferService(configProvider);

        // open a block (the only block to be buffered) that exceeds the max bytes
        // this should cause the pruner to attempt to clear blocks, but since no blocks are available to prune
        // the buffer remains saturated until the block is acked and can be pruned

        final long tenMB = BlockStreamingUtils.MB_TO_BYTES * 10L;
        blockBufferService.openBlock(0);

        // create 15 block items at 10 MB each... this should create a block that is ~150 MB
        for (int i = 0; i < 15; ++i) {
            final Bytes bytes = BlockItem.PROTOBUF.toBytes(newBlockTxItem((int) tenMB));
            blockBufferService.addItem(0, bytes, ItemOneOfType.SIGNED_TRANSACTION);
        }

        checkBufferHandle.invoke(blockBufferService);

        final PruneResult pruneResultA =
                lastPruningResultRef(blockBufferService).get();

        assertThat(pruneResultA).isNotNull();
        assertThat(pruneResultA.config().maxBytes()).isEqualTo(BlockStreamingUtils.MB_TO_BYTES * 100L);
        // the block isn't closed and thus isn't yet considered pending an acknowledgement
        assertThat(pruneResultA.checkInfo().blocksPendingAck()).isZero();
        assertThat(pruneResultA.checkInfo().blocksInProgress()).isZero();
        assertThat(pruneResultA.pruneInfo().prunedBlockCount()).isZero();
        assertThat(pruneResultA.pruneInfo().blocksPruned()).isEmpty();
        assertThat(pruneResultA.pruneInfo().prunedByteCount()).isZero();
        assertThat(pruneResultA.liveBufferInfo().liveBlockCount()).isOne();
        assertThat(pruneResultA.liveBufferInfo().liveByteCount()).isGreaterThanOrEqualTo(tenMB * 15L);
        assertThat(pruneResultA.saturationInfo().unackedBlocksSaturation().percentage())
                .isZero();
        assertThat(pruneResultA.saturationInfo().unackedBytesSaturation().percentage())
                .isZero();
        assertThat(pruneResultA.saturationInfo().inProgressBlocksSaturation().percentage())
                .isZero();
        assertThat(pruneResultA.saturationInfo().maxSaturationPercent()).isZero();
        assertThat(pruneResultA.saturationInfo().isAtActionStage()).isFalse();
        assertThat(pruneResultA.saturationInfo().isSaturated()).isFalse();

        final AtomicReference<CompletableFuture<Boolean>> backPressureFutureRef =
                backpressureCompletableFutureRef(blockBufferService);
        assertThat(backPressureFutureRef).hasNullValue();

        // now close the block and check the buffer again... back pressure should now engage since the block is too big
        blockBufferService.closeBlock(0);

        checkBufferHandle.invoke(blockBufferService);

        final PruneResult pruneResultB =
                lastPruningResultRef(blockBufferService).get();

        assertThat(pruneResultB).isNotNull();
        assertThat(pruneResultB.config().maxBytes()).isEqualTo(BlockStreamingUtils.MB_TO_BYTES * 100L);
        assertThat(pruneResultB.checkInfo().blocksPendingAck()).isOne();
        assertThat(pruneResultB.checkInfo().blocksInProgress()).isZero();
        assertThat(pruneResultB.pruneInfo().prunedBlockCount()).isZero();
        assertThat(pruneResultB.pruneInfo().blocksPruned()).isEmpty();
        assertThat(pruneResultB.pruneInfo().prunedByteCount()).isZero();
        assertThat(pruneResultB.liveBufferInfo().liveBlockCount()).isOne();
        assertThat(pruneResultB.liveBufferInfo().liveByteCount()).isGreaterThanOrEqualTo(tenMB * 15L);
        // there is just one block, and given a max block size of 100, we are now at 1% block count saturation
        assertThat(pruneResultB.saturationInfo().unackedBlocksSaturation().percentage())
                .isEqualTo(1.0D);
        // we are now around 150 MB out of the max 100 MB... so there should now be around 150% bytes saturation
        assertThat(pruneResultB.saturationInfo().unackedBytesSaturation().percentage())
                .isGreaterThanOrEqualTo(150.0D);
        assertThat(pruneResultB.saturationInfo().maxSaturationPercent()).isGreaterThanOrEqualTo(150.0D);
        assertThat(pruneResultB.saturationInfo().inProgressBlocksSaturation().percentage())
                .isZero();
        assertThat(pruneResultB.saturationInfo().isAtActionStage()).isTrue();
        assertThat(pruneResultB.saturationInfo().isSaturated()).isTrue();
        assertThat(backPressureFutureRef).doesNotHaveNullValue();
        assertThat(backPressureFutureRef.get()).isNotCompleted();

        // acknowledge the block and check the buffer again
        // now the block should be pruned immediately
        blockBufferService.acknowledgeBlock(0L, bn1StreamingEndpoint);
        checkBufferHandle.invoke(blockBufferService);

        final PruneResult pruneResultC =
                lastPruningResultRef(blockBufferService).get();

        assertThat(pruneResultC).isNotNull();
        assertThat(pruneResultC.config().maxBytes()).isEqualTo(BlockStreamingUtils.MB_TO_BYTES * 100L);
        assertThat(pruneResultC.checkInfo().blocksPendingAck()).isZero();
        assertThat(pruneResultC.pruneInfo().prunedBlockCount()).isOne();
        assertThat(pruneResultC.pruneInfo().blocksPruned()).containsExactly(0L);
        assertThat(pruneResultC.pruneInfo().prunedByteCount()).isGreaterThanOrEqualTo(tenMB * 15L);
        assertThat(pruneResultC.liveBufferInfo().liveBlockCount()).isZero();
        assertThat(pruneResultC.liveBufferInfo().liveByteCount()).isZero();
        assertThat(pruneResultC.saturationInfo().unackedBlocksSaturation().percentage())
                .isZero();
        assertThat(pruneResultC.saturationInfo().unackedBytesSaturation().percentage())
                .isZero();
        assertThat(pruneResultC.saturationInfo().inProgressBlocksSaturation().percentage())
                .isZero();
        assertThat(pruneResultC.saturationInfo().maxSaturationPercent()).isZero();
        assertThat(pruneResultC.saturationInfo().isAtActionStage()).isFalse();
        assertThat(pruneResultC.saturationInfo().isSaturated()).isFalse();
        assertThat(backPressureFutureRef).doesNotHaveNullValue();
        assertThat(backPressureFutureRef.get()).isCompleted();

        verify(blockStreamMetrics).recordLatestBlockOpened(anyLong());
        verify(blockStreamMetrics).recordBlockOpened();
        verify(blockStreamMetrics).recordBlockClosed();
        verify(blockStreamMetrics).recordBlockItemsPerBlock(15);
        verify(blockStreamMetrics).recordBlockBytes(longThat(val -> val >= tenMB));
        verify(blockStreamMetrics, times(15)).recordBlockItemBytes(anyLong());
        verify(blockStreamMetrics, times(2)).recordBufferSaturation(0.0D);
        verify(blockStreamMetrics, times(2)).recordUnackedBlocksSaturation(0.0D);
        verify(blockStreamMetrics, times(2)).recordUnackedBytesSaturation(0.0D);
        verify(blockStreamMetrics, times(3)).recordInProgressBlocksSaturation(0.0D);
        verify(blockStreamMetrics).recordBufferSaturation(150.0D);
        verify(blockStreamMetrics).recordUnackedBlocksSaturation(1.0D);
        verify(blockStreamMetrics).recordUnackedBytesSaturation(doubleThat(val -> val >= 150.0D));
        verify(blockStreamMetrics, times(2)).recordNumberOfBlocksPruned(0);
        verify(blockStreamMetrics).recordNumberOfBlocksPruned(1);
        verify(blockStreamMetrics, times(2)).recordBufferOldestBlock(0L);
        verify(blockStreamMetrics, times(2)).recordBufferNewestBlock(0L);
        verify(blockStreamMetrics).recordBufferOldestBlock(-1L);
        verify(blockStreamMetrics).recordBufferNewestBlock(-1L);
        verify(blockStreamMetrics, times(2)).recordBufferedBlocks(1);
        verify(blockStreamMetrics).recordBufferedBlocks(0);
        verify(blockStreamMetrics).recordBufferedBlocksPendingAck(1);
        verify(blockStreamMetrics, times(2)).recordBufferedBlocksPendingAck(0);
        verify(blockStreamMetrics, times(2)).recordBufferSizeInBytes(longThat(val -> val >= tenMB * 15L));
        verify(blockStreamMetrics).recordBufferSizeInBytes(0);
        verify(blockStreamMetrics).recordBackPressureActive();
        verify(blockStreamMetrics, times(2)).recordBackPressureDisabled();
        verify(blockStreamMetrics).recordLatestBlockAcked(0L);
        verify(blockStreamMetrics, times(3)).recordMinimumAcknowledgementsRequired(anyLong());
        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testCheckBuffer_tooManyInProgressBlocks_backPressureDisabled() throws Throwable {
        final Configuration config = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", "GRPC")
                .withValue("blockStream.streamMode", "BOTH") // disable back pressure
                .withValue("blockStream.buffer.isBufferPersistenceEnabled", false)
                .withValue("blockStream.buffer.maxBytes", "100M")
                .withValue("blockStream.buffer.maxBlocks", "50")
                .withValue("blockStream.buffer.ackedBlocksToRetain", "20")
                .withValue("blockStream.buffer.maxInProgressBlocks", "5")
                .getOrCreateConfig();
        when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(config, 1));

        blockBufferService = initBufferService(configProvider);

        // create more than the max allowed in-progress blocks, but don't close them
        for (int i = 0; i < 10; ++i) {
            blockBufferService.openBlock(i);
            blockBufferService.addItem(i, BlockItem.PROTOBUF.toBytes(newBlockHeader(i)), ItemOneOfType.BLOCK_HEADER);
            blockBufferService.addItem(
                    i, BlockItem.PROTOBUF.toBytes(newBlockTxItem(25_000)), ItemOneOfType.SIGNED_TRANSACTION);
        }

        checkBufferHandle.invoke(blockBufferService);

        final PruneResult pruneResultA =
                lastPruningResultRef(blockBufferService).get();

        assertThat(pruneResultA).isNotNull();
        assertThat(pruneResultA.config().maxBytes()).isEqualTo(BlockStreamingUtils.MB_TO_BYTES * 100L);
        assertThat(pruneResultA.checkInfo().blocksPendingAck()).isEqualTo(9);
        assertThat(pruneResultA.checkInfo().blocksInProgress()).isEqualTo(9);
        assertThat(pruneResultA.pruneInfo().prunedBlockCount()).isZero();
        assertThat(pruneResultA.pruneInfo().blocksPruned()).isEmpty();
        assertThat(pruneResultA.pruneInfo().prunedByteCount()).isZero();
        assertThat(pruneResultA.liveBufferInfo().liveBlockCount()).isEqualTo(10);
        assertThat(pruneResultA.liveBufferInfo().liveByteCount()).isGreaterThanOrEqualTo(25_000 * 10);
        assertThat(pruneResultA.saturationInfo().unackedBlocksSaturation().percentage())
                .isEqualTo(18.0D);
        assertThat(pruneResultA.saturationInfo().unackedBytesSaturation().percentage())
                .isLessThan(5.00D);
        assertThat(pruneResultA.saturationInfo().inProgressBlocksSaturation().percentage())
                .isEqualTo(180.0D);
        assertThat(pruneResultA.saturationInfo().maxSaturationPercent()).isEqualTo(180.0D);
        assertThat(pruneResultA.saturationInfo().isAtActionStage()).isTrue();
        assertThat(pruneResultA.saturationInfo().isSaturated()).isTrue();

        // technically the buffer is saturated, but since back pressure is disabled, it is not active
        final AtomicReference<CompletableFuture<Boolean>> backPressureFutureRef1 =
                backpressureCompletableFutureRef(blockBufferService);
        assertThat(backPressureFutureRef1).hasNullValue();

        // now add more blocks such that we exceed the max blocks allowed, still not closing any block
        // some blocks should be pruned, but otherwise back pressure does not engage

        for (int i = 10; i < 60; ++i) {
            blockBufferService.openBlock(i);
            blockBufferService.addItem(i, BlockItem.PROTOBUF.toBytes(newBlockHeader(i)), ItemOneOfType.BLOCK_HEADER);
            blockBufferService.addItem(
                    i, BlockItem.PROTOBUF.toBytes(newBlockTxItem(25_000)), ItemOneOfType.SIGNED_TRANSACTION);
        }

        checkBufferHandle.invoke(blockBufferService);

        final PruneResult pruneResultB =
                lastPruningResultRef(blockBufferService).get();
        final Set<Long> expectedPrunedBlocks = LongStream.range(0, 10).boxed().collect(Collectors.toSet());

        assertThat(pruneResultB).isNotNull();
        assertThat(pruneResultB.config().maxBytes()).isEqualTo(BlockStreamingUtils.MB_TO_BYTES * 100L);
        assertThat(pruneResultB.checkInfo().blocksPendingAck()).isEqualTo(49);
        assertThat(pruneResultB.checkInfo().blocksInProgress()).isEqualTo(49);
        assertThat(pruneResultB.pruneInfo().prunedBlockCount()).isEqualTo(10);
        assertThat(pruneResultB.pruneInfo().blocksPruned()).containsAll(expectedPrunedBlocks);
        assertThat(pruneResultB.pruneInfo().prunedByteCount()).isGreaterThanOrEqualTo(25_000 * 10);
        assertThat(pruneResultB.liveBufferInfo().liveBlockCount()).isEqualTo(50);
        assertThat(pruneResultB.liveBufferInfo().liveByteCount()).isGreaterThanOrEqualTo(25_000 * 50);
        assertThat(pruneResultB.saturationInfo().unackedBlocksSaturation().percentage())
                .isEqualTo(98.0D);
        assertThat(pruneResultB.saturationInfo().unackedBytesSaturation().percentage())
                .isLessThan(5.00D);
        assertThat(pruneResultB.saturationInfo().inProgressBlocksSaturation().percentage())
                .isEqualTo(980.0D);
        assertThat(pruneResultB.saturationInfo().maxSaturationPercent()).isEqualTo(980.0D);
        assertThat(pruneResultB.saturationInfo().isAtActionStage()).isTrue();
        assertThat(pruneResultB.saturationInfo().isSaturated()).isTrue();

        final AtomicReference<CompletableFuture<Boolean>> backPressureFutureRef2 =
                backpressureCompletableFutureRef(blockBufferService);
        assertThat(backPressureFutureRef2).hasNullValue();

        verify(blockStreamMetrics, times(60)).recordLatestBlockOpened(anyLong());
        verify(blockStreamMetrics, times(60)).recordBlockOpened();
        verify(blockStreamMetrics, times(120)).recordBlockItemBytes(anyLong());
        verify(blockStreamMetrics).recordBufferSaturation(180.0D);
        verify(blockStreamMetrics).recordUnackedBlocksSaturation(18.0D);
        verify(blockStreamMetrics, times(2)).recordUnackedBytesSaturation(doubleThat(val -> val > 0.0D && val < 5.0D));
        verify(blockStreamMetrics).recordInProgressBlocksSaturation(180.0D);
        verify(blockStreamMetrics).recordBufferSaturation(980.0D);
        verify(blockStreamMetrics).recordUnackedBlocksSaturation(98.0D);
        verify(blockStreamMetrics).recordInProgressBlocksSaturation(980.0D);
        verify(blockStreamMetrics).recordNumberOfBlocksPruned(10);
        verify(blockStreamMetrics).recordBufferOldestBlock(0L);
        verify(blockStreamMetrics).recordBufferOldestBlock(10L);
        verify(blockStreamMetrics).recordBufferNewestBlock(9L);
        verify(blockStreamMetrics).recordBufferNewestBlock(59L);
        verify(blockStreamMetrics).recordBufferedBlocks(10);
        verify(blockStreamMetrics).recordBufferedBlocks(50);
        verify(blockStreamMetrics).recordBufferedBlocksPendingAck(9);
        verify(blockStreamMetrics).recordBufferedBlocksPendingAck(49);
        verify(blockStreamMetrics, times(2)).recordBufferSizeInBytes(anyLong());
        verify(blockStreamMetrics).recordNumberOfBlocksPruned(10);
        verify(blockStreamMetrics).recordNumberOfBlocksPruned(0);
        verify(blockStreamMetrics, times(2)).recordMinimumAcknowledgementsRequired(anyLong());
        verifyNoMoreInteractions(blockStreamMetrics);
    }

    @Test
    void testCheckBuffer_tooManyInProgressBlocks_backPressureEnabled() throws Throwable {
        final Configuration config = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", "GRPC")
                .withValue("blockStream.streamMode", "BLOCKS") // enable back pressure
                .withValue("blockStream.buffer.isBufferPersistenceEnabled", false)
                .withValue("blockStream.buffer.maxBytes", "100M")
                .withValue("blockStream.buffer.maxBlocks", "50")
                .withValue("blockStream.buffer.ackedBlocksToRetain", "20")
                .withValue("blockStream.buffer.maxInProgressBlocks", "5")
                .getOrCreateConfig();
        when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(config, 1));

        blockBufferService = initBufferService(configProvider);

        // create 4 blocks, but don't close them
        for (int i = 0; i < 5; ++i) {
            blockBufferService.openBlock(i);
            blockBufferService.addItem(i, BlockItem.PROTOBUF.toBytes(newBlockHeader(i)), ItemOneOfType.BLOCK_HEADER);
            blockBufferService.addItem(
                    i, BlockItem.PROTOBUF.toBytes(newBlockTxItem(25_000)), ItemOneOfType.SIGNED_TRANSACTION);
        }

        checkBufferHandle.invoke(blockBufferService);

        final PruneResult pruneResultA =
                lastPruningResultRef(blockBufferService).get();

        assertThat(pruneResultA).isNotNull();
        assertThat(pruneResultA.config().maxBytes()).isEqualTo(BlockStreamingUtils.MB_TO_BYTES * 100L);
        assertThat(pruneResultA.checkInfo().blocksPendingAck()).isEqualTo(4);
        assertThat(pruneResultA.checkInfo().blocksInProgress()).isEqualTo(4);
        assertThat(pruneResultA.pruneInfo().prunedBlockCount()).isZero();
        assertThat(pruneResultA.pruneInfo().blocksPruned()).isEmpty();
        assertThat(pruneResultA.pruneInfo().prunedByteCount()).isZero();
        assertThat(pruneResultA.liveBufferInfo().liveBlockCount()).isEqualTo(5);
        assertThat(pruneResultA.liveBufferInfo().liveByteCount()).isGreaterThanOrEqualTo(25_000 * 5);
        assertThat(pruneResultA.saturationInfo().unackedBlocksSaturation().percentage())
                .isEqualTo(8.0D);
        assertThat(pruneResultA.saturationInfo().unackedBytesSaturation().percentage())
                .isLessThan(5.00D);
        assertThat(pruneResultA.saturationInfo().inProgressBlocksSaturation().percentage())
                .isEqualTo(80.0D);
        assertThat(pruneResultA.saturationInfo().maxSaturationPercent()).isEqualTo(80.0D);
        assertThat(pruneResultA.saturationInfo().isAtActionStage()).isTrue();
        assertThat(pruneResultA.saturationInfo().isSaturated()).isFalse();

        final AtomicReference<CompletableFuture<Boolean>> backPressureFutureRef1 =
                backpressureCompletableFutureRef(blockBufferService);
        assertThat(backPressureFutureRef1).hasNullValue();

        // add another incomplete block... this should cause back pressure to engage
        blockBufferService.openBlock(5);
        blockBufferService.addItem(5, BlockItem.PROTOBUF.toBytes(newBlockHeader(4)), ItemOneOfType.BLOCK_HEADER);
        blockBufferService.addItem(
                5, BlockItem.PROTOBUF.toBytes(newBlockTxItem(25_000)), ItemOneOfType.SIGNED_TRANSACTION);

        checkBufferHandle.invoke(blockBufferService);

        final PruneResult pruneResultB =
                lastPruningResultRef(blockBufferService).get();

        assertThat(pruneResultB).isNotNull();
        assertThat(pruneResultB.config().maxBytes()).isEqualTo(BlockStreamingUtils.MB_TO_BYTES * 100L);
        assertThat(pruneResultB.checkInfo().blocksPendingAck()).isEqualTo(5);
        assertThat(pruneResultB.checkInfo().blocksInProgress()).isEqualTo(5);
        assertThat(pruneResultB.pruneInfo().prunedBlockCount()).isZero();
        assertThat(pruneResultB.pruneInfo().blocksPruned()).isEmpty();
        assertThat(pruneResultB.pruneInfo().prunedByteCount()).isZero();
        assertThat(pruneResultB.liveBufferInfo().liveBlockCount()).isEqualTo(6);
        assertThat(pruneResultB.liveBufferInfo().liveByteCount()).isGreaterThanOrEqualTo(25_000 * 6);
        assertThat(pruneResultB.saturationInfo().unackedBlocksSaturation().percentage())
                .isEqualTo(10.0D);
        assertThat(pruneResultB.saturationInfo().unackedBytesSaturation().percentage())
                .isLessThan(5.00D);
        assertThat(pruneResultB.saturationInfo().inProgressBlocksSaturation().percentage())
                .isEqualTo(100.0D);
        assertThat(pruneResultB.saturationInfo().maxSaturationPercent()).isEqualTo(100.0D);
        assertThat(pruneResultB.saturationInfo().isAtActionStage()).isTrue();
        assertThat(pruneResultB.saturationInfo().isSaturated()).isTrue();

        final AtomicReference<CompletableFuture<Boolean>> backPressureFutureRef2 =
                backpressureCompletableFutureRef(blockBufferService);
        assertThat(backPressureFutureRef2).doesNotHaveNullValue();
        assertThat(backPressureFutureRef2.get()).isNotCompleted();

        // now close all the blocks and check the buffer again. we should no longer be in back pressure, but all of the
        // blocks are still pending acknowledgements

        for (int i = 0; i < 6; ++i) {
            blockBufferService.closeBlock(i);
        }

        checkBufferHandle.invoke(blockBufferService);

        final PruneResult pruneResultC =
                lastPruningResultRef(blockBufferService).get();

        assertThat(pruneResultC).isNotNull();
        assertThat(pruneResultC.config().maxBytes()).isEqualTo(BlockStreamingUtils.MB_TO_BYTES * 100L);
        assertThat(pruneResultC.checkInfo().blocksPendingAck()).isEqualTo(6);
        assertThat(pruneResultC.checkInfo().blocksInProgress()).isZero();
        assertThat(pruneResultC.pruneInfo().prunedBlockCount()).isZero();
        assertThat(pruneResultC.pruneInfo().blocksPruned()).isEmpty();
        assertThat(pruneResultC.pruneInfo().prunedByteCount()).isZero();
        assertThat(pruneResultC.liveBufferInfo().liveBlockCount()).isEqualTo(6);
        assertThat(pruneResultC.liveBufferInfo().liveByteCount()).isGreaterThanOrEqualTo(25_000 * 6);
        assertThat(pruneResultC.saturationInfo().unackedBlocksSaturation().percentage())
                .isEqualTo(12.0D);
        assertThat(pruneResultC.saturationInfo().unackedBytesSaturation().percentage())
                .isLessThan(5.00D);
        assertThat(pruneResultC.saturationInfo().inProgressBlocksSaturation().percentage())
                .isZero();
        assertThat(pruneResultC.saturationInfo().maxSaturationPercent()).isEqualTo(12.0D);
        assertThat(pruneResultC.saturationInfo().isAtActionStage()).isFalse();
        assertThat(pruneResultC.saturationInfo().isSaturated()).isFalse();

        final AtomicReference<CompletableFuture<Boolean>> backPressureFutureRef3 =
                backpressureCompletableFutureRef(blockBufferService);
        assertThat(backPressureFutureRef3).doesNotHaveNullValue();
        assertThat(backPressureFutureRef3.get()).isCompleted();

        // now for fun, acknowledge all the blocks...
        blockBufferService.acknowledgeBlock(5L, bn1StreamingEndpoint);

        checkBufferHandle.invoke(blockBufferService);

        final PruneResult pruneResultD =
                lastPruningResultRef(blockBufferService).get();

        assertThat(pruneResultD).isNotNull();
        assertThat(pruneResultD.config().maxBytes()).isEqualTo(BlockStreamingUtils.MB_TO_BYTES * 100L);
        assertThat(pruneResultD.checkInfo().blocksPendingAck()).isZero();
        assertThat(pruneResultD.checkInfo().blocksInProgress()).isZero();
        assertThat(pruneResultD.pruneInfo().prunedBlockCount()).isZero();
        assertThat(pruneResultD.pruneInfo().blocksPruned()).isEmpty();
        assertThat(pruneResultD.pruneInfo().prunedByteCount()).isZero();
        assertThat(pruneResultD.liveBufferInfo().liveBlockCount()).isEqualTo(6);
        assertThat(pruneResultD.liveBufferInfo().liveByteCount()).isGreaterThanOrEqualTo(25_000 * 6);
        assertThat(pruneResultD.saturationInfo().unackedBlocksSaturation().percentage())
                .isZero();
        assertThat(pruneResultD.saturationInfo().unackedBytesSaturation().percentage())
                .isZero();
        assertThat(pruneResultD.saturationInfo().inProgressBlocksSaturation().percentage())
                .isZero();
        assertThat(pruneResultD.saturationInfo().maxSaturationPercent()).isZero();
        assertThat(pruneResultD.saturationInfo().isAtActionStage()).isFalse();
        assertThat(pruneResultD.saturationInfo().isSaturated()).isFalse();

        final AtomicReference<CompletableFuture<Boolean>> backPressureFutureRef4 =
                backpressureCompletableFutureRef(blockBufferService);
        assertThat(backPressureFutureRef4).doesNotHaveNullValue();
        assertThat(backPressureFutureRef4.get()).isCompleted();

        verify(blockStreamMetrics, times(6)).recordLatestBlockOpened(anyLong());
        verify(blockStreamMetrics, times(6)).recordBlockOpened();
        verify(blockStreamMetrics, times(6)).recordBlockClosed();
        verify(blockStreamMetrics, times(12)).recordBlockItemBytes(anyLong());
        verify(blockStreamMetrics, times(6)).recordBlockItemsPerBlock(2);
        verify(blockStreamMetrics, times(6)).recordBlockBytes(anyLong());
        verify(blockStreamMetrics, times(4)).recordNumberOfBlocksPruned(0);
        verify(blockStreamMetrics, times(4)).recordBufferOldestBlock(0L);
        verify(blockStreamMetrics).recordBufferNewestBlock(4L);
        verify(blockStreamMetrics, times(3)).recordBufferNewestBlock(5L);
        verify(blockStreamMetrics).recordBufferSaturation(80.0D);
        verify(blockStreamMetrics).recordUnackedBlocksSaturation(8.0D);
        verify(blockStreamMetrics, times(3)).recordUnackedBytesSaturation(doubleThat(val -> val > 0.0D && val < 5.0D));
        verify(blockStreamMetrics).recordInProgressBlocksSaturation(80.0D);
        verify(blockStreamMetrics).recordBufferSaturation(100.0D);
        verify(blockStreamMetrics).recordUnackedBlocksSaturation(10.0D);
        verify(blockStreamMetrics).recordInProgressBlocksSaturation(100.0D);
        verify(blockStreamMetrics).recordBufferSaturation(12.0D);
        verify(blockStreamMetrics).recordUnackedBlocksSaturation(12.0D);
        verify(blockStreamMetrics).recordBufferSaturation(0.0D);
        verify(blockStreamMetrics).recordUnackedBlocksSaturation(0.0D);
        verify(blockStreamMetrics).recordUnackedBytesSaturation(0.0D);
        verify(blockStreamMetrics, times(2)).recordInProgressBlocksSaturation(0.0D);
        verify(blockStreamMetrics, times(4)).recordBufferedBlocks(anyInt());
        verify(blockStreamMetrics, times(4)).recordBufferSizeInBytes(anyLong());
        verify(blockStreamMetrics, times(4)).recordBufferedBlocksPendingAck(anyInt());
        verify(blockStreamMetrics, times(4)).recordMinimumAcknowledgementsRequired(anyLong());
        verify(blockStreamMetrics).recordBackPressureActive();
        verify(blockStreamMetrics).recordBackPressureActionStage();
        verify(blockStreamMetrics, times(2)).recordBackPressureDisabled();
        verify(blockStreamMetrics).recordLatestBlockAcked(5);
        verifyNoMoreInteractions(blockStreamMetrics);
    }

    // Utilities

    void setupState(final int numBlocksUnacked, final boolean realStart, final int minAcksRequired) throws Throwable {
        final int maxBlocks = 10;
        final Configuration config = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withConfigDataType(BlockBufferConfig.class)
                .withValue("blockStream.writerMode", "GRPC")
                .withValue("blockStream.streamMode", "BLOCKS")
                .withValue("blockStream.blockPeriod", Duration.ofSeconds(1))
                .withValue("blockStream.buffer.maxBlocks", maxBlocks)
                .withValue("blockStream.buffer.actionStageThreshold", 50.0)
                .withValue("blockStream.buffer.actionGracePeriod", Duration.ofSeconds(2))
                .withValue("blockStream.buffer.recoveryThreshold", 100.0)
                .withValue("blockStream.buffer.isBufferPersistenceEnabled", false)
                .withValue("blockStream.buffer.minAcksRequiredPerBlock", minAcksRequired)
                .withValue("blockStream.buffer.disconnectedBlockNodeAckExpirationSeconds", ACK_EXPIRATION_SECONDS)
                .getOrCreateConfig();
        when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(config, 1));

        blockBufferService = initBufferService(configProvider, realStart);

        for (int i = 1; i <= numBlocksUnacked; ++i) {
            blockBufferService.openBlock(i);
            blockBufferService.closeBlock(i);
        }

        checkBufferHandle.invoke(blockBufferService);

        final boolean expectedSaturated = numBlocksUnacked == maxBlocks; // ideal max size is 10

        final PruneResult initialPruningResult =
                lastPruningResultRef(blockBufferService).get();
        assertThat(initialPruningResult).isNotNull();
        assertThat(initialPruningResult.saturationInfo().isSaturated()).isEqualTo(expectedSaturated);
        assertThat(initialPruningResult.pruneInfo().prunedBlockCount()).isZero();
        assertThat(initialPruningResult.checkInfo().blocksPendingAck()).isEqualTo(numBlocksUnacked);

        // back pressure should NOT be enabled
        final AtomicReference<CompletableFuture<Boolean>> backPressureFutureRef =
                backpressureCompletableFutureRef(blockBufferService);
        if (expectedSaturated) {
            assertThat(backPressureFutureRef).doesNotHaveNullValue();
            assertThat(backPressureFutureRef.get()).isNotCompleted();
        } else {
            assertThat(backPressureFutureRef).hasNullValue();
        }

        reset(blockStreamMetrics);
    }

    void setupState(final int numBlocksUnacked, final boolean realStart) throws Throwable {
        setupState(numBlocksUnacked, realStart, 1);
    }

    @SuppressWarnings("unchecked")
    private AtomicReference<PruneResult> lastPruningResultRef(final BlockBufferService bufferService) {
        return (AtomicReference<PruneResult>) lastPruningResultRefHandle.get(bufferService);
    }

    @SuppressWarnings("unchecked")
    private AtomicReference<CompletableFuture<Boolean>> backpressureCompletableFutureRef(
            final BlockBufferService bufferService) {
        return (AtomicReference<CompletableFuture<Boolean>>) backPressureFutureRefHandle.get(bufferService);
    }

    @SuppressWarnings("unchecked")
    private ConcurrentMap<Long, BlockState> blockBuffer(final BlockBufferService bufferService) {
        return (ConcurrentMap<Long, BlockState>) blockBufferHandle.get(bufferService);
    }

    private long maxBufferedBytes(final BlockBufferService bufferService) throws Throwable {
        return (long) maxBufferedBytesHandle.invoke(bufferService);
    }

    private AtomicBoolean isStarted(final BlockBufferService bufferService) {
        return (AtomicBoolean) isStartedHandle.get(bufferService);
    }

    private static void cleanupDirectory() throws IOException {
        if (!Files.exists(testDirFile.toPath())) {
            return;
        }

        Files.walkFileTree(testDirFile.toPath(), new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(final Path file, final BasicFileAttributes attrs) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(final Path dir, final IOException exc) throws IOException {
                Files.delete(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private BlockBufferService initBufferService(final ConfigProvider configProvider) {
        return initBufferService(configProvider, false);
    }

    private BlockBufferService initBufferService(final ConfigProvider configProvider, final boolean realStart) {
        final BlockBufferService svc = new BlockBufferService(configProvider, blockStreamMetrics, streamingObs);

        if (realStart) {
            svc.start();
        } else {
            // "fake" starting the service; like a real start, it only takes effect if streaming is enabled
            final AtomicBoolean isStarted = isStarted(svc);
            isStarted.set(configProvider
                    .getConfiguration()
                    .getConfigData(BlockStreamConfig.class)
                    .streamToBlockNodes());
        }
        return svc;
    }
}
