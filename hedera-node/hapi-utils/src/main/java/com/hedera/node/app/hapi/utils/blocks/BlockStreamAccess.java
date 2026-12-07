// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.hapi.utils.blocks;

import static com.hedera.node.app.hapi.utils.CommonPbjConverters.MAX_PBJ_RECORD_SIZE;
import static com.hedera.node.app.hapi.utils.exports.recordstreaming.RecordStreamingUtils.SIDECAR_ONLY_TOKEN;
import static com.hedera.pbj.runtime.Codec.DEFAULT_MAX_DEPTH;
import static java.util.Comparator.comparing;

import com.hedera.hapi.block.stream.Block;
import com.hedera.hapi.block.stream.BlockItem;
import com.hedera.hapi.block.stream.output.MapChangeKey;
import com.hedera.hapi.block.stream.output.MapDeleteChange;
import com.hedera.hapi.block.stream.output.MapUpdateChange;
import com.hedera.hapi.block.stream.output.SingletonUpdateChange;
import com.hedera.hapi.block.stream.output.StateChange;
import com.hedera.hapi.block.stream.output.StateChanges;
import com.hedera.pbj.runtime.ParseException;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Central utility for accessing blocks.
 */
public enum BlockStreamAccess {
    BLOCK_STREAM_ACCESS;

    private static final Logger log = LogManager.getLogger(BlockStreamAccess.class);

    /**
     * Reads all files matching the block file pattern from the given path and returns them in
     * ascending order of block number.
     * @param path the path to read blocks from
     * @return the stream of blocks
     * @throws UncheckedIOException if an I/O error occurs
     */
    public List<Block> readBlocks(@NonNull final Path path) {
        return readBlocks(path, true).toList();
    }

    /**
     * Reads all files matching the block file pattern from the given path and returns them in
     * ascending order of block number.
     * @param path the path to read blocks from
     * @return the stream of blocks
     * @throws UncheckedIOException if an I/O error occurs
     */
    public List<Block> readBlocksIgnoringMarkers(@NonNull final Path path) {
        return readBlocks(path, false).toList();
    }

    /**
     * Reads all parseable files matching the block file pattern from the given path and returns them in
     * ascending order of block number, ignoring marker files and block files that cannot be read yet.
     *
     * <p>This is useful when reading from a live block stream directory where the active node may still be
     * writing the latest block file.
     *
     * @param path the path to read blocks from
     * @return the parseable blocks
     * @throws UncheckedIOException if an I/O error occurs while listing candidate blocks
     */
    public List<Block> readBlocksIgnoringMarkersAndReadErrors(@NonNull final Path path) {
        return readBlocks(path, false, true).toList();
    }

    /**
     * Reads one copy of each block from directories that together hold a network's block history, such as the
     * block stream directories of its current nodes and of the nodes they replaced; a node that joined after
     * genesis only writes the blocks from when it joined. Returns the blocks in ascending block number order.
     *
     * <p>Every node writes the same blocks, so any readable copy will do; a copy ending in a block proof is
     * preferred. Marker files are ignored. Blocks after the last one with a readable copy are taken to be still
     * being written, and are left out.
     *
     * @param dirs the directories to read, most preferred first; directories that do not exist are skipped
     * @return one copy of each block, with contiguous block numbers from the lowest one found
     * @throws IllegalStateException if a block before the last readable one has no readable copy, since replaying
     *     a history with a gap could silently give wrong values
     * @throws UncheckedIOException if a directory cannot be listed
     */
    public List<Block> readBlockHistory(@NonNull final List<Path> dirs) {
        final var copiesByNumber = new TreeMap<Long, List<Path>>();
        for (final var dir : dirs) {
            if (!Files.isDirectory(dir)) {
                continue;
            }
            try {
                for (final var path : orderedBlocksFrom(dir, false)) {
                    copiesByNumber
                            .computeIfAbsent(extractBlockNumber(path), n -> new ArrayList<>())
                            .add(path);
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        final List<Block> blocks = new ArrayList<>();
        long next = copiesByNumber.isEmpty() ? 0 : copiesByNumber.firstKey();
        for (final var entry : copiesByNumber.entrySet()) {
            final var block = readableCopyOf(entry.getValue());
            if (block.isEmpty()) {
                // Fine at the end of the history; a gap is detected when a later block is readable
                continue;
            }
            if (entry.getKey() != next) {
                throw new IllegalStateException("No readable copy of block " + next + " in " + dirs);
            }
            blocks.add(block.get());
            next++;
        }
        return blocks;
    }

    /**
     * Reads all files matching the block file pattern from the given path and returns them in
     * ascending order of block number.
     *
     * @param path the path to read blocks from
     * @return the stream of blocks
     * @throws UncheckedIOException if an I/O error occurs
     */
    public static Stream<Block> readBlocks(@NonNull final Path path, boolean checkForMarkerFiles) {
        return readBlocks(path, checkForMarkerFiles, false);
    }

    private static Stream<Block> readBlocks(
            @NonNull final Path path, final boolean checkForMarkerFiles, final boolean ignoreBlockReadErrors) {
        try {
            final var blockPaths = orderedBlocksFrom(path, checkForMarkerFiles);
            if (ignoreBlockReadErrors) {
                return blockPaths.stream().map(BlockStreamAccess::tryBlockFrom).flatMap(Optional::stream);
            }
            return blockPaths.stream().map(BlockStreamAccess::blockFrom);
        } catch (IOException e) {
            log.error("Failed to read blocks from path {}", path, e);
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Reads all files matching the marker file pattern from the given path
     * and returns the latest marker file with the highest block number.
     *
     * @param path the path to read blocks from
     * @return the ascending set of block marker file numbers
     * @throws UncheckedIOException if an I/O error occurs
     */
    public static Set<Long> getAllMarkerFileNumbers(@NonNull final Path path) {
        try (final var stream = Files.walk(path)) {
            return stream.map(BlockStreamAccess::extractMarkerFileNumber)
                    .filter(num -> num != -1)
                    .sorted()
                    .collect(Collectors.toCollection(LinkedHashSet::new));
        } catch (IOException e) {
            log.error("Failed to read blocks from path {}", path, e);
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Replays singleton updates in stream order and extracts the final full value. A partial update requires
     * an earlier full update in the supplied blocks; use the overload with an initial value for a stream suffix.
     *
     * @param <V> the value type
     * @param blocks the list of blocks
     * @param extractFn the function to apply to a {@link SingletonUpdateChange} to get the value
     * @param stateId the ID of the state
     * @return the last singleton value
     */
    @Nullable
    public static <V> V computeSingletonValueFromUpdates(
            @NonNull final List<Block> blocks,
            @NonNull final Function<SingletonUpdateChange, V> extractFn,
            final int stateId) {
        return computeSingletonValueFromUpdates(blocks, extractFn, stateId, null);
    }

    /**
     * Replays updates using the full singleton value immediately before the supplied blocks as a baseline.
     * State removal discards the baseline. With no updates or removals, extracts the initial value, if present.
     *
     * @param blocks blocks in stream order
     * @param extractFn extracts a value from the reconstructed full singleton update
     * @param stateId the singleton's state identifier
     * @param initialValue a full prior update, or null when replay starts without a baseline
     * @param <V> the extracted value type
     * @return the extracted final value, or null if no singleton value remains
     */
    @Nullable
    public static <V> V computeSingletonValueFromUpdates(
            @NonNull final List<Block> blocks,
            @NonNull final Function<SingletonUpdateChange, V> extractFn,
            final int stateId,
            @Nullable final SingletonUpdateChange initialValue) {
        var current = initialValue;
        if (current != null) {
            // A baseline must be full, including for an empty input sequence.
            BlockStreamUtils.singletonPutFor(current);
        }
        final var changes = stateChangesForState(blocks, stateId).iterator();
        while (changes.hasNext()) {
            final var change = changes.next();
            if (change.hasStateRemove()) {
                current = null;
            } else if (change.hasSingletonUpdate()) {
                current = StateChangeReconstructor.reconstructSingletonUpdate(
                        stateId,
                        current == null ? null : BlockStreamUtils.singletonPutFor(current),
                        change.singletonUpdateOrThrow());
            }
        }
        return current == null ? null : extractFn.apply(current);
    }

    /**
     * Given a list of blocks, computes a map of key-value pairs that reflects the state changes for a certain
     * key type and value type by applying the given functions to the {@link StateChanges} block items.
     * Partial updates are replayed in stream order, so {@code updateFn} always receives a full value. A partial
     * update requires an earlier full update for its key in the supplied blocks.
     *
     * @param <K> the key type
     * @param <V> the value type
     * @param blocks the list of blocks
     * @param deleteFn the function to apply to a {@link MapDeleteChange} to get the key to remove
     * @param updateFn the function to apply to a full {@link MapUpdateChange} to get the key-value pair to update
     * @param stateId the ID of the state
     * @return the map of key-value pairs
     * @throws IllegalArgumentException if a partial update has no earlier full value for its key
     */
    public static <K, V> Map<K, V> computeMapFromUpdates(
            @NonNull final List<Block> blocks,
            @NonNull final Function<MapChangeKey, K> deleteFn,
            @NonNull final Function<MapUpdateChange, Map.Entry<K, V>> updateFn,
            final int stateId) {
        final Map<K, V> upToDate = new HashMap<>();
        final var reconstructor = new StateChangeReconstructor();
        stateChangesForState(blocks, stateId).map(reconstructor::reconstruct).forEach(change -> {
            if (change.hasMapDelete()) {
                upToDate.remove(deleteFn.apply(change.mapDeleteOrThrow().keyOrThrow()));
            } else if (change.hasMapUpdate()) {
                final var entry = updateFn.apply(change.mapUpdateOrThrow());
                upToDate.put(entry.getKey(), entry.getValue());
            }
        });
        return upToDate;
    }

    /**
     * Reads a single block from the given path.
     * @param path the path to read the block from
     * @return the block
     */
    public static Block blockFrom(@NonNull final Path path) {
        final var fileName = path.getFileName().toString();
        try {
            if (fileName.endsWith(".gz")) {
                try (final GZIPInputStream in = new GZIPInputStream(Files.newInputStream(path))) {
                    // parseStrict shorthand omitted intentionally: maxSize validation requires the multi-arg overload.
                    return Block.PROTOBUF.parse(
                            Bytes.wrap(in.readAllBytes()).toReadableSequentialData(),
                            true,
                            false,
                            DEFAULT_MAX_DEPTH,
                            MAX_PBJ_RECORD_SIZE);
                }
            } else {
                return Block.PROTOBUF.parse(
                        Bytes.wrap(Files.readAllBytes(path)).toReadableSequentialData(),
                        true,
                        false,
                        DEFAULT_MAX_DEPTH,
                        MAX_PBJ_RECORD_SIZE);
            }
        } catch (IOException | ParseException e) {
            throw new RuntimeException("Failed reading block @ " + path, e);
        }
    }

    private static Optional<Block> tryBlockFrom(@NonNull final Path path) {
        try {
            return Optional.of(blockFrom(path));
        } catch (RuntimeException e) {
            log.warn("Skipping unreadable block @ {}", path, e);
            return Optional.empty();
        }
    }

    private static Optional<Block> readableCopyOf(@NonNull final List<Path> copies) {
        Block readable = null;
        for (final var path : copies) {
            final var block = tryBlockFrom(path);
            if (block.isPresent()) {
                final var items = block.get().items();
                if (!items.isEmpty() && items.getLast().hasBlockProof()) {
                    return block;
                }
                if (readable == null) {
                    readable = block.get();
                }
            }
        }
        return Optional.ofNullable(readable);
    }

    private static Stream<StateChange> stateChangesForState(@NonNull final List<Block> blocks, final int stateId) {
        return blocks.stream()
                .flatMap(block -> block.items().stream()
                        .filter(BlockItem::hasStateChanges)
                        .flatMap(item -> item.stateChangesOrThrow().stateChanges().stream())
                        .filter(change -> change.stateId() == stateId));
    }

    private static List<Path> orderedBlocksFrom(@NonNull final Path path, boolean checkForMarkerFiles)
            throws IOException {
        try (final var stream = Files.walk(path)) {
            return stream.filter(p -> isBlockFile(p, checkForMarkerFiles))
                    .sorted(comparing(BlockStreamAccess::extractBlockNumber))
                    .toList();
        }
    }

    /**
     * Checks if the given path is a block file.
     * @param path the path to check
     * @return true if the path is a block file, false otherwise
     */
    public static boolean isBlockFile(@NonNull final Path path, boolean checkForMarkerFiles) {
        if (!path.toFile().isFile() || extractBlockNumber(path) == -1) {
            return false;
        }
        final var name = path.getFileName().toString();
        if (name.endsWith(".pnd.json")) {
            return false;
        }
        if (name.endsWith(".pnd")) {
            return Files.exists(path.resolveSibling(name + ".json"));
        } else if (name.endsWith(".pnd.gz")) {
            return Files.exists(path.resolveSibling(name.replace(".gz", ".json")));
        }

        // Check for marker file
        return !checkForMarkerFiles
                || Files.exists(
                        path.resolveSibling(name.replace(".blk.gz", ".mf").replace(".blk", ".mf")));
    }

    /**
     * Extracts the block number from the given path.
     *
     * @param path the path
     * @return the block number
     */
    public static long extractBlockNumber(@NonNull final Path path) {
        return extractBlockNumber(path.getFileName().toString());
    }

    /**
     * Checks if the given file is a block file.
     *
     * @param file the file
     * @return true if the file is a block file, false otherwise
     */
    public static boolean isBlockFile(@NonNull final File file) {
        return file.isFile() && extractBlockNumber(file.getName()) != -1;
    }

    /**
     * Extracts the block number from the given file name.
     *
     * @param fileName the file name
     * @return the block number, or -1 if it cannot be extracted
     */
    public static long extractBlockNumber(@NonNull final String fileName) {
        try {
            int i = fileName.indexOf(".blk");
            if (i == -1) {
                i = fileName.indexOf(".pnd");
            }
            return Long.parseLong(fileName.substring(0, i));
        } catch (Exception ignore) {
        }
        return -1;
    }

    /**
     * Extracts the number from the given marker file.
     *
     * @param path the file name
     * @return the block number, or -1 if it cannot be extracted
     */
    private static long extractMarkerFileNumber(@NonNull final Path path) {
        final var fileName = path.getFileName().toString();

        if (!fileName.endsWith(".mf")) {
            return -1;
        }

        try {
            int i = fileName.indexOf(".mf");
            return Long.parseLong(fileName.substring(0, i));
        } catch (Exception ignore) {
        }
        return -1;
    }

    /**
     * Checks if the given file is a block marker file.
     *
     * @param file the file
     * @return true if the file is a block marker file, false otherwise
     */
    public static boolean isBlockMarkerFile(@NonNull final File file) {
        return file.isFile()
                && file.getName().endsWith(".mf")
                && !file.getName().contains(SIDECAR_ONLY_TOKEN);
    }
}
