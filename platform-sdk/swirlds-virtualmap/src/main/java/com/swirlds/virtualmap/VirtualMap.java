// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap;

import static com.hedera.pbj.runtime.Codec.DEFAULT_MAX_DEPTH;
import static com.swirlds.logging.legacy.LogMarker.EXCEPTION;
import static com.swirlds.logging.legacy.LogMarker.STARTUP;
import static com.swirlds.logging.legacy.LogMarker.TESTING_EXCEPTIONS_ACCEPTABLE_RECONNECT;
import static com.swirlds.logging.legacy.LogMarker.VIRTUAL_MERKLE_STATS;
import static com.swirlds.virtualmap.MerklePathUtils.FIRST_LEFT_PATH;
import static com.swirlds.virtualmap.MerklePathUtils.INVALID_PATH;
import static com.swirlds.virtualmap.MerklePathUtils.ROOT_PATH;
import static com.swirlds.virtualmap.MerklePathUtils.getLeftChildPath;
import static com.swirlds.virtualmap.MerklePathUtils.getParentPath;
import static com.swirlds.virtualmap.MerklePathUtils.getRightChildPath;
import static com.swirlds.virtualmap.MerklePathUtils.getSiblingPath;
import static com.swirlds.virtualmap.MerklePathUtils.isLeft;
import static java.util.Objects.requireNonNull;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.MINUTES;

import com.hedera.pbj.runtime.Codec;
import com.hedera.pbj.runtime.ParseException;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.base.utility.ToStringBuilder;
import com.swirlds.common.utility.Labeled;
import com.swirlds.config.api.Configuration;
import com.swirlds.metrics.api.Metrics;
import com.swirlds.virtualmap.config.VirtualMapConfig;
import com.swirlds.virtualmap.datasource.VirtualDataSource;
import com.swirlds.virtualmap.datasource.VirtualDataSourceBuilder;
import com.swirlds.virtualmap.datasource.VirtualHashChunk;
import com.swirlds.virtualmap.datasource.VirtualLeafBytes;
import com.swirlds.virtualmap.internal.AbstractVirtualRoot;
import com.swirlds.virtualmap.internal.VirtualMapStatistics;
import com.swirlds.virtualmap.internal.VirtualRoot;
import com.swirlds.virtualmap.internal.cache.VirtualNodeCache;
import com.swirlds.virtualmap.internal.hash.FullLeafRehashHashListener;
import com.swirlds.virtualmap.internal.hash.HashChunkCollector;
import com.swirlds.virtualmap.internal.hash.VirtualHashListener;
import com.swirlds.virtualmap.internal.hash.VirtualHasher;
import com.swirlds.virtualmap.internal.pipeline.VirtualPipeline;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.ClosedByInterruptException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongFunction;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hiero.base.concurrent.ExecutorFactory;
import org.hiero.base.crypto.Cryptography;
import org.hiero.base.crypto.Hash;

/**
 * A Merkle tree that virtualizes all of its children, such that the child nodes
 * may not exist in RAM until they are required. Significantly, <strong>downward traversal in
 * the tree WILL NOT always returns consistent results until after hashes have been computed.</strong>
 * During the hash phase, all affected internal nodes are discovered and updated and "realized" into
 * memory. From that point, downward traversal through the tree will produce consistent results.
 *
 * <hr>
 * <p><strong>Virtualization</strong></p>
 *
 * <p>
 * All node data is persisted in a {@link VirtualDataSource}. The typical implementation would store node
 * data on disk. While an in-memory implementation may exist for various reasons (testing, benchmarking,
 * performance optimizations for certain scenarios), the best way to reason about this class is to
 * assume that the data source implementation is based on storing data on a filesystem.
 * <p>
 * Initially, the root node and other nodes are on disk and not in memory. When a client of the API
 * uses any of the map-like APIs, a leaf is read into memory. To make this more efficient, the leaf's
 * data is loaded lazily. Accessing the value causes the value to be read and deserialized from disk,
 * but does not cause the hash to be read or deserialized from disk. Central to the implementation is
 * avoiding as much disk access and deserialization as possible.
 * <p>
 * Each time a leaf is accessed, either for modification or reading, we first check an in-memory cache
 * to see if this leaf has already been accessed in some way. If so, we get it from memory directly and
 * avoid hitting the disk. The cache is shared across all copies of the map, so we actually check memory
 * for any existing versions going back to the oldest version that is still in memory (typically, a dozen
 * or so). If we have a cache miss there, then we go to disk, read an object, and place it in the cache,
 * if it will be modified later or is being modified now. We do not cache into memory records that are
 * only read.
 * <p>
 * One important optimization is avoiding accessing internal nodes during transaction handling. If a leaf
 * is added, we will need to create a new internal node, but we do not need to "walk up the tree" making
 * copies of the existing nodes. When we delete a leaf, we need to delete an internal node, but we don't
 * need to do anything special in that case either (except to delete it from our in memory cache). Avoiding
 * this work is important for performance, but it does lead to inconsistencies when traversing the children
 * of this node using an iterator, or any of the getChild methods on the class. This is because the state
 * of those internal nodes is unknown until we put in the work to sort them out. We do this efficiently during
 * the hashing process. Once hashing is complete, breadth or depth first traversal of the tree will be
 * correct and consistent for that version of the tree. It isn't hashing itself that makes the difference,
 * it is the method by which iteration happens.
 *
 * <hr>
 * <p><strong>Lifecycle</strong></p>
 * <p>
 * A {@link VirtualMap} is created at startup and copies are made as rounds are processed. Each map becomes
 * immutable through its map-like API after it is copied. Internal nodes can still be hashed until the hashing
 * round completes. Eventually, a map must be retired, and all in-memory references to the internal and leaf
 * nodes released for garbage collection, and all the data written to disk. It is <strong>essential</strong>
 * that data is written to disk in order from oldest to newest copy. Although maps may be released in any order,
 * they <strong>MUST</strong> be written to disk strictly in-order and only the oldest copy in memory can be
 * written. There cannot be an older copy in memory with a newer copy being written to disk.
 *
 * <hr>
 * <p><strong>Map-like Behavior</strong></p>
 * <p>
 * This class presents a map-like interface for getting and putting values. These values are stored
 * in the leaf nodes of this node's sub-tree. The map-like methods {@link #get(Bytes, Codec)},
 * {@link #put(Bytes, Object, Codec)}, and {@link #remove(Bytes, Codec)} can be used as a
 * fast and convenient way to read, add, modify, or delete the corresponding leaf nodes and
 * internal nodes. Indeed, you <strong>MUST NOT</strong> modify the tree structure directly, only
 * through the map-like methods.
 */
public final class VirtualMap extends AbstractVirtualRoot implements Labeled, VirtualRoot {

    /// Flush interval for full rehash, in hash slots (~96MB of heap). The listener flushes collected
    /// chunks once `number of chunks * 2 ^ chunkHeight` reaches this value. Every flush has a fixed
    /// cost (a new data file, metadata update, etc.) and creates a data file to compact later. While
    /// a flush is in progress, hashing threads fill one next batch up to the same size, then block
    /// until the flush completes, so memory is bounded by about twice the interval.
    private static final int FULL_REHASH_FLUSH_INTERVAL = 2_000_000;

    /**
     * Hardcoded virtual map label
     */
    public static final String LABEL = "state";

    private static final String NO_NULL_KEYS_ALLOWED_MESSAGE = "Null keys are not allowed";

    /**
     * Used for serialization.
     */
    public static final long CLASS_ID = 0xb881f3704885e853L;

    /**
     * Use this for all logging, as controlled by the optional data/log4j2.xml file
     */
    private static final Logger logger = LogManager.getLogger(VirtualMap.class);

    /** Virtual Map platform configuration */
    @NonNull
    private final VirtualMapConfig virtualMapConfig;

    /**
     * This version number should be used to handle compatibility issues that may arise from any future changes
     */
    public static class ClassVersion {
        public static final int NO_VIRTUAL_ROOT_NODE = 4;
    }

    /**
     * @deprecated to be removed after 0.70 release
     */
    @Deprecated(forRemoval = true)
    public static final int MAX_LABEL_CHARS = 512;

    /**
     * A {@link VirtualDataSourceBuilder} used for creating instances of {@link VirtualDataSource}.
     * The data source used by this instance is created from this builder. The builder is needed
     * during reconnect to create a new data source based on a snapshot directory, or in
     * various other scenarios.
     */
    private final VirtualDataSourceBuilder dataSourceBuilder;

    /**
     * Provides access to the {@link VirtualDataSource} for tree data.
     * All instances of {@link VirtualMap} in the "family" (i.e. that are copies
     * going back to some first progenitor) share the exact same dataSource instance.
     */
    private final VirtualDataSource dataSource;

    /**
     * The target path for an asynchronous snapshot operation. Set to a non-null value when
     * an async snapshot is requested via {@link #createSnapshotAsync(Path)}, and cleared
     * back to {@code null} in {@link #flush()} after the snapshot completes, fails, or is cancelled.
     * Always set and cleared together with {@link #snapshotFuture}.
     * Set/read from multiple threads.
     */
    private final AtomicReference<Path> snapshotTargetPath = new AtomicReference<>();

    /**
     * A future that completes when an asynchronous snapshot operation finishes. Set to a non-null
     * value when an async snapshot is requested via {@link #createSnapshotAsync(Path)}, and cleared
     * back to {@code null} in {@link #flush()} after the snapshot completes, fails, or is cancelled.
     * The future is completed normally on success, completed exceptionally on error,
     * or may already be cancelled by the caller (e.g., on timeout) before {@link #flush()} runs.
     * Always set and cleared together with {@link #snapshotTargetPath}.
     * Set/read from multiple threads.
     */
    private final AtomicReference<CompletableFuture<Void>> snapshotFuture = new AtomicReference<>();

    /**
     * A cache for virtual tree nodes. This cache is very specific for this use case. The elements
     * in the cache are those nodes that were modified by this root node, or any copy of this node, that have
     * not yet been written to disk. This cache is used for two purposes. First, we avoid writing to
     * disk until the round is completed and hashed as both a performance enhancement and, more critically,
     * to avoid having to make the filesystem fast-copyable. Second, since modifications are not written
     * to disk, we must cache them here to return correct and consistent results to callers of the map-like APIs.
     * <p>
     * Deleted leaves are represented with records that have the "deleted" flag set.
     * <p>
     * Since this is fast-copyable and shared across all copies of a {@link VirtualMap}, it contains the changed
     * leaves over history. Since we always flush from oldest to newest, we know for certain that
     * anything here is at least as new as, or newer than, what is on disk. So we check it first whenever
     * we need a leaf. This allows us to keep the disk simple and not fast-copyable.
     */
    private final VirtualNodeCache cache;

    /**
     * A reference to the map metadata, such as the first leaf path, last leaf path.
     */
    private final Metadata metadata;

    /**
     * An interface through which the {@link VirtualMap} can access record data from the cache and the
     * data source. By encapsulating this logic in a RecordAccessor, we make it convenient to access records
     * using a combination of different caches, states, and data sources, which becomes important for reconnect
     * and other uses.
     */
    private final RecordAccessor records;

    /**
     * The hasher is responsible for hashing data in a virtual merkle tree.
     */
    private final VirtualHasher hasher;

    /**
     * The {@link VirtualPipeline}, shared across all copies of a given {@link VirtualMap}, maintains the
     * lifecycle of the nodes, making sure they are merged or flushed or hashed in order and according to the
     * defined lifecycle rules. This class makes calls to the pipeline, and the pipeline calls back methods
     * defined in this class.
     */
    private final VirtualPipeline pipeline;

    /**
     * Hash of this root node. If null, the node isn't hashed yet.
     */
    private final AtomicReference<Hash> hash = new AtomicReference<>();
    /**
     * If true, then this copy of {@link VirtualMap} should eventually be flushed to disk. A heuristic is
     * used to determine which copy is flushed.
     */
    private final AtomicBoolean shouldBeFlushed = new AtomicBoolean(false);

    /**
     * Flush threshold. If greater than zero, then this virtual root will be flushed to disk, if
     * its estimated size exceeds the threshold. If this virtual root is explicitly requested to flush
     * using {@link #enableFlush()}, the threshold is not taken into consideration.
     *
     * <p>By default, the threshold is set to {@link VirtualMapConfig#copyFlushCandidateThreshold()}. The
     * threshold is inherited by all copies.
     */
    private final AtomicLong flushCandidateThreshold = new AtomicLong();

    /**
     * This latch is used to implement {@link #waitUntilFlushed()}.
     */
    private final CountDownLatch flushLatch = new CountDownLatch(1);

    /**
     * Specifies whether this current copy has been flushed. This will only be true if {@link #shouldBeFlushed}
     * is true, and it has been flushed.
     */
    private final AtomicBoolean flushed = new AtomicBoolean(false);

    /**
     * Specifies whether this current copy hsa been merged. This will only be true if {@link #shouldBeFlushed}
     * is false, and it has been merged.
     */
    private final AtomicBoolean merged = new AtomicBoolean(false);

    private final long fastCopyVersion;

    private final VirtualMapStatistics statistics;

    /**
     * This reference is used to assert that there is only one thread modifying the VM at a time.
     * NOTE: This field is used *only* if assertions are enabled, otherwise it always has null value.
     */
    private final AtomicReference<Thread> currentModifyingThreadRef = new AtomicReference<>(null);

    /**
     * Create a new {@link VirtualMap}.
     *
     * @param dataSourceBuilder
     * 		The data source builder. Must not be null.
     * @param configuration platform configuration
     */
    public VirtualMap(
            final @NonNull VirtualDataSourceBuilder dataSourceBuilder, final @NonNull Configuration configuration) {
        this(dataSourceBuilder, configuration, null);
    }

    /**
     * Create a new virtual map or from a snapshot if snapshot path is not null.
     *
     * @param dataSourceBuilder the data source builder. Must not be null.
     * @param configuration platform configuration
     * @param snapshotPath path to the snapshot directory.
     *                     If {@code null}, new data source will be created, otherwise restored from a snapshot.
     */
    private VirtualMap(
            final @NonNull VirtualDataSourceBuilder dataSourceBuilder,
            final @NonNull Configuration configuration,
            final @Nullable Path snapshotPath) {
        this.fastCopyVersion = 0L;
        this.virtualMapConfig = requireNonNull(configuration.getConfigData(VirtualMapConfig.class));
        this.flushCandidateThreshold.set(virtualMapConfig.copyFlushCandidateThreshold());

        this.dataSourceBuilder = requireNonNull(dataSourceBuilder);
        this.dataSource = dataSourceBuilder.build(LABEL, snapshotPath, true);
        this.metadata = new Metadata(this.dataSource.getFirstLeafPath(), this.dataSource.getLastLeafPath());
        this.statistics = new VirtualMapStatistics(LABEL);
        this.statistics.setSize(size());

        final int hashChunkHeight = this.dataSource.getHashChunkHeight();
        this.hasher = new VirtualHasher(virtualMapConfig);
        this.cache = new VirtualNodeCache(virtualMapConfig, hashChunkHeight, this.dataSource::loadHashChunk);
        this.records = new RecordAccessor(this.metadata, hashChunkHeight, this.cache, this.dataSource);
        this.pipeline = new VirtualPipeline(virtualMapConfig, LABEL);
        this.pipeline.registerCopy(this);
    }

    /**
     * Create a copy of the given source.
     *
     * @param source
     * 		must not be null.
     */
    private VirtualMap(final VirtualMap source) {
        this.fastCopyVersion = source.fastCopyVersion + 1;
        this.virtualMapConfig = source.virtualMapConfig;
        this.flushCandidateThreshold.set(source.flushCandidateThreshold.get());

        this.dataSourceBuilder = source.dataSourceBuilder;
        this.dataSource = source.dataSource;
        this.metadata = source.metadata.copy();
        this.statistics = source.statistics;
        this.statistics.setSize(size());

        final int hashChunkHeight = this.dataSource.getHashChunkHeight();
        this.hasher = source.hasher;
        this.cache = source.cache.copy();
        this.records = new RecordAccessor(this.metadata, hashChunkHeight, this.cache, this.dataSource);
        this.pipeline = source.pipeline;
        this.pipeline.registerCopy(this);
    }

    /**
     * Creates a fully initialized {@link VirtualMap} after a reconnect operation on the learner
     * side has completed.
     *
     * <p>The resulting map is registered with a fresh {@link VirtualPipeline} and is immediately
     * ready for use.
     *
     * @param virtualMapConfig  the virtual map configuration
     * @param dataSourceBuilder the data source builder
     * @param dataSource        the data source containing the reconnected state
     * @param statistics        statistics object carried over from the original map
     * @param hasher            the virtual hasher instance
     * @param reconnectHash     the root hash produced by the reconnect hashing process; may be
     *                          {@code null} for empty trees (hash is computed lazily in that case)
     */
    VirtualMap(
            @NonNull final VirtualMapConfig virtualMapConfig,
            @NonNull final VirtualDataSourceBuilder dataSourceBuilder,
            @NonNull final VirtualDataSource dataSource,
            @NonNull final VirtualMapStatistics statistics,
            @NonNull final VirtualHasher hasher,
            @Nullable final Hash reconnectHash) {
        this.fastCopyVersion = 0;
        this.virtualMapConfig = requireNonNull(virtualMapConfig);
        this.flushCandidateThreshold.set(virtualMapConfig.copyFlushCandidateThreshold());

        this.dataSourceBuilder = requireNonNull(dataSourceBuilder);
        this.dataSource = requireNonNull(dataSource);
        this.metadata = new Metadata(this.dataSource.getFirstLeafPath(), this.dataSource.getLastLeafPath());
        this.statistics = requireNonNull(statistics);
        this.statistics.setSize(size());

        // Set the hash directly from the reconnect hashing result.
        // For empty trees reconnectHash may be null; getHash() will trigger lazy computation.
        this.hash.set(reconnectHash);

        final int hashChunkHeight = this.dataSource.getHashChunkHeight();
        this.hasher = requireNonNull(hasher);
        this.cache = new VirtualNodeCache(virtualMapConfig, hashChunkHeight, this.dataSource::loadHashChunk);
        this.records = new RecordAccessor(this.metadata, hashChunkHeight, this.cache, this.dataSource);
        this.pipeline = new VirtualPipeline(virtualMapConfig, LABEL);
        this.pipeline.registerCopy(this);
    }

    /**
     * Performs a full rehash of all persisted leaves in the map if the leaf hash bytes
     * were calculated differently (e.g. due to a change in bytes to hash).
     * <p>
     * To detect a difference, this method loads the stored hash of the leaf at
     * {@code firstLeafPath}, recalculates the current hash for that leaf, and compares
     * the two values.
     * <p>
     * If the hashes differ, the method iterates over every leaf node directly from disk
     * and rehashes them. All new hashes are written to the data source before the new
     * root hash is set and this method returns. If rehashing or any flush fails, times out,
     * or the current thread is interrupted, an exception is thrown, and the root hash isn't set.
     * <p>
     * The main difference from {@link #computeHash()} is that {@code computeHash()}
     * only updates hashes for dirty leaves that are already in the in-memory cache,
     * whereas this method always rehashes every leaf from persistent storage. Because
     * the number of leaves is very large, this method is deliberately designed to never
     * load all leaves into memory at once (unlike {@code computeHash()}, which can
     * safely ignore memory consumption since the cache is already resident).
     */
    void fullLeafRehashIfNecessary() {
        requireNonNull(records, "Records must be initialized before rehashing");

        // getting a range that is relevant for the data source
        final long firstLeafPath = dataSource.getFirstLeafPath();
        final long lastLeafPath = dataSource.getLastLeafPath();

        assert firstLeafPath == metadata.getFirstLeafPath();
        assert lastLeafPath == metadata.getLastLeafPath();

        if (firstLeafPath < 0 || lastLeafPath < 0) {
            logger.info(STARTUP.getMarker(), "VirtualMap is empty, skipping full rehash.");
            return;
        }
        try {
            final boolean digestTypeChanged = Cryptography.DEFAULT_DIGEST_TYPE != dataSource.getLoadedHashDigestType();
            if (!digestTypeChanged) {
                final Hash loadedHash = records.findHash(firstLeafPath);
                final VirtualLeafBytes<?> virtualLeafBytes = dataSource.loadLeafRecord(firstLeafPath);
                if (virtualLeafBytes == null || loadedHash == null) {
                    logger.error(
                            STARTUP.getMarker(),
                            "Loaded leaf bytes or hash for the first leaf path {} is null, skipping full rehash",
                            firstLeafPath);
                    return;
                }
                final Hash recaclulatedHash = MerkleHasher.leafNodeHash(virtualLeafBytes);
                if (loadedHash.equals(recaclulatedHash)) {
                    logger.info(
                            STARTUP.getMarker(),
                            "Recalculated hash for the first leaf path is equal to loaded hash, skipping full rehash");
                    return;
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }

        logger.info(STARTUP.getMarker(), "Doing full rehash for the path range: {} - {}", firstLeafPath, lastLeafPath);
        final int hashChunkHeight = dataSource.getHashChunkHeight();
        final FullLeafRehashHashListener chunkListener =
                new FullLeafRehashHashListener(dataSource, statistics, FULL_REHASH_FLUSH_INTERVAL);
        final HashChunkCollector hashListener =
                new HashChunkCollector(hashChunkHeight, firstLeafPath, lastLeafPath, chunkListener);

        final LongFunction<VirtualLeafBytes<?>> leafReader = path -> {
            try {
                return dataSource.loadLeafRecord(path);
            } catch (final IOException e) {
                throw new UncheckedIOException(e);
            }
        };

        // Thread pool to run full rehash tasks, shut down as soon as the rehash is complete.
        // It must not be in async mode, see TaskPerNodeFullRehasher javadoc for details
        // Use one less than the number of available processors to avoid saturating the CPU and leaving no room for
        // other tasks.
        final ForkJoinPool rehashPool = ExecutorFactory.create(
                        "VirtualMapFullRehash",
                        (_, e) -> logger.error(EXCEPTION.getMarker(), "Uncaught exception during full rehash", e))
                .createForkJoinPool(Math.max(1, Runtime.getRuntime().availableProcessors() - 1), false);

        try {
            final long start = System.currentTimeMillis();
            final Hash rootHash = TaskPerNodeFullRehasher.hash(
                    rehashPool,
                    firstLeafPath,
                    lastLeafPath,
                    leafReader,
                    hashListener,
                    virtualMapConfig.fullRehashTimeoutMs());
            setHashPrivate(rootHash);
            logger.info(
                    STARTUP.getMarker(), "Full rehash took {} seconds", (System.currentTimeMillis() - start) / 1000);
        } catch (final RuntimeException | Error e) {
            // Release hashing threads blocked on flusher backpressure, make sure no new flushes are started, and
            // stop the flusher thread. Rehash tasks aren't interrupted, so without this they would wait till the
            // running flush completes
            chunkListener.cancel();
            throw e;
        } finally {
            // On success, all rehash tasks are already complete. On failure, a hash chunk flush that is still
            // running is left to finish on its own: either in the flusher thread, which exits after that, or,
            // if it's the final flush, in a rehash task, and the pool terminates after that
            rehashPool.shutdown();
        }
    }

    // Test only
    VirtualNodeCache getCache() {
        return cache;
    }

    public RecordAccessor getRecords() {
        return records;
    }

    /**
     * Waits until all copies in the same family as current instance are destroyed
     * (with possible hash/flush/merge) or until the given timeout expires.
     * It can be called on any copy in the family, even released ones.
     *
     * @param timeout timeout to wait until all copies in the same family as current instance are destroyed
     * @return {@code true} if all copies are destroyed and finally processed if needed.
     *
     * @throws InterruptedException if current thread was interrupted
     */
    public boolean waitUntilFamilyDestroyed(final Duration timeout) throws InterruptedException {
        return pipeline.awaitTermination(timeout.toMillis(), MILLISECONDS);
    }

    // ---- Package-private accessors for VirtualMapReconnect ----

    /** Returns the data source builder. */
    @NonNull
    VirtualDataSourceBuilder getDataSourceBuilder() {
        return dataSourceBuilder;
    }

    /** Returns the virtual map statistics. */
    @NonNull
    VirtualMapStatistics getStatistics() {
        return statistics;
    }

    /** Returns the virtual hasher. */
    @NonNull
    VirtualHasher getHasher() {
        return hasher;
    }

    /** Returns the virtual map configuration. */
    @NonNull
    public VirtualMapConfig getVirtualMapConfig() {
        return virtualMapConfig;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    protected void destroyNode() {
        if (pipeline != null) {
            pipeline.destroyCopy(this);
        } else {
            logger.info(
                    VIRTUAL_MERKLE_STATS.getMarker(),
                    "Destroying the virtual map, but its pipeline is null. It may happen during failed reconnect");
            closeDataSource();
        }
    }

    /**
     * Checks whether a leaf for the given key exists.
     *
     * @param key
     * 		The key. Cannot be null.
     * @return True if there is a leaf corresponding to this key.
     */
    public boolean containsKey(final Bytes key) {
        requireNonNull(key, NO_NULL_KEYS_ALLOWED_MESSAGE);
        final long path = records.findPath(key);
        statistics.countReadEntities();
        return path != INVALID_PATH;
    }

    /**
     * Gets the value associated with the given key.
     *
     * @param key
     * 		The key. This must not be null.
     * @return The value. The value may be null, or will be read only.
     */
    public <V> V get(@NonNull final Bytes key, final Codec<V> valueCodec) {
        requireNonNull(key, NO_NULL_KEYS_ALLOWED_MESSAGE);
        final VirtualLeafBytes<V> rec = records.findLeafRecord(key);
        statistics.countReadEntities();
        return rec == null ? null : rec.value(valueCodec, virtualMapConfig.valueParseMaxSizeBytes());
    }

    /**
     * Gets the configured maximum size (in bytes) for parsing a virtual map value payload.
     *
     * @return the max parse size in bytes
     */
    public int valueParseMaxSizeBytes() {
        return virtualMapConfig.valueParseMaxSizeBytes();
    }

    /**
     * Gets the value associated with the given key as raw bytes.
     *
     * @param key
     * 		The key. This must not be null.
     * @return The value bytes. The value may be null.
     */
    @Nullable
    @SuppressWarnings("rawtypes")
    public Bytes getBytes(@NonNull final Bytes key) {
        requireNonNull(key, NO_NULL_KEYS_ALLOWED_MESSAGE);
        final VirtualLeafBytes rec = records.findLeafRecord(key);
        statistics.countReadEntities();
        return rec == null ? null : rec.valueBytes();
    }

    /**
     * Puts the key/value pair into the map. The key must not be null, but the value
     * may be null. The previous value, if it existed, is returned. If the entry was already in the map,
     * the value is replaced. If the mapping was not in the map, then a new entry is made.
     *
     * @param key
     * 		the key, cannot be null.
     * @param value
     * 		the value, may be null.
     */
    public <V> void put(@NonNull final Bytes key, @Nullable final V value, @Nullable final Codec<V> valueCodec) {
        put(key, value, valueCodec, null);
    }

    /**
     * Puts the key/value pair represented as bytes into the map. The key must not be null, but the value
     * may be null. If the entry was already in the map, the value is replaced. If the mapping was not in the map, then a new entry is made.
     *
     * @param keyBytes
     * 		the key bytes, cannot be null.
     * @param valueBytes
     * 		the value bytes, may be null.
     */
    public void putBytes(@NonNull final Bytes keyBytes, @Nullable final Bytes valueBytes) {
        put(keyBytes, null, null, valueBytes);
    }

    private <V> void put(final Bytes key, final V value, final Codec<V> valueCodec, final Bytes valueBytes) {
        throwIfImmutable();
        assert !isHashed() : "Cannot modify already hashed node";
        assert currentModifyingThreadRef.compareAndSet(null, Thread.currentThread());
        try {
            requireNonNull(key, NO_NULL_KEYS_ALLOWED_MESSAGE);
            final long path;
            VirtualLeafBytes existing = cache.lookupLeafByKey(key);
            if (existing != null) {
                path = existing.path();
            } else {
                try {
                    path = dataSource.findKey(key);
                } catch (final IOException ex) {
                    throw new UncheckedIOException(ex);
                }
            }

            if (path == INVALID_PATH) {
                // The key is not stored. So add a new entry and return.
                add(key, value, valueCodec, valueBytes);
                statistics.countAddedEntities();
                statistics.setSize(metadata.getSize());
                return;
            }

            final VirtualLeafBytes<V> updated;
            if (existing != null) {
                updated = valueCodec != null
                        ? existing.withValue(value, valueCodec)
                        : existing.withValueBytes(valueBytes);
            } else {
                // There is a leaf with the given key (because path != INVALID_PATH), but it
                // isn't in the cache, so it must be on disk. Loading the record from disk
                // with records.findLeafRecord() would be expensive and actually not needed.
                // The path and the key are known, it's enough to create a new record and
                // mark it as not moved
                updated = valueCodec != null
                        ? new VirtualLeafBytes<>(path, false, key, value, valueCodec)
                        : new VirtualLeafBytes<>(path, false, key, valueBytes);
            }
            cache.putLeaf(updated);
            statistics.countUpdatedEntities();
        } finally {
            assert currentModifyingThreadRef.compareAndSet(Thread.currentThread(), null);
        }
    }

    /**
     * Removes the key/value pair denoted by the given key from the map. Has no effect
     * if the key didn't exist.
     *
     * @param key The key to remove, must not be null.
     * @param valueCodec Value codec to decode the removed value.
     * @return The removed value. May return null if there was no value to remove or if the value was null.
     */
    public <V> V remove(@NonNull final Bytes key, @NonNull final Codec<V> valueCodec) {
        requireNonNull(valueCodec);
        Bytes removedValueBytes = remove(key);
        try {
            return removedValueBytes == null
                    ? null
                    : valueCodec.parse(
                            removedValueBytes.toReadableSequentialData(),
                            false,
                            false,
                            DEFAULT_MAX_DEPTH,
                            virtualMapConfig.valueParseMaxSizeBytes());
        } catch (final ParseException e) {
            throw new RuntimeException("Failed to deserialize a value from bytes", e);
        }
    }

    /**
     * Removes the key/value pair denoted by the given key from the map. Has no effect
     * if the key didn't exist.
     * @param key The key to remove, must not be null
     * @return The removed value represented as {@link Bytes}. May return null if there was no value to remove or if the value was null.
     */
    public Bytes remove(@NonNull final Bytes key) {
        final VirtualLeafBytes<?> removed = removeLeaf(key);
        return removed == null ? null : removed.valueBytes();
    }

    /**
     * Removes the key/value pair denoted by the given key from the map, without returning the removed
     * value. Has no effect if the key didn't exist. Prefer this over {@link #remove(Bytes)} when the removed
     * value is not needed: it avoids serializing a value that is only held as an object in the cache.
     *
     * @param key The key to remove, must not be null
     */
    public void delete(@NonNull final Bytes key) {
        removeLeaf(key);
    }

    /**
     * Removes the leaf for the given key and returns the removed leaf record, or null if the key did not exist.
     */
    @Nullable
    private VirtualLeafBytes<?> removeLeaf(@NonNull final Bytes key) {
        throwIfImmutable();
        requireNonNull(key);
        assert currentModifyingThreadRef.compareAndSet(null, Thread.currentThread());
        try {
            // Verify whether the current leaf exists. If not, we can just return null.
            VirtualLeafBytes<?> leafToDelete = records.findLeafRecord(key);
            if (leafToDelete == null) {
                return null;
            }

            // Mark the leaf as being deleted.
            cache.deleteLeaf(leafToDelete);
            statistics.countRemovedEntities();

            // We're going to need these
            final long lastLeafPath = metadata.getLastLeafPath();
            final long firstLeafPath = metadata.getFirstLeafPath();
            final long leafToDeletePath = leafToDelete.path();

            // If the leaf was not the last leaf, then move the last leaf to take this spot
            if (leafToDeletePath != lastLeafPath) {
                final VirtualLeafBytes<?> lastLeaf = records.findLeafRecord(lastLeafPath);
                assert lastLeaf != null;
                cache.clearLeafPath(lastLeafPath);
                cache.putLeaf(lastLeaf.withPath(leafToDeletePath));
                // NOTE: at this point, if leafToDelete was in the cache at some "path" index, it isn't anymore!
                // The lastLeaf has taken its place in the path index.
            }

            // If the parent of the last leaf is root, then we can simply do some bookkeeping.
            // Otherwise, we replace the parent of the last leaf with the sibling of the last leaf,
            // and mark it dirty. This covers all cases.
            final long lastLeafParent = getParentPath(lastLeafPath);
            if (lastLeafParent == ROOT_PATH) {
                if (firstLeafPath == lastLeafPath) {
                    // We just removed the very last leaf, so set these paths to be invalid
                    metadata.clear();
                } else {
                    // We removed the second to last leaf, so the first & last leaf paths are now the same.
                    metadata.setLastLeafPath(FIRST_LEFT_PATH);
                    // One of the two remaining leaves is removed. When this virtual root copy is hashed,
                    // the root hash will be a product of the remaining leaf hash and a null hash at
                    // path 2. However, rehashing is only triggered, if there is at least one dirty leaf,
                    // while leaf 1 is not marked as such: neither its contents nor its path are changed.
                    // To fix it, mark it as dirty explicitly
                    final VirtualLeafBytes<?> leaf = records.findLeafRecord(1);
                    cache.putLeaf(leaf);
                }
            } else {
                final long lastLeafSibling = getSiblingPath(lastLeafPath);
                final VirtualLeafBytes<?> sibling = records.findLeafRecord(lastLeafSibling);
                assert sibling != null;
                cache.clearLeafPath(lastLeafSibling);
                cache.putLeaf(sibling.withPath(lastLeafParent));

                // Update the first & last leaf paths
                metadata.setPaths(lastLeafParent, lastLeafSibling - 1);
            }
            statistics.setSize(metadata.getSize());

            return leafToDelete;
        } finally {
            assert currentModifyingThreadRef.compareAndSet(Thread.currentThread(), null);
        }
    }

    /*
     * Shutdown implementation
     **/

    /**
     * {@inheritDoc}
     */
    @Override
    public void onShutdown(final boolean immediately) {
        if (immediately) {
            // If immediate shutdown is required then let the hasher know it is being stopped. If shutdown
            // is not immediate, the hasher will eventually stop once it finishes all of its work.
            hasher.shutdown();
        }
        cache.shutdown();
        closeDataSource();
    }

    private void closeDataSource() {
        // Shut down the data source. If this doesn't shut things down, then there isn't
        // much we can do aside from logging the fact. The node may well die before too long
        if (dataSource != null) {
            try {
                dataSource.close();
            } catch (final Exception e) {
                logger.error(
                        EXCEPTION.getMarker(), "Could not close the dataSource after all copies were destroyed", e);
            }
        }
    }

    /*
     * Merge implementation
     **/

    /**
     * {@inheritDoc}
     */
    @Override
    public void merge() {
        if (!isDestroyed()) {
            throw new IllegalStateException("Merge is only allowed on destroyed copies");
        }
        if (!isImmutable()) {
            throw new IllegalStateException("Merge is only allowed on immutable copies");
        }
        if (!isHashed()) {
            throw new IllegalStateException("The copy must be hashed before it is merged");
        }
        if (merged.get()) {
            throw new IllegalStateException("The copy has already been merged");
        }
        if (flushed.get()) {
            throw new IllegalStateException("The copy has already been flushed");
        }

        // This copy is being merged. Typically, this indicates estimated copy size is
        // below the flush threshold. However, it may be above the threshold, if there
        // is a lot of redundant data (obsolete mutations in the node cache).
        if (estimatedSizeExceedsFlushThreshold()) {
            assert estimatedGarbageSizeExceedsGarbageThreshold();
            // The size of the copy is large, and it contains lots of redundant data. It's
            // time to collect garbage. Live data set after garbage collection will be
            // merged into the next virtual map copy
            garbageCollect();
        }

        final long start = System.currentTimeMillis();

        cache.merge();
        merged.set(true);

        final long end = System.currentTimeMillis();
        statistics.recordMerge(end - start);
        logger.debug(VIRTUAL_MERKLE_STATS.getMarker(), "Merged v{} in {} ms", getFastCopyVersion(), end - start);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public boolean isMerged() {
        return merged.get();
    }

    /*
     * Flush implementation
     **/

    /**
     * If called, this copy of the map will eventually be flushed.
     */
    public void enableFlush() {
        this.shouldBeFlushed.set(true);
    }

    /**
     * Sets a flush threshold for this virtual root. When a copy of this virtual root is created,
     * it inherits the threshold value.
     *
     * <p>If this virtual root is explicitly marked to flush using {@link #enableFlush()}, changing
     * the flush threshold doesn't have any effect.
     *
     * @param value The flush threshold, in bytes
     */
    public void setFlushCandidateThreshold(long value) {
        flushCandidateThreshold.set(value);
    }

    /**
     * Gets the flush threshold for this virtual root.
     *
     * @return The flush threshold, in bytes
     */
    long getFlushCandidateThreshold() {
        return flushCandidateThreshold.get();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public boolean shouldBeFlushed() {
        // Check if this copy was explicitly marked to flush
        if (shouldBeFlushed.get()) {
            return true;
        }
        // Check its size and compare against flush threshold. If the threshold is not reached,
        // the copy should not be flushed regardless of how much garbage is in it
        if (!estimatedSizeExceedsFlushThreshold()) {
            return false;
        }
        // The copy is large enough, it should be either flushed or merged after GC
        return !estimatedGarbageSizeExceedsGarbageThreshold();
    }

    /**
     * Returns {@code true}, if estimated size of the current virtual map copy
     * exceeds the flush threshold. See {@link VirtualMapConfig#copyFlushCandidateThreshold()}
     * for details.
     */
    private boolean estimatedSizeExceedsFlushThreshold() {
        final long threshold = flushCandidateThreshold.get();
        assert threshold > 0;
        return estimatedSize() >= threshold;
    }

    /**
     * Returns {@code true}, if estimated size of redundant data in the current virtual map copy
     * exceeds the garbage threshold. See {@link VirtualMapConfig#percentFlushGarbageThreshold()}
     * for details.
     */
    private boolean estimatedGarbageSizeExceedsGarbageThreshold() {
        final double percent = virtualMapConfig.percentFlushGarbageThreshold();
        if (percent > 99.99) {
            // Avoid cache.getEstimatedGarbageSize() below as it may be costly
            return false;
        }
        return 100.0 * cache.getEstimatedGarbageSize() / cache.getEstimatedSize() >= percent;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public boolean isFlushed() {
        return flushed.get();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void waitUntilFlushed() throws InterruptedException {
        if (!flushLatch.await(1, MINUTES)) {
            // Unless the platform has enacted a freeze, if it takes
            // more than a minute to become flushed then something is
            // terribly wrong.
            // Write debug information for the pipeline to the log.

            pipeline.logDebugInfo();
            flushLatch.await();
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void flush() {
        if (!isDestroyed()) {
            throw new IllegalStateException("Flush is only allowed on destroyed copies");
        }
        if (!isImmutable()) {
            throw new IllegalStateException("Flush is only allowed on immutable copies");
        }
        if (!isHashed()) {
            throw new IllegalStateException("The copy must be hashed before it is flushed");
        }
        if (merged.get()) {
            throw new IllegalStateException("The copy has already been merged");
        }
        if (flushed.get()) {
            throw new IllegalStateException("The copy has already been flushed");
        }

        final long start = System.currentTimeMillis();

        flush(cache, dataSource);
        cache.release();
        flushed.set(true);

        final long end = System.currentTimeMillis();

        try {
            // If an async snapshot was requested via createSnapshotAsync(), write the snapshot
            // to the target path and signal completion. This must happen after the cache flush
            // completes, so the data source contains all relevant data.
            final CompletableFuture<Void> future = snapshotFuture.get();
            if (future != null) {
                final Path targetPath = snapshotTargetPath.get();
                assert targetPath != null : "snapshotTargetPath must not be null when snapshotFuture is set";
                if (future.isCancelled()) {
                    logger.warn(
                            VIRTUAL_MERKLE_STATS.getMarker(),
                            "Async snapshot to {} was cancelled, skipping snapshot write",
                            targetPath);
                } else {
                    dataSourceBuilder.snapshot(targetPath, dataSource);
                    future.complete(null);
                }
            }
        } catch (final Exception | Error e) {
            // The cache is already flushed, only the snapshot failed. A failed snapshot is handled like a
            // failed flush: the snapshot's waiter gets the failure, and the pipeline thread, which logs it,
            // shuts down the map. The snapshot may have changed the data source before it failed
            final CompletableFuture<Void> future = snapshotFuture.get();
            if (future != null) {
                future.completeExceptionally(e);
            }
            if (e instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException("Failed to write snapshot to " + snapshotTargetPath.get(), e);
        } finally {
            snapshotTargetPath.set(null);
            snapshotFuture.set(null);
        }

        flushLatch.countDown();
        statistics.recordFlush(end - start);
        logger.debug(VIRTUAL_MERKLE_STATS.getMarker(), "Flushed v{} in {} ms", cache.getFastCopyVersion(), end - start);
    }

    private void flush(VirtualNodeCache cacheToFlush, VirtualDataSource ds) {
        try {
            // Get the leaves that were changed and sort them by path so that lower paths come first
            final Stream<VirtualLeafBytes> dirtyLeaves =
                    cacheToFlush.dirtyLeavesForFlush(metadata.getFirstLeafPath(), metadata.getLastLeafPath());
            // Get the deleted leaves
            final Stream<VirtualLeafBytes> deletedLeaves = cacheToFlush.deletedLeaves();
            // Save the dirty hashes
            final Stream<VirtualHashChunk> dirtyHashes = cacheToFlush.dirtyHashesForFlush(metadata.getLastLeafPath());
            ds.saveRecords(
                    metadata.getFirstLeafPath(),
                    metadata.getLastLeafPath(),
                    dirtyHashes,
                    dirtyLeaves,
                    deletedLeaves,
                    false);
        } catch (final ClosedByInterruptException ex) {
            logger.info(
                    TESTING_EXCEPTIONS_ACCEPTABLE_RECONNECT.getMarker(),
                    "flush interrupted - this is probably not an error " + "if this happens shortly after a reconnect");
            Thread.currentThread().interrupt();
        } catch (final IOException ex) {
            logger.error(EXCEPTION.getMarker(), "Error while flushing VirtualMap", ex);
            throw new UncheckedIOException(ex);
        }
    }

    /**
     * Removes all redundant data from this virtual map copy. After garbage collection, the
     * copy can be merged.
     *
     * <p>Important note: all deleted mutations in the node cache for this copy are considered
     * redundant and will be removed. However, the data source may contain values for these
     * deleted keys, so all deleted keys are first flushed to the data source.
     */
    private void garbageCollect() {
        assert isDestroyed();
        assert isImmutable();
        assert isHashed();
        assert !merged.get();
        assert !flushed.get();

        long start = System.currentTimeMillis();

        try {
            final Stream<VirtualLeafBytes> deletedLeaves = cache.deletedLeaves();
            dataSource.saveRecords(
                    dataSource.getFirstLeafPath(),
                    dataSource.getLastLeafPath(),
                    Stream.empty(),
                    Stream.empty(),
                    deletedLeaves,
                    false);
        } catch (final IOException z) {
            logger.error(EXCEPTION.getMarker(), "Error while deleting leaves from data source", z);
            throw new UncheckedIOException(z);
        }
        cache.garbageCollect();

        final long end = System.currentTimeMillis();
        logger.debug(VIRTUAL_MERKLE_STATS.getMarker(), "GCed v{} in {} ms", getFastCopyVersion(), end - start);
    }

    @Override
    public long estimatedSize() {
        return cache.getEstimatedSize();
    }

    /**
     * Gets the {@link VirtualDataSource} used with this map.
     *
     * @return A non-null reference to the data source.
     */
    public VirtualDataSource getDataSource() {
        return dataSource;
    }

    /**
     * Gets the current metadata of the map.
     *
     * @return The current state
     */
    public Metadata getMetadata() {
        return metadata;
    }

    /*
     * Implementation of MerkleInternal and associated APIs
     **/

    /**
     * {@inheritDoc}
     * @deprecated this method can be safely removed once we switch to pull-based reconnect,
     * see <a href="https://github.com/hiero-ledger/hiero-consensus-node/issues/12648">issue #12648</a>
     */
    @Deprecated(forRemoval = true)
    @Override
    public long getClassId() {
        // This class id is still required for the reconnect code
        return CLASS_ID;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public int getVersion() {
        return ClassVersion.NO_VIRTUAL_ROOT_NODE;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public String getLabel() {
        return LABEL;
    }

    // Hashing implementation

    /**
     * {@inheritDoc}
     */
    @Override
    public boolean isSelfHashing() {
        return true;
    }

    /**
     * {@inheritDoc}
     */
    @NonNull
    @Override
    public Hash getHash() {
        if (hash.get() == null) {
            pipeline.hashCopy(this);
        }
        return hash.get();
    }

    /**
     * This class is self-hashing, it doesn't use inherited {@link #setHash} method. Instead,
     * the hash is set using this private method.
     *
     * @param value Hash value to set
     */
    private void setHashPrivate(@Nullable final Hash value) {
        hash.set(value);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void setHash(final Hash hash) {
        throw new UnsupportedOperationException("data type is self hashing");
    }
    /**
     * {@inheritDoc}
     */
    @Override
    public void invalidateHash() {
        throw new UnsupportedOperationException("this node is self hashing");
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public boolean isHashed() {
        return hash.get() != null;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void computeHash() {
        if (hash.get() != null) {
            return;
        }

        final long start = System.currentTimeMillis();

        // Make sure the cache is immutable for leaf changes but mutable for internal node changes
        cache.prepareForHashing();

        // Compute the root hash of the virtual tree
        final VirtualHashListener hashListener = new VirtualHashListener() {
            @Override
            public void onHashChunkHashed(@NonNull VirtualHashChunk chunk) {
                cache.putHashChunk(chunk);
            }
        };
        Hash virtualHash = hasher.hash(
                dataSource.getHashChunkHeight(),
                cache::preloadHashChunk,
                cache.dirtyLeavesForHash(metadata.getFirstLeafPath(), metadata.getLastLeafPath())
                        .iterator(),
                metadata.getFirstLeafPath(),
                metadata.getLastLeafPath(),
                hashListener);

        if (virtualHash == null) {
            final Hash rootHash = (metadata.getSize() == 0) ? null : records.rootHash();
            virtualHash = (rootHash != null) ? rootHash : MerkleHasher.emptyRootHash();
        }

        // There are no remaining changes to be made to the cache, so we can seal it.
        cache.seal();

        // Make sure the copy is marked as hashed after the cache is sealed, otherwise the chances
        // are an attempt to merge the cache will fail because the cache hasn't been sealed yet
        setHashPrivate(virtualHash);

        final long end = System.currentTimeMillis();
        statistics.recordHash(end - start);
    }

    /**
     * @return copy of underlying datasource with cache copy flushed into it, and running compaction
     */
    VirtualDataSource detachAsDataSourceCopy() {
        // This method is called on reconnect learners, where this map copy is mutable, so
        // checkDataSourceCanBeCopied() isn't called here
        return createDataSourceCopy(true);
    }

    /**
     * Prepares a read-only copy so that it may be used even when removed from the pipeline.
     * Can be called only on immutable hashed copy.
     *
     * @return a reference to the detached state of virtual map at some moment
     */
    public RecordAccessor detach() {
        checkDataSourceCanBeCopied();
        final DataSourceAndCacheCopy copy = copyDataSourceAndCache(false);
        try {
            final int hashChunkHeight = dataSource.getHashChunkHeight();
            return new RecordAccessor(metadata.copy(), hashChunkHeight, copy.cache(), copy.dataSource());
        } catch (final RuntimeException | Error e) {
            // Don't leak the data source copy, if the record accessor can't be created
            closeDataSourceCopy(copy.dataSource(), e);
            throw e;
        }
    }

    /// Creates a copy of this map's data source with this map's cache flushed into it. The cache is
    /// flushed after the virtual pipeline is unpaused.
    ///
    /// @param compactionEnabled whether background compaction should be enabled in the copy
    /// @return the data source copy, the caller is responsible for closing it
    private VirtualDataSource createDataSourceCopy(final boolean compactionEnabled) {
        return flushIntoDataSourceCopy(copyDataSourceAndCache(compactionEnabled));
    }

    /// Flushes a cache snapshot into the data source copy taken with it. Must be called after the virtual
    /// pipeline is unpaused.
    ///
    /// @param copy the data source copy and the cache snapshot
    /// @return the data source copy, the caller is responsible for closing it
    private VirtualDataSource flushIntoDataSourceCopy(@NonNull final DataSourceAndCacheCopy copy) {
        final VirtualDataSource dataSourceCopy = copy.dataSource();
        try {
            // Then flush the cache snapshot to the data source copy
            final long flushStart = System.currentTimeMillis();
            flush(copy.cache(), dataSourceCopy);
            logger.info(
                    VIRTUAL_MERKLE_STATS.getMarker(),
                    "Flushed the cache of {} to its data source copy in {} ms",
                    getLabel(),
                    System.currentTimeMillis() - flushStart);
            // flush() doesn't throw, if the thread is interrupted. The data source copy may be
            // incomplete in this case, it must not be returned
            if (Thread.currentThread().isInterrupted()) {
                throw new IllegalStateException(
                        "Interrupted while flushing the cache snapshot to the data source copy");
            }
        } catch (final RuntimeException | Error e) {
            // Don't leak the data source copy, if the flush failed
            closeDataSourceCopy(dataSourceCopy, e);
            throw e;
        }
        return dataSourceCopy;
    }

    /// A copy of this map's data source and a snapshot of its cache, taken at the same moment.
    ///
    /// @param cache the cache snapshot
    /// @param dataSource the data source copy, the caller is responsible for closing it
    private record DataSourceAndCacheCopy(
            @NonNull VirtualNodeCache cache, @NonNull VirtualDataSource dataSource) {}

    /// Copies this map's data source and takes a snapshot of its cache. The virtual pipeline is paused
    /// meanwhile to make sure no data is flushed to the data source and no caches are merged.
    ///
    /// @param compactionEnabled whether background compaction should be enabled in the copy
    /// @return the data source copy and the cache snapshot
    private DataSourceAndCacheCopy copyDataSourceAndCache(final boolean compactionEnabled) {
        final long waitStart = System.currentTimeMillis();
        return pipeline.pausePipelineAndExecute(
                "detach", () -> copyDataSourceAndCacheWhilePaused(compactionEnabled, waitStart));
    }

    /// Copies this map's data source and takes a snapshot of its cache. Must be called while the virtual
    /// pipeline is paused.
    ///
    /// @param compactionEnabled whether background compaction should be enabled in the copy
    /// @param waitStart when the caller started to wait for the pipeline to pause, in milliseconds
    /// @return the data source copy and the cache snapshot
    private DataSourceAndCacheCopy copyDataSourceAndCacheWhilePaused(
            final boolean compactionEnabled, final long waitStart) {
        final long start = System.currentTimeMillis();
        // Lifecycle thread is paused, no cache flushes/merges, it's safe to take cache snapshot
        final VirtualNodeCache cacheSnapshot = cache.snapshot();
        // And copy the data source
        final VirtualDataSource dataSourceCopy = dataSourceBuilder.copy(dataSource, compactionEnabled);
        logger.info(
                VIRTUAL_MERKLE_STATS.getMarker(),
                "Copied the data source of {}: waited {} ms for the pipeline, pipeline paused for {} ms",
                getLabel(),
                start - waitStart,
                System.currentTimeMillis() - start);
        return new DataSourceAndCacheCopy(cacheSnapshot, dataSourceCopy);
    }

    /**
     * Closes a data source copy, which can't be returned to the caller because of an error.
     * Errors on close are added to the original error as suppressed.
     *
     * @param dataSourceCopy the data source copy to close
     * @param cause the error that prevents the copy from being returned
     */
    private static void closeDataSourceCopy(
            @NonNull final VirtualDataSource dataSourceCopy, @NonNull final Throwable cause) {
        try {
            dataSourceCopy.close();
        } catch (final IOException | RuntimeException e) {
            cause.addSuppressed(e);
        }
    }

    /**
     * Checks that this map copy is not destroyed, immutable, and hashed, so its data source can
     * be copied. Immutable and hashed copies never become mutable or unhashed again, so the
     * checks don't need the virtual pipeline to be paused.
     */
    private void checkDataSourceCanBeCopied() {
        if (isDestroyed()) {
            throw new IllegalStateException("Can't make data source copy: virtual map copy is already destroyed");
        }
        if (!isImmutable()) {
            throw new IllegalStateException("Can't make data source copy: virtual map copy is mutable");
        }
        if (!isHashed()) {
            throw new IllegalStateException("Can't make data source copy: virtual map copy isn't hashed");
        }
    }

    /**
     * Pass all statistics to the registry.
     *
     * @param metrics
     * 		reference to the metrics system
     */
    public void registerMetrics(@NonNull final Metrics metrics) {
        statistics.registerMetrics(metrics);
        pipeline.registerMetrics(metrics);
        dataSource.registerMetrics(metrics);
    }

    /**
     * To speed up transaction processing for a given round, we can use OS page cache's help
     * Just by loading leaf record and internal records from disk
     * <ol>
     *   <li> It will be read from disk</li>
     *   <li> The OS will cache it in its page cache</li>
     * </ol>
     * The idea is that during SwirldState.handleTransactionRound(..) or during preHandle(..)
     * we know what leaf records and internal records are going to be accessed and hence preloading/warming
     * them in os cache before transaction processing should significantly speed up transaction processing.
     *
     *  @param key The key of the leaf to warm, must not be null
     */
    public void warm(@NonNull final Bytes key) {
        records.findLeafRecord(key);
    }

    // ----------------------

    /**
     * Adds a new leaf with the given key and value. The precondition to calling this
     * method is that the key DOES NOT have a corresponding leaf already either in the
     * cached leaves or in the data source.
     *
     * @param key
     * 		A non-null key. Previously validated.
     * @param value
     * 		The value to add. May be null.
     */
    private <V> void add(
            @NonNull final Bytes key,
            @Nullable final V value,
            @Nullable final Codec<V> valueCodec,
            @Nullable final Bytes valueBytes) {
        throwIfImmutable();
        assert !isHashed() : "Cannot modify already hashed node";

        // We're going to imagine what happens to the leaf and the tree without
        // actually bringing into existence any nodes. Virtual Virtual!! SUPER LAZY FTW!!

        // We will compute the new leaf path below, and ultimately set it on the leaf.
        long leafPath;

        // Find the lastLeafPath which will tell me the new path for this new item
        final long lastLeafPath = metadata.getLastLeafPath();
        if (lastLeafPath == INVALID_PATH) {
            // There are no leaves! So this one will just go left on the root
            leafPath = getLeftChildPath(ROOT_PATH);
            metadata.setPaths(leafPath, leafPath);
        } else if (isLeft(lastLeafPath)) {
            // The only time that lastLeafPath is a left node is if the parent is root.
            // In all other cases, it will be a right node. So we can just add this
            // to root.
            leafPath = getRightChildPath(ROOT_PATH);
            metadata.setLastLeafPath(leafPath);
        } else {
            // We have to make some modification to the tree because there is not
            // an open position on root. So we need to pick a node where a leaf currently exists
            // and then swap it out with a parent, move the leaf to the parent as the
            // "left", and then we can put the new leaf on the right. It turns out,
            // the slot is always the firstLeafPath
            final long firstLeafPath = metadata.getFirstLeafPath();
            final long nextFirstLeafPath = firstLeafPath + 1;

            // The firstLeafPath points to the old leaf that we want to replace.
            // Get the old leaf.
            final VirtualLeafBytes<?> oldLeaf = records.findLeafRecord(firstLeafPath);
            requireNonNull(oldLeaf);
            cache.clearLeafPath(firstLeafPath);
            cache.putLeaf(oldLeaf.withPath(getLeftChildPath(firstLeafPath)));

            // Create a new internal node that is in the position of the old leaf and attach it to the parent
            // on the left side. Put the new item on the right side of the new parent.
            leafPath = getRightChildPath(firstLeafPath);

            // Save the first and last leaf paths
            metadata.setPaths(nextFirstLeafPath, leafPath);
        }
        statistics.setSize(metadata.getSize());

        // FUTURE WORK: make VirtualLeafBytes.<init>(path, key, value, codec, bytes) public?
        final VirtualLeafBytes<V> newLeaf = valueCodec != null
                ? new VirtualLeafBytes<>(leafPath, key, value, valueCodec)
                : new VirtualLeafBytes<>(leafPath, key, valueBytes);
        cache.putLeaf(newLeaf);
    }

    @Override
    public long getFastCopyVersion() {
        return fastCopyVersion;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public VirtualMap copy() {
        throwIfImmutable();
        throwIfDestroyed();

        final VirtualMap copy = new VirtualMap(this);
        setImmutable(true);

        if (isHashed()) {
            // Special case: after a "reconnect", the mutable copy will already be hashed
            // at this point in time.
            cache.seal();
        }

        return copy;
    }

    /**
     * Creates a snapshot of the current virtual map.
     *
     * <p>If the data source has exactly this copy's data, its snapshot is written directly. It's the case
     * when this is the oldest copy in the pipeline, and its cache has no mutations, for example the first
     * copy of a map received in a reconnect. Otherwise, a snapshot of a data source copy with this copy's
     * cache flushed into it is written. The data source copy holds a full copy of the data source's
     * in-memory indexes until the snapshot is written.
     *
     * @param outputDirectory target snapshot directory
     * @throws IOException for IO errors
     */
    public void createSnapshot(@NonNull final Path outputDirectory) throws IOException {
        checkDataSourceCanBeCopied();
        final long waitStart = System.currentTimeMillis();
        // The pipeline is paused once, both to check whether the data source is up to date and to copy it if not
        final DataSourceAndCacheCopy copy = pipeline.pausePipelineAndExecute("snapshot", () -> {
            if (snapshotDataSourceIfUpToDate(outputDirectory)) {
                return null;
            }
            // The data source copy is only used to create the snapshot below, so it doesn't need compaction
            return copyDataSourceAndCacheWhilePaused(false, waitStart);
        });
        if (copy == null) {
            return;
        }
        final VirtualDataSource dataSourceCopy = flushIntoDataSourceCopy(copy);
        try {
            // Snapshot the copy to the target dir
            dataSourceBuilder.snapshot(outputDirectory, dataSourceCopy);
        } finally {
            // And delete the data source copy directory
            dataSourceCopy.close();
        }
    }

    /**
     * Writes a snapshot of the data source directly, without a copy, if the data source has exactly this
     * copy's data. It's the case when this is the oldest copy in the pipeline, so all older copies are flushed
     * to the data source or merged into this copy, and this copy's cache has no mutations, so no older copies
     * are merged into it and it has no changes of its own. The cache is checked explicitly: the copy's hash
     * doesn't tell, as the first copy of a map received in a reconnect is created with its hash set.
     *
     * <p>Must be called while the pipeline is paused, so that no other data source copy or snapshot is made
     * meanwhile, as the async snapshot in {@link #flush()} does the same on the pipeline thread.
     *
     * @param outputDirectory target snapshot directory
     * @return true if the snapshot is written, false if this copy's data must be written from a data source copy
     */
    private boolean snapshotDataSourceIfUpToDate(@NonNull final Path outputDirectory) {
        if (!pipeline.isOldestCopy(this)
                || !cache.isEmpty()
                || (metadata.getFirstLeafPath() != dataSource.getFirstLeafPath())
                || (metadata.getLastLeafPath() != dataSource.getLastLeafPath())) {
            return false;
        }
        final long start = System.currentTimeMillis();
        dataSourceBuilder.snapshot(outputDirectory, dataSource);
        logger.info(
                VIRTUAL_MERKLE_STATS.getMarker(),
                "Wrote a snapshot of {} from its data source without a copy in {} ms",
                getLabel(),
                System.currentTimeMillis() - start);
        return true;
    }

    /**
     * Initiates an asynchronous snapshot creation for this virtual map. Unlike {@link #createSnapshot(Path)},
     * this method does not block and instead returns a future that completes when the snapshot is written.
     *
     * <p>The snapshot will be created during the next flush operation. This method enables flushing
     * via {@link #enableFlush()} to ensure the snapshot is written. If the snapshot fails, the future is
     * completed exceptionally, and the failure is handled like a failed flush: the map is shut down.
     *
     * @param outputDirectory the target directory where the snapshot will be written
     * @return a {@link CompletableFuture} that completes when the snapshot has been successfully written
     *         to the specified directory
     */
    public CompletableFuture<Void> createSnapshotAsync(final @NonNull Path outputDirectory) {
        assert snapshotFuture.get() == null : "Async snapshot already in progress for this copy";
        snapshotTargetPath.set(outputDirectory);
        final CompletableFuture<Void> future = new CompletableFuture<>();
        snapshotFuture.set(future);
        enableFlush();
        return future;
    }

    /**
     * Creates a new virtual map from a snapshot
     * @param snapshotPath path to the snapshot directory
     * @param configuration virtual map configuration
     * @param dataSourceBuilderSupplier data source builder supplier
     * @return new virtual map instance
     */
    public static VirtualMap loadFromDirectory(
            @NonNull final Path snapshotPath,
            @NonNull final Configuration configuration,
            @NonNull Supplier<VirtualDataSourceBuilder> dataSourceBuilderSupplier) {
        VirtualMap virtualMap = new VirtualMap(dataSourceBuilderSupplier.get(), configuration, snapshotPath);
        virtualMap.fullLeafRehashIfNecessary();
        return virtualMap;
    }

    /**
     * Gets the number of elements in this map.
     *
     * @return The number of key/value pairs in the map.
     */
    public long size() {
        return metadata.getSize();
    }

    /**
     * Gets whether this map is empty.
     *
     * @return True if the map is empty
     */
    public boolean isEmpty() {
        return size() == 0;
    }

    /**
     * Metadata about the virtual map, including the first and last leaf paths.
     */
    public static final class Metadata {

        private long firstLeafPath;

        private long lastLeafPath;

        public Metadata() {
            this(VirtualDataSource.INVALID_PATH, VirtualDataSource.INVALID_PATH);
        }

        public Metadata(long firstLeafPath, long lastLeafPath) {
            setPaths(firstLeafPath, lastLeafPath);
        }

        public Metadata copy() {
            return new Metadata(firstLeafPath, lastLeafPath);
        }

        /**
         * @return the path of the very first leaf in the tree. Can be {@value MerklePathUtils#INVALID_PATH} if there are no leaves.
         */
        public long getFirstLeafPath() {
            return firstLeafPath;
        }

        /**
         * @return the path of the very last leaf in the tree. Can be {@value MerklePathUtils#INVALID_PATH} if there are no leaves.
         */
        public long getLastLeafPath() {
            return lastLeafPath;
        }

        /**
         * @return size of current range (number of leaves).
         */
        public long getSize() {
            if (getFirstLeafPath() == INVALID_PATH) {
                return 0;
            }

            return getLastLeafPath() - getFirstLeafPath() + 1;
        }

        /**
         * Determines if a given path refers to a leaf
         *
         * @param path the virtual path
         * @return {@code true} if the path is within the leaf range
         */
        public boolean isLeaf(final long path) {
            return (path >= firstLeafPath) && (path <= lastLeafPath) && (firstLeafPath != INVALID_PATH);
        }

        /**
         * Set the first leaf path.
         *
         * @param path The new path. Can be {@value MerklePathUtils#INVALID_PATH}, or positive. Cannot be 0 or any other negative value.
         * @throws IllegalArgumentException If the path is not valid
         */
        void setFirstLeafPath(final long path) {
            if (path < 1 && path != INVALID_PATH) {
                throw new IllegalArgumentException("The path must be positive, or INVALID_PATH, but was " + path);
            }
            if (path > lastLeafPath) {
                throw new IllegalArgumentException("The firstLeafPath must be less than or equal to the lastLeafPath");
            }
            firstLeafPath = path;
        }

        /**
         * Set the last leaf path.
         *
         * @param path The new path. Can be {@value MerklePathUtils#INVALID_PATH}, or positive. Cannot be 0 or any other negative value.
         * @throws IllegalArgumentException If the path is not valid
         */
        void setLastLeafPath(final long path) {
            if (path < 1 && path != INVALID_PATH) {
                throw new IllegalArgumentException("The path must be positive, or INVALID_PATH, but was " + path);
            }
            if (path < firstLeafPath && path != INVALID_PATH) {
                throw new IllegalArgumentException(
                        "The lastLeafPath must be greater than or equal to the firstLeafPath");
            }
            this.lastLeafPath = path;
        }

        void clear() {
            firstLeafPath = INVALID_PATH;
            lastLeafPath = INVALID_PATH;
        }

        void setPaths(final long firstLeafPath, final long lastLeafPath) {
            if (lastLeafPath == firstLeafPath) {
                if ((firstLeafPath != VirtualDataSource.INVALID_PATH) && (firstLeafPath != 1)) {
                    throw new IllegalArgumentException("Invalid paths: " + firstLeafPath + "/" + lastLeafPath);
                }
            } else if (lastLeafPath < firstLeafPath) {
                throw new IllegalArgumentException(
                        "The lastLeafPath must be greater than or equal to the firstLeafPath");
            }
            this.firstLeafPath = firstLeafPath;
            this.lastLeafPath = lastLeafPath;
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public String toString() {
            return new ToStringBuilder(this)
                    .append("firstLeafPath", firstLeafPath)
                    .append("lastLeafPath", lastLeafPath)
                    .append("size", getSize())
                    .toString();
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public boolean equals(Object o) {
            if (o == this) return true;
            if (o instanceof Metadata other) {
                return firstLeafPath == other.getFirstLeafPath() && lastLeafPath == other.getLastLeafPath();
            }
            return false;
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public int hashCode() {
            return Objects.hash(firstLeafPath, lastLeafPath);
        }
    }
}
