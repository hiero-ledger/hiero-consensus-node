// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.bdd.junit.support;

import static com.hedera.services.bdd.junit.support.StreamFileAccess.STREAM_FILE_ACCESS;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.hedera.hapi.block.stream.Block;
import com.hedera.hapi.block.stream.BlockItem;
import com.hedera.hapi.block.stream.output.BlockHeader;
import com.hedera.services.stream.proto.RecordStreamFile;
import com.hedera.services.stream.proto.RecordStreamItem;
import com.hedera.services.stream.proto.SidecarFile;
import com.hedera.services.stream.proto.SidecarMetadata;
import com.hedera.services.stream.proto.TransactionSidecarRecord;
import com.hederahashgraph.api.proto.java.Timestamp;
import com.hederahashgraph.api.proto.java.TransactionRecord;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

class StreamFileAccessTest {
    private static final int REPLAYED_BLOCKS = 200;
    private static final int LIVE_BLOCKS = 5;
    private static final long CALLBACK_MILLIS = 5L;
    private static final long TIMEOUT_MILLIS = 30_000L;
    private static final int RECORD_FILE_VERSION = 6;

    @TempDir
    private Path blocksDir;

    @Test
    void replayingListenerIsNeverCalledConcurrently() throws Exception {
        for (int i = 0; i < REPLAYED_BLOCKS; i++) {
            writeBlock(i);
        }
        final var inFlight = new AtomicInteger();
        final var maxInFlight = new AtomicInteger();
        final Set<Long> seen = ConcurrentHashMap.newKeySet();
        final var unsubscribe = STREAM_FILE_ACCESS.subscribe(blocksDir, new StreamDataListener() {
            @Override
            public boolean replayExistingFiles() {
                return true;
            }

            @Override
            public void onNewBlock(@NonNull final Block block) {
                maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
                try {
                    // Stay in the callback long enough for the replay and the live monitor to overlap
                    MILLISECONDS.sleep(CALLBACK_MILLIS);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                seen.add(block.items().getFirst().blockHeaderOrThrow().number());
                inFlight.decrementAndGet();
            }
        });
        try {
            // Written while the replay is still running, so only the live monitor delivers these
            for (int i = REPLAYED_BLOCKS; i < REPLAYED_BLOCKS + LIVE_BLOCKS; i++) {
                writeBlock(i);
            }
            final var deadline = System.currentTimeMillis() + TIMEOUT_MILLIS;
            while (seen.size() < REPLAYED_BLOCKS + LIVE_BLOCKS && System.currentTimeMillis() < deadline) {
                MILLISECONDS.sleep(50L);
            }
        } finally {
            unsubscribe.run();
        }

        assertEquals(REPLAYED_BLOCKS + LIVE_BLOCKS, seen.size());
        assertEquals(1, maxInFlight.get(), "The replay and the live monitor must not call a listener concurrently");
    }

    @Test
    // The listener retries a failed exposure for minutes, and forever on an empty signature file
    @Timeout(10)
    void recordFileSetIsExposedOnItsSignatureFileWithSidecarsAfterItems(@TempDir final Path recordsDir)
            throws IOException {
        final var name = "2026-12-19T07_55_27.172818104Z";
        final var recordItem = RecordStreamItem.newBuilder()
                .setRecord(TransactionRecord.newBuilder().setMemo("item"))
                .build();
        final var recordFile = recordsDir.resolve(name + ".rcd.gz");
        try (final var out = new DataOutputStream(new GZIPOutputStream(Files.newOutputStream(recordFile)))) {
            out.writeInt(RECORD_FILE_VERSION);
            RecordStreamFile.newBuilder()
                    .addRecordStreamItems(recordItem)
                    .addSidecars(SidecarMetadata.newBuilder().setId(1))
                    .addSidecars(SidecarMetadata.newBuilder().setId(2))
                    .build()
                    .writeTo(out);
        }
        final var sidecarDir = Files.createDirectory(recordsDir.resolve("sidecar"));
        final var firstSidecar = sidecarAt(1L);
        final var secondSidecar = sidecarAt(2L);
        final var firstMarker = writeSidecarFile(sidecarDir, name + "_01", firstSidecar);
        final var secondMarker = writeSidecarFile(sidecarDir, name + "_02", secondSidecar);
        final var listener = new StreamFileAlterationListener();
        final List<Object> exposed = new ArrayList<>();
        listener.subscribe(new StreamDataListener() {
            @Override
            public void onNewItem(final RecordStreamItem item) {
                exposed.add(item);
            }

            @Override
            public void onNewSidecar(final TransactionSidecarRecord sidecar) {
                exposed.add(sidecar);
            }
        });

        // A node creates the record file when its block starts, and both markers before the signature file
        listener.onFileCreate(recordFile.toFile());
        listener.onFileCreate(firstMarker.toFile());
        listener.onFileCreate(secondMarker.toFile());
        assertEquals(List.of(), exposed, "Nothing may be exposed before the signature file");

        listener.onFileCreate(
                Files.createFile(recordsDir.resolve(name + ".rcd_sig")).toFile());
        assertEquals(List.of(recordItem, firstSidecar, secondSidecar), exposed);
    }

    private void writeBlock(final long number) throws IOException {
        final var block = Block.newBuilder()
                .items(BlockItem.newBuilder()
                        .blockHeader(BlockHeader.newBuilder().number(number).build())
                        .build())
                .build();
        final var name = String.format("%036d", number);
        try (final var out = new GZIPOutputStream(Files.newOutputStream(blocksDir.resolve(name + ".blk.gz")))) {
            out.write(Block.PROTOBUF.toBytes(block).toByteArray());
        }
        // The marker goes last, as a node writes it only once the block file is complete
        Files.createFile(blocksDir.resolve(name + ".mf"));
    }

    private static Path writeSidecarFile(
            @NonNull final Path dir, @NonNull final String name, @NonNull final TransactionSidecarRecord sidecar)
            throws IOException {
        try (final var out = new GZIPOutputStream(Files.newOutputStream(dir.resolve(name + ".rcd.gz")))) {
            SidecarFile.newBuilder().addSidecarRecords(sidecar).build().writeTo(out);
        }
        return Files.createFile(dir.resolve(name + ".mf"));
    }

    private static TransactionSidecarRecord sidecarAt(final long seconds) {
        return TransactionSidecarRecord.newBuilder()
                .setConsensusTimestamp(Timestamp.newBuilder().setSeconds(seconds))
                .build();
    }
}
