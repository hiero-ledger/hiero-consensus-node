// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.bdd.junit.support;

import static com.hedera.node.app.hapi.utils.blocks.BlockStreamAccess.isBlockMarkerFile;
import static java.util.concurrent.TimeUnit.MILLISECONDS;

import com.hedera.node.app.hapi.utils.blocks.BlockStreamAccess;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.apache.commons.io.monitor.FileAlterationListenerAdaptor;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * A small utility class that listens for record stream files and provides them to any subscribed
 * listeners.
 */
public class StreamFileAlterationListener extends FileAlterationListenerAdaptor {
    private static final Logger log = LogManager.getLogger(StreamFileAlterationListener.class);

    private static final int NUM_RETRIES = 512;
    private static final long RETRY_BACKOFF_MS = 500L;
    // A node writes X.rcd_sig only once X.rcd.gz and all its sidecars are complete
    private static final String RECORD_SIGNATURE_EXTENSION = ".rcd_sig";
    // The node's default hedera.recordStream.sidecarDir, which the stream validators assume too
    private static final String SIDECAR_DIR = "sidecar";

    private final List<StreamDataListener> listeners = new CopyOnWriteArrayList<>();

    /**
     * Subscribes a listener to receive record stream items.
     *
     * @param listener the listener to subscribe
     * @return a runnable that can be used to unsubscribe the listener
     */
    public Runnable subscribe(final StreamDataListener listener) {
        listeners.add(listener);
        log.info("Listener@{} subscribed {}", System.identityHashCode(this), listener.name());
        return () -> {
            listeners.remove(listener);
            log.info("Listener@{} unsubscribed {}", System.identityHashCode(this), listener.name());
        };
    }

    enum FileType {
        RECORD_SIGNATURE_FILE,
        BLOCK_FILE,
        OTHER
    }

    @Override
    public void onFileCreate(final File file) {
        switch (typeOf(file)) {
            case RECORD_SIGNATURE_FILE -> retryExposingVia(this::exposeRecordFileSet, "record", file);
            case BLOCK_FILE -> retryExposingVia(this::exposeBlock, "block", file);
            case OTHER -> {
                // Nothing to expose
            }
        }
    }

    private void retryExposingVia(
            @NonNull final Consumer<File> exposure, @NonNull final String fileType, @NonNull final File f) {
        var retryCount = 0;
        while (true) {
            retryCount++;
            try {
                exposure.accept(f);
                log.info(
                        "Listener@{} gave validators access to {} file {}",
                        System.identityHashCode(this),
                        fileType,
                        f.getAbsolutePath());
                return;
            } catch (Exception e) {
                if (retryCount < NUM_RETRIES) {
                    try {
                        MILLISECONDS.sleep(RETRY_BACKOFF_MS);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                } else {
                    // Don't fail hard on an empty file; if a test really depends on the contents of a
                    // pending stream file, it will fail anyways---and if this is just a timing condition,
                    // no reason to destabilize the PR check
                    if (f.length() > 0) {
                        log.error("Could not expose contents of {} file {}", fileType, f.getAbsolutePath(), e);
                        throw new IllegalStateException();
                    }
                }
            }
        }
    }

    private void exposeBlock(@NonNull final File file) {
        // Get Block file path using marker file path
        final var markerFilePath = file.toPath();
        final var blockFileName = file.getName().replace(".mf", "");

        // Check for compressed file first (.blk.gz)
        final var compressedBlockFilePath = markerFilePath.resolveSibling(blockFileName + ".blk.gz");
        final var uncompressedBlockFilePath = markerFilePath.resolveSibling(blockFileName + ".blk");

        // Determine which block file exists - compressed or uncompressed
        final var blockFilePath =
                Files.exists(compressedBlockFilePath) ? compressedBlockFilePath : uncompressedBlockFilePath;

        final var block =
                BlockStreamAccess.BLOCK_STREAM_ACCESS.readBlocks(blockFilePath).getFirst();
        listeners.forEach(l -> {
            try {
                l.onNewBlock(block);
            } catch (Exception e) {
                log.error("{} failed to process block file {}", l.name(), file.getAbsolutePath(), e);
            }
        });
    }

    // Reads the record file and all its sidecars before exposing any of them, so a retry never exposes anything twice
    private void exposeRecordFileSet(@NonNull final File signatureFile) {
        final var dir = signatureFile.toPath().getParent();
        final var name = signatureFile.getName().replace(RECORD_SIGNATURE_EXTENSION, "");
        final var recordPath = maybeCompressed(dir, name);
        final var contents = StreamFileAccess.ensurePresentRecordFile(recordPath);
        final var sidecarFiles = contents.getSidecarsList().stream()
                .map(sidecar -> StreamFileAccess.ensurePresentSidecarFile(
                        maybeCompressed(dir.resolve(SIDECAR_DIR), "%s_%02d".formatted(name, sidecar.getId()))))
                .toList();
        contents.getRecordStreamItemsList()
                .forEach(item -> listeners.forEach(l -> {
                    try {
                        l.onNewItem(item);
                    } catch (Exception e) {
                        log.error("{} failed to process record stream item from {}", l.name(), recordPath, e);
                    }
                }));
        sidecarFiles.forEach(sidecarFile -> sidecarFile
                .getSidecarRecordsList()
                .forEach(sidecar -> listeners.forEach(l -> {
                    try {
                        l.onNewSidecar(sidecar);
                    } catch (Exception e) {
                        log.error("{} failed to process sidecar of {}", l.name(), recordPath, e);
                    }
                })));
    }

    private static String maybeCompressed(@NonNull final Path dir, @NonNull final String name) {
        final var compressed = dir.resolve(name + ".rcd.gz");
        return (Files.exists(compressed) ? compressed : dir.resolve(name + ".rcd")).toString();
    }

    public int numListeners() {
        return listeners.size();
    }

    private FileType typeOf(final File file) {
        if (isBlockMarkerFile(file)) {
            return FileType.BLOCK_FILE;
        } else if (file.getName().endsWith(RECORD_SIGNATURE_EXTENSION)) {
            // Not the record file itself: a node creates that when its block starts, so a monitor started
            // mid-block never sees it created
            return FileType.RECORD_SIGNATURE_FILE;
        } else {
            return FileType.OTHER;
        }
    }
}
