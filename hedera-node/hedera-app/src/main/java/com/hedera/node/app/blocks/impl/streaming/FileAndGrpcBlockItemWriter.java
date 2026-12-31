// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.blocks.impl.streaming;

import static java.util.Objects.requireNonNull;

import com.hedera.hapi.block.stream.BlockItem;
import com.hedera.node.app.blocks.BlockItemWriter;
import com.hedera.node.app.spi.records.SelfNodeAccountIdManager;
import com.hedera.node.config.ConfigProvider;
import com.hedera.node.config.data.BlockStreamConfig;
import com.hedera.node.internal.network.PendingProof;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.nio.file.FileSystem;
import java.nio.file.Path;

/**
 * Writes serialized block items to files and streams bidirectionally for the publishBlockStream rpc in BlockStreamService.
 */
public class FileAndGrpcBlockItemWriter implements BlockItemWriter {
    private final FileBlockItemWriter fileBlockItemWriter;
    private final GrpcBlockItemWriter grpcBlockItemWriter;
    private final BlockBufferService blockBufferService;
    // Whether the wrapped record block path owns the stream to block nodes; fixed for the life of this writer
    private final boolean streamWrappedRecordBlocks;

    /**
     * Construct a new FileAndGrpcBlockItemWriter.
     *
     * @param configProvider configuration provider
     * @param selfNodeAccountIdManager information about the current node
     * @param fileSystem the file system to use for writing block files
     * @param blockBufferService the block stream state manager
     */
    public FileAndGrpcBlockItemWriter(
            @NonNull final ConfigProvider configProvider,
            @NonNull final SelfNodeAccountIdManager selfNodeAccountIdManager,
            @NonNull final FileSystem fileSystem,
            @NonNull final BlockBufferService blockBufferService) {
        this.fileBlockItemWriter = new FileBlockItemWriter(configProvider, selfNodeAccountIdManager, fileSystem);
        this.grpcBlockItemWriter =
                new GrpcBlockItemWriter(configProvider, selfNodeAccountIdManager, fileSystem, blockBufferService);
        this.blockBufferService = requireNonNull(blockBufferService, "blockBufferService must not be null");
        // A writer is created when a block begins, between transactions, so the configuration read here is a
        // committed one
        this.streamWrappedRecordBlocks = requireNonNull(configProvider, "configProvider must not be null")
                .getConfiguration()
                .getConfigData(BlockStreamConfig.class)
                .streamWrappedRecordBlocks();
    }

    /**
     * Whether the normal block stream is forwarded to block nodes. This follows whether the buffer service is started,
     * which changes only for a committed writer mode, and not the configuration in effect when an item arrives: items
     * are written asynchronously, so that configuration may be one a transaction is still trying out, and following it
     * would drop part of a block.
     */
    private boolean shouldForwardNormalBlockStreamToGrpc() {
        return blockBufferService.isStarted() && !streamWrappedRecordBlocks;
    }

    @Override
    public void openBlock(final long blockNumber) {
        this.fileBlockItemWriter.openBlock(blockNumber);
        if (shouldForwardNormalBlockStreamToGrpc()) {
            this.grpcBlockItemWriter.openBlock(blockNumber);
        }
    }

    @Override
    public void writePbjItemAndBytes(@NonNull final BlockItem item, @NonNull final Bytes bytes) {
        requireNonNull(item, "item cannot be null");
        requireNonNull(bytes, "bytes cannot be null");
        this.fileBlockItemWriter.writeItem(bytes.toByteArray());
        if (shouldForwardNormalBlockStreamToGrpc()) {
            this.grpcBlockItemWriter.writePbjItemAndBytes(item, bytes);
        }
    }

    @Override
    public void closeCompleteBlock() {
        this.fileBlockItemWriter.closeCompleteBlock();
        if (shouldForwardNormalBlockStreamToGrpc()) {
            this.grpcBlockItemWriter.closeCompleteBlock();
        }
    }

    @Override
    @Nullable
    public Path flushPendingBlock(@NonNull final PendingProof pendingProof) {
        requireNonNull(pendingProof);
        return this.fileBlockItemWriter.flushPendingBlock(pendingProof);
    }

    @Override
    @Nullable
    public Path flushIncompleteBlock() {
        // The file writer persists the open block as a ".open.zstd" triage artifact. Leave the gRPC buffer block
        // unchanged for the buffer service to discard on shutdown; closing it would enable buffer persistence.
        return this.fileBlockItemWriter.flushIncompleteBlock();
    }

    @Override
    public void abandonBlock() {
        // Only the file writer holds a stream; the gRPC buffer block is left for the buffer service.
        this.fileBlockItemWriter.abandonBlock();
    }

    @Override
    public void writePbjItem(@NonNull final BlockItem item) {
        throw new UnsupportedOperationException("writePbjItem is not supported in this implementation");
    }
}
