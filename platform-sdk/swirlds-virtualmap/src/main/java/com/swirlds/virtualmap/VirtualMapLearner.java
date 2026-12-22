// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap;

import static com.swirlds.logging.legacy.LogMarker.EXCEPTION;
import static com.swirlds.logging.legacy.LogMarker.RECONNECT;
import static java.util.Objects.requireNonNull;
import static org.hiero.base.concurrent.manager.AdHocThreadManager.getStaticThreadManager;

import com.swirlds.virtualmap.config.VirtualMapConfig;
import com.swirlds.virtualmap.config.VirtualMapLearnerSyncConfig;
import com.swirlds.virtualmap.datasource.DataSourceHashChunkPreloader;
import com.swirlds.virtualmap.datasource.VirtualDataSource;
import com.swirlds.virtualmap.datasource.VirtualDataSourceBuilder;
import com.swirlds.virtualmap.datasource.VirtualHashChunk;
import com.swirlds.virtualmap.datasource.VirtualLeafBytes;
import com.swirlds.virtualmap.internal.HashLeafFlusher;
import com.swirlds.virtualmap.internal.VirtualMapStatistics;
import com.swirlds.virtualmap.internal.hash.VirtualHasher;
import com.swirlds.virtualmap.internal.reconnect.ConcurrentBlockingIterator;
import com.swirlds.virtualmap.internal.reconnect.OldLeafReader;
import com.swirlds.virtualmap.internal.reconnect.ReconnectHashListener;
import com.swirlds.virtualmap.sync.LearnerTreeExchanger;
import com.swirlds.virtualmap.sync.MerkleSynchronizationException;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongConsumer;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hiero.base.concurrent.framework.config.CompositeThreadNameProvider;
import org.hiero.base.concurrent.framework.config.ThreadConfiguration;
import org.hiero.base.crypto.Hash;

/**
 * This class encapsulates all state and logic of the reconnect process on the learner side for a {@link VirtualMap}.
 *
 * <p>Lifecycle:
 * <ul>
 *     <li>Constructor {@link #VirtualMapLearner(VirtualMap, VirtualMapLearnerSyncConfig)}</li>
 *     <li>When synchronization starts, the teacher first sends its current leaf path range and triggers {@link #init(long, long, LongConsumer)}.</li>
 *     <li>On successful reconnect completion, the reconnect framework calls {@link #finish()} to finalize synchronization and return new {@link VirtualMap}.</li>
 *     <li>If reconnect fails before successful completion, the caller/reconnect orchestration code is responsible for aborting the reconnect attempt and cleaning up resources associated with the failed attempt via {@link #abortOnException()}.</li>
 * </ul>
 *
 * <p>No {@link VirtualMap} is created until {@link #finish()} is called during successful reconnect completion, at which point a fresh, fully
 * initialized {@link VirtualMap} is constructed from the reconnected state.
 *
 * <p>This class also handles leaves deletions For example,
 * if an internal node is received for a path from the teacher, but it was a leaf node on the learner, the
 * key (that corresponds to that leaf) needs to removed. Other cases are handled in a similar way.
 *
 * <p>One particular case is complicated. Assume the learner tree has a key K at path N, and the teacher has
 * the same key at path M, and M &lt; N, while at path N the teacher has a different key L. During reconnects the
 * path M is processed first. At this step, some old key is marked for removal. Some time later path N is
 * processed, and this time key K is marked for removal, but this is wrong as it's still a valid key, just at
 * a different path. To handle this case, during flushes we check all leaf candidates for removal, where in
 * the tree they are located. In the scenario above, when path M was processed, key location was changed from N
 * to M. Later during flush, key K is in the list of candidates to remove, but with path N (this is where it
 * was originally located in the learner tree). Since the path is different, the leaf will not be actually
 * removed from disk.
 */
public final class VirtualMapLearner {

    private static final Logger logger = LogManager.getLogger(VirtualMapLearner.class);

    // Dirty leaves waiting for the hasher. The buffer is a preallocated ring buffer: 2^20 slots take 8 MiB
    // with uncompressed references.
    private static final int MAX_RECONNECT_HASHING_BUFFER_SIZE = 1 << 20;

    // How long abortOnException() waits for a running flush before closing the data source. A single flush
    // normally takes a few seconds, but an abort may be caused by a slow disk
    private static final Duration FLUSHER_TERMINATION_TIMEOUT = Duration.ofMinutes(1);

    // ---- State captured from the original map at creation time ----

    private final VirtualDataSourceBuilder dataSourceBuilder;
    private final VirtualHasher hasher;
    private final VirtualMapConfig virtualMapConfig;
    private final VirtualMap.Metadata originalMetadata;
    private final RecordAccessor originalRecords;
    private final VirtualMapLearnerSyncConfig syncConfig;

    // ---- Reconnect-specific state ----

    private final VirtualDataSource dataSource;
    private final VirtualMapStatistics statistics;
    private final HashLeafFlusher reconnectFlusher;

    private final ConcurrentBlockingIterator<VirtualLeafBytes> reconnectIterator =
            new ConcurrentBlockingIterator<>(MAX_RECONNECT_HASHING_BUFFER_SIZE);

    /// Number of dirty leaves supplied to the hasher, per ID of the hash chunk that holds their hashes. An entry
    /// is removed once its chunk is flushed, see [#hashChunksFlushed(List)].
    private final Map<Long, Integer> dirtyLeavesPerHashChunk = new ConcurrentHashMap<>();

    /// Called with the number of dirty leaves that are stored to disk, with their hashes. Set in [#init]
    private volatile LongConsumer onLeavesStored;

    private volatile CompletableFuture<Hash> reconnectHashingFuture;
    private volatile FutureTask<Void> leafDeletionTask;

    /// Reads old leaves of the original state for received dirty leaves, see [#storeDirtyLeaf]. Null if the
    /// receiving threads read them, or before [#init]
    @Nullable
    private volatile OldLeafReader oldLeafReader;

    // Tracks current stage of the reconnect process
    private final AtomicReference<Stage> stage = new AtomicReference<>(Stage.NEW);

    // ---- Set after reconnect completes ----

    /** The final hash produced by the reconnect hashing process. Null for empty trees. */
    @Nullable
    private Hash finalHash;

    private enum Stage {
        NEW,
        INITIALIZING,
        INITIALIZED,
        FINISHING,
        FINISHED,
    }

    /**
     * Creates a new {@link VirtualMapLearner} from the learner's current (outdated) {@link VirtualMap}.
     *
     * <p> The original map is hashed eagerly here so that the teacher can inspect hashes during
     * the synchronization process to determine which nodes need to be transferred.
     *
     * <p> Some original map fields are remembered so they can be used to construct new {@link VirtualMap} at the end of reconnect process.
     * The original map's data source is shut down and an independent copy is created for the reconnect process,
     * which will be updated with new leaves and hashes as they are received from the teacher.
     *
     * <p> Creating the copy takes long for large maps, and it depends only on the original map, so a learner
     * may be created before the reconnect starts. If the reconnect never starts, {@link #abortOnException()}
     * must be called to close the copy.
     *
     * @param originalMap the learner's current virtual map; must not be {@code null}
     * @param syncConfig the learner sync configuration, for the flush interval (see
     *                   {@link VirtualMapLearnerSyncConfig#flushInterval()}) and the threads that read old
     *                   leaves (see {@link VirtualMapLearnerSyncConfig#numOldLeafReadThreads()})
     */
    public VirtualMapLearner(
            @NonNull final VirtualMap originalMap, @NonNull final VirtualMapLearnerSyncConfig syncConfig) {
        requireNonNull(originalMap, "originalMap must not be null");
        this.syncConfig = requireNonNull(syncConfig, "syncConfig must not be null");

        // Ensure the original map is hashed. Once hashed, all internal nodes are also hashed,
        // which is required for the reconnect process — the teacher uses these hashes to decide
        // whether to send the underlying nodes.
        originalMap.getHash();

        this.dataSourceBuilder = originalMap.getDataSourceBuilder();
        this.hasher = originalMap.getHasher();
        this.virtualMapConfig = originalMap.getVirtualMapConfig();
        this.statistics = originalMap.getStatistics();
        this.originalMetadata = originalMap.getMetadata();
        this.originalRecords = originalMap.getRecords();

        // Shut down background compaction on the original data source; it is no longer
        // needed because all data in that source only serves as a starting point for reconnect.
        originalMap.getDataSource().stopAndDisableBackgroundCompaction(true);

        // Create an independent copy of the data source that will be updated during reconnect.
        this.dataSource = originalMap.detachAsDataSourceCopy();
        this.dataSource.copyStatisticsFrom(originalMap.getDataSource());

        reconnectFlusher = new HashLeafFlusher(
                dataSource,
                syncConfig.flushInterval(),
                statistics,
                RECONNECT.getMarker(),
                true,
                this::hashChunksFlushed);
    }

    /**
     * @return the metadata representing the original, unmodified tree on the learner.
     */
    @NonNull
    public VirtualMap.Metadata getOriginalMetadata() {
        return originalMetadata;
    }

    /**
     * @return the configuration of the original map on the learner.
     */
    @NonNull
    public VirtualMapConfig getVirtualMapConfig() {
        return virtualMapConfig;
    }

    /**
     * Gets the hashes at consecutive paths in the original state, loading a hash chunk once for all the paths in
     * it. See {@link RecordAccessor#findHashes(long, int)}.
     *
     * @param firstPath the first node path
     * @param count the number of paths
     * @return the hashes in path order, null for a path without a hash
     */
    @NonNull
    public Hash[] findHashes(final long firstPath, final int count) {
        return originalRecords.findHashes(firstPath, count);
    }

    /**
     * Updates the stage of the reconnect process, ensuring that stage transitions happen in the expected order.
     *
     * @param expectedStage the expected current stage; if the actual stage does not match this, an exception is thrown
     * @param newStage the desired new stage to be set
     * @throws IllegalStateException if the actual current stage does not match the expected stage, indicating an incorrect sequence of operations
     */
    private void updateStage(@NonNull final Stage expectedStage, @NonNull final Stage newStage) {
        if (!stage.compareAndSet(expectedStage, newStage)) {
            throw new IllegalStateException("Reconnect stage is incorrect. expected=" + expectedStage + ", actual="
                    + stage.get() + ", desired=" + newStage);
        }
    }

    /**
     * Called when the teacher has sent the root response, establishing the first and last leaf
     * paths of the teacher tree. This initializes the reconnect state and flusher,
     * starts the background hashing thread, and starts a background thread to delete old leaves
     * that fall outside the new leaf path range.
     *
     * <p><b>Must</b> be called before any {@link #finish()} calls.
     *
     * @param firstLeafPath first leaf path in the teacher tree
     * @param lastLeafPath  last leaf path in the teacher tree
     * @param onLeavesStored called with the number of dirty leaves that are stored to disk together with their
     *                       hashes, on the thread that runs the flush. Every leaf passed to
     *                       {@link #dirtyLeafReceived(VirtualLeafBytes)} is reported once
     */
    public void init(final long firstLeafPath, final long lastLeafPath, @NonNull final LongConsumer onLeavesStored) {
        this.onLeavesStored = requireNonNull(onLeavesStored, "onLeavesStored must not be null");
        updateStage(Stage.NEW, Stage.INITIALIZING);

        logger.info(
                RECONNECT.getMarker(),
                "Init reconnect state: firstLeafPath: {} -> {}, lastLeafPath: {} -> {}",
                originalMetadata.getFirstLeafPath(),
                firstLeafPath,
                originalMetadata.getLastLeafPath(),
                lastLeafPath);

        reconnectFlusher.init(firstLeafPath, lastLeafPath);

        startOldLeafReader();
        startLeafDeletionThread(firstLeafPath, lastLeafPath);
        startReconnectHashingThread(firstLeafPath, lastLeafPath);

        updateStage(Stage.INITIALIZING, Stage.INITIALIZED);
    }

    /**
     * Order-independent half of dirty-leaf handling: stale-key delete tracking and the leaf store.
     * Both go through the thread-safe {@link HashLeafFlusher} (never the single-threaded
     * hashing pipeline) and tolerate out-of-order calls, so this may be called eagerly from any
     * receiver thread the moment a leaf arrives, in parallel. The companion ordered half is
     * {@link #dirtyLeafReceived(VirtualLeafBytes)}.
     *
     * <p>Finding a stale key needs the old leaf at the same path, which is usually read from disk. Unless
     * {@link VirtualMapLearnerSyncConfig#numOldLeafReadThreads()} is 0, it's read on a separate thread, and this
     * method only waits, if too many reads are queued. The old key is deleted only if it's still at the old path
     * when the deletion is flushed (see {@link HashLeafFlusher#deleteLeaf(VirtualLeafBytes)}), so the deletion
     * may be flushed before or after the new leaf, and {@link #finish()} waits for all reads.
     *
     * @param leaf the leaf record received from the teacher; must not be null
     * @throws MerkleSynchronizationException if an earlier old leaf read failed, or if the current thread is
     *     interrupted while waiting
     */
    public void storeDirtyLeaf(@NonNull final VirtualLeafBytes<?> leaf) {
        assert stage.get() == Stage.INITIALIZED : "reconnect is not initialized yet";
        final OldLeafReader reader = oldLeafReader;
        if (reader == null) {
            checkOldLeafToBeDeleted(leaf);
        } else if (originalMetadata.isLeaf(leaf.path())) {
            // Skips queueing a read for a path that has no old leaf
            reader.submit(leaf);
        }
        reconnectFlusher.updateLeaf(leaf);
    }

    /**
     * Ordered half of dirty-leaf handling: feeds the leaf into the background hashing pipeline. The
     * hasher requires leaves in ascending path order, so this MUST be called in the traversal
     * (anticipated-leaf-path) FIFO order, by a single thread. May block if the hashing thread is
     * slower than the incoming data rate. The companion order-independent half is
     * {@link #storeDirtyLeaf(VirtualLeafBytes)}.
     *
     * @param leaf the leaf record received from the teacher; must not be null
     */
    public void dirtyLeafReceived(@NonNull final VirtualLeafBytes<?> leaf) {
        // Counted before it's supplied, so its hash chunk can't be flushed before it's counted
        dirtyLeavesPerHashChunk.merge(
                VirtualHashChunk.pathToChunkId(leaf.path(), dataSource.getHashChunkHeight()), 1, Integer::sum);
        try {
            reconnectIterator.supply(leaf);
        } catch (final MerkleSynchronizationException e) {
            throw e;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new MerkleSynchronizationException(
                    "Interrupted while waiting to supply a new leaf to the hashing iterator buffer", e);
        } catch (final Exception e) {
            throw new MerkleSynchronizationException("Failed to handle a leaf during reconnect on the learner", e);
        }
    }

    // Called by the flusher, once the given hash chunks are written. The dirty leaves in these chunks are usually
    // written too: a receiver gives a leaf to the flusher right after it publishes the response, so the leaf
    // usually reaches the flusher before its hash chunk does. If the receiver is slower than the applier and the
    // hasher, for example when it's blocked on the flusher's backpressure, the leaf goes to a later flush, and it's
    // reported as stored a flush early. The leaf is still bounded by the flusher's backpressure then
    private void hashChunksFlushed(@NonNull final List<VirtualHashChunk> chunks) {
        long storedLeaves = 0;
        for (final VirtualHashChunk chunk : chunks) {
            final Integer leaves = dirtyLeavesPerHashChunk.remove(chunk.getChunkId());
            if (leaves != null) {
                storedLeaves += leaves;
            }
        }
        final LongConsumer callback = onLeavesStored;
        if ((storedLeaves > 0) && (callback != null)) {
            callback.accept(storedLeaves);
        }
    }

    /// Returns the height of the hash chunks of the reconnected tree. A hash chunk of height `h` holds the hashes
    /// of at most `2^h` leaves.
    ///
    /// @return the hash chunk height
    public int getHashChunkHeight() {
        return dataSource.getHashChunkHeight();
    }

    /**
     * @return the number of dirty leaves supplied to the hashing pipeline but not yet consumed by the hasher
     */
    public int getHashingBufferSize() {
        return reconnectIterator.size();
    }

    /**
     * @return a short human-readable summary of the reconnect flusher state, for reconnect status logs
     */
    @NonNull
    public String getFlusherStatus() {
        return reconnectFlusher.getStatus();
    }

    /**
     * @return a short human-readable summary of the threads that read old leaves, see
     *     {@link #storeDirtyLeaf(VirtualLeafBytes)}, for reconnect status logs
     */
    @NonNull
    public String getOldLeafReaderStatus() {
        final OldLeafReader reader = oldLeafReader;
        return (reader != null) ? reader.getStatus() : "off";
    }

    /**
     * Deletes an old leaf, if the new leaf node is in the same path position and leaf keys are different.
     *
     * @param newLeaf new leaf to be checked if
     */
    private void checkOldLeafToBeDeleted(@NonNull final VirtualLeafBytes<?> newLeaf) {
        final VirtualLeafBytes<?> oldRecord = originalRecords.findLeafRecord(newLeaf.path());
        if ((oldRecord != null) && !newLeaf.keyBytes().equals(oldRecord.keyBytes())) {
            reconnectFlusher.deleteLeaf(oldRecord);
        }
    }

    /**
     * Signals that all nodes have been received from the teacher, then finalizes the reconnect
     * process. Waits for hashing to complete and creates the fully initialized {@link VirtualMap}.
     *
     * <p>This method is called automatically when the {@link LearnerTreeExchanger} is closed.
     *
     * @return synchronized virtual map
     * @throws MerkleSynchronizationException if hashing fails or if the calling thread is interrupted
     */
    public VirtualMap finish() {
        updateStage(Stage.INITIALIZED, Stage.FINISHING);

        logger.info(RECONNECT.getMarker(), "Finalizing learner reconnect");

        reconnectIterator.close();
        waitForLeafDeletionToComplete();
        waitForOldLeafReadsToComplete();
        waitForHashingToComplete();
        reconnectFlusher.finish();

        VirtualMap virtualMap =
                new VirtualMap(virtualMapConfig, dataSourceBuilder, dataSource, statistics, hasher, finalHash);

        updateStage(Stage.FINISHING, Stage.FINISHED);
        logger.info(RECONNECT.getMarker(), "Learner reconnect complete");

        return virtualMap;
    }

    /**
     * Check if old leaves before new first leaf path have to be deleted.
     *
     * <p>If the old learner tree contained fewer elements than the new tree from the teacher, all leaves
     * from the old {@code firstLeafPath} inclusive to the new {@code firstLeafPath} exclusive are
     * marked for deletion.
     */
    private void deleteOldLeavesBeforeNewFirstLeafPath(final long newFirstLeafPath) {
        final long oldFirstLeafPath = originalMetadata.getFirstLeafPath();

        // no-op if new first leaf path is less or equal to old first leaf path
        if (originalMetadata.getLastLeafPath() > 0 && oldFirstLeafPath < newFirstLeafPath) {
            final long limit = Long.min(newFirstLeafPath, originalMetadata.getLastLeafPath() + 1);

            logger.info(
                    RECONNECT.getMarker(),
                    "Starting deleting {} nodes from oldFirstLeafPath={} to {} exclusive.",
                    (limit - oldFirstLeafPath),
                    oldFirstLeafPath,
                    limit);

            for (long path = oldFirstLeafPath; path < limit; path++) {
                if (Thread.currentThread().isInterrupted()) {
                    logger.info(RECONNECT.getMarker(), "Leaf deletion interrupted before newFirstLeafPath");
                    return;
                }
                final VirtualLeafBytes<?> oldRecord = originalRecords.findLeafRecord(path);
                assert oldRecord != null : "Cannot find an old leaf record at path " + path;
                reconnectFlusher.deleteLeaf(oldRecord);
            }

            logger.info(
                    RECONNECT.getMarker(),
                    "Finished deleting nodes from oldFirstLeafPath={} to {} exclusive",
                    oldFirstLeafPath,
                    limit);
        } else {
            logger.info(RECONNECT.getMarker(), "No nodes to delete before newFirstLeafPath={}", newFirstLeafPath);
        }
    }

    /**
     * Check if old leaves after new last leaf path have to be deleted and delete them.
     */
    private void deleteOldLeavesAfterNewLastLeafPath(final long newLastLeafPath) {
        final long oldLastLeafPath = originalMetadata.getLastLeafPath();

        // No-op if new last leaf path is greater or equal to old last leaf path
        if (newLastLeafPath < oldLastLeafPath) {
            // if new state is empty (newLastLeafPath = -1) or new last leaf path is less than old first leaf path,
            // we delete all old leaves, otherwise we delete old leaves from new last leaf path + 1 to old last leaf
            // path.
            final long firstOldPathToDelete = Long.max(originalMetadata.getFirstLeafPath(), newLastLeafPath + 1);

            logger.info(
                    RECONNECT.getMarker(),
                    "Starting deleting {} nodes from firstOldPathToDelete={} to oldLastLeafPath={} inclusive.",
                    (oldLastLeafPath - firstOldPathToDelete + 1),
                    firstOldPathToDelete,
                    oldLastLeafPath);

            for (long p = firstOldPathToDelete; p <= oldLastLeafPath; p++) {
                if (Thread.currentThread().isInterrupted()) {
                    logger.info(RECONNECT.getMarker(), "Leaf deletion interrupted after newLastLeafPath");
                    return;
                }
                final VirtualLeafBytes<?> oldExtraLeafRecord = originalRecords.findLeafRecord(p);
                assert oldExtraLeafRecord != null;
                reconnectFlusher.deleteLeaf(oldExtraLeafRecord);
            }
            logger.info(
                    RECONNECT.getMarker(),
                    "Finished deleting nodes from firstOldStalePath={} to oldLastLeafPath={} inclusive",
                    firstOldPathToDelete,
                    oldLastLeafPath);
        } else {
            logger.info(RECONNECT.getMarker(), "No nodes to delete after newLastLeafPath={}", newLastLeafPath);
        }
    }

    /**
     * Starts the threads that read old leaves for {@link #storeDirtyLeaf(VirtualLeafBytes)}, unless
     * {@link VirtualMapLearnerSyncConfig#numOldLeafReadThreads()} is 0.
     */
    private void startOldLeafReader() {
        final int oldLeafThreads = syncConfig.numOldLeafReadThreads();
        if (oldLeafThreads > 0) {
            oldLeafReader = new OldLeafReader(oldLeafThreads, this::checkOldLeafToBeDeleted);
        }
        logger.info(RECONNECT.getMarker(), "Old leaf read threads: {}", oldLeafThreads);
    }

    /**
     * Waits for all old leaf reads started by {@link #storeDirtyLeaf(VirtualLeafBytes)}, so that the leaves to
     * delete are passed to the flusher before {@link HashLeafFlusher#finish()}, and stops the readers. Called by
     * {@link #finish()}, after all leaves are received.
     */
    private void waitForOldLeafReadsToComplete() {
        final OldLeafReader reader = oldLeafReader;
        if (reader != null) {
            reader.awaitAll();
            logger.info(RECONNECT.getMarker(), "Old leaf reads completed: {}", reader.getStatus());
        }
    }

    /**
     * Starts the background hashing thread for the reconnect tree.
     * Must be called after the root response has been received from the teacher (i.e., after
     * first and last leaf paths are known).
     *
     * @param firstLeafPath first leaf path in the reconnected tree
     * @param lastLeafPath  last leaf path in the reconnected tree
     */
    private void startReconnectHashingThread(final long firstLeafPath, final long lastLeafPath) {
        final DataSourceHashChunkPreloader hashChunkPreloader = new DataSourceHashChunkPreloader(dataSource);
        final ReconnectHashListener hashListener = new ReconnectHashListener(reconnectFlusher, hashChunkPreloader);

        reconnectHashingFuture = hasher.hashAsync(
                        dataSource.getHashChunkHeight(),
                        hashChunkPreloader,
                        reconnectIterator,
                        firstLeafPath,
                        lastLeafPath,
                        hashListener)
                .exceptionally(throwable -> {
                    // close iterator to fail fast
                    reconnectIterator.close();
                    throw new MerkleSynchronizationException(throwable);
                });

        logger.info(RECONNECT.getMarker(), "Reconnect hashing thread started");
    }

    /**
     * Waits for hashing to complete, then creates the fully initialized {@link VirtualMap}.
     * Called by {@link #finish()} after all nodes have been signalled as received.
     */
    private void waitForHashingToComplete() {
        CompletableFuture<Hash> hashingFuture = reconnectHashingFuture;
        if (hashingFuture == null) {
            logger.warn(RECONNECT.getMarker(), "Hashing thread was never started");
            return;
        }

        try {
            logger.info(RECONNECT.getMarker(), "Waiting for reconnect hashing to complete");
            finalHash = hashingFuture.get();
            logger.info(RECONNECT.getMarker(), "Reconnect hashing completed");
        } catch (final ExecutionException e) {
            if (e.getCause() instanceof MerkleSynchronizationException mex) {
                throw mex;
            } else {
                throw new MerkleSynchronizationException(e);
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new MerkleSynchronizationException(e);
        }
    }

    /**
     * Starts a background thread that deletes old leaves falling outside the new leaf path range.
     * Runs both {@link #deleteOldLeavesBeforeNewFirstLeafPath(long)} and
     * {@link #deleteOldLeavesAfterNewLastLeafPath(long)} sequentially. The result (or any exception)
     * is captured by {@link #leafDeletionTask} and can be retrieved via its {@code get()} method.
     */
    private void startLeafDeletionThread(long newFirstLeafPath, long newLastLeafPath) {
        leafDeletionTask = new FutureTask<>(() -> {
            deleteOldLeavesBeforeNewFirstLeafPath(newFirstLeafPath);
            deleteOldLeavesAfterNewLastLeafPath(newLastLeafPath);
            return null;
        });

        new ThreadConfiguration(getStaticThreadManager())
                .setSingleThreadName(CompositeThreadNameProvider.create("virtualmap", "leaf-deleter"))
                .setRunnable(leafDeletionTask)
                .setExceptionHandler((_, exception) ->
                        logger.error(EXCEPTION.getMarker(), "Failed to delete old leaves during reconnect", exception))
                .build()
                .start();

        logger.info(RECONNECT.getMarker(), "Reconnect leaf deletion thread started");
    }

    /**
     * Waits for the background leaf-deletion thread to complete.
     * Called by {@link #finish()} before {@link HashLeafFlusher#finish()}.
     */
    private void waitForLeafDeletionToComplete() {
        if (leafDeletionTask == null) {
            logger.warn(RECONNECT.getMarker(), "Leaf deletion thread was never started");
            return;
        }

        try {
            logger.info(RECONNECT.getMarker(), "Waiting for reconnect leaf deletion to complete");
            leafDeletionTask.get();
            logger.info(RECONNECT.getMarker(), "Reconnect leaf deletion completed");
        } catch (final CancellationException e) {
            // Reached only when abortOnException() cancelled the task before finish() waited for it
            logger.debug(RECONNECT.getMarker(), "Reconnect leaf deletion was cancelled", e);
        } catch (final ExecutionException e) {
            throw new MerkleSynchronizationException(e);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new MerkleSynchronizationException(e);
        }
    }

    // ---- Post-reconnect access ----

    /**
     * Destroy current reconnect state by closing iterator and datasource.
     * Must be called in case of any reconnect exception and suppresses any exception thrown during closing resources
     * to preserve caller exception propagation.
     */
    public void abortOnException() {
        logger.info(RECONNECT.getMarker(), "Aborting reconnect and cleaning up resources");

        // Release threads blocked on flusher backpressure, and stop the flusher thread. The hashing thread isn't
        // interrupted by cancelling its future, so without this it would wait till the running flush completes
        reconnectFlusher.cancel();
        reconnectIterator.close();
        final OldLeafReader reader = oldLeafReader;
        if (reader != null) {
            // Queued reads are skipped. Running reads complete, or fail on the cancelled flusher
            reader.close();
        }
        if (leafDeletionTask != null) {
            leafDeletionTask.cancel(true);
        }
        if (reconnectHashingFuture != null) {
            reconnectHashingFuture.cancel(true);
        }
        // A flush that is already running isn't stopped by cancel(), and it must not write to the data source
        // while it's being closed below. The wait is bounded by a single flush
        try {
            if (!reconnectFlusher.awaitTermination(FLUSHER_TERMINATION_TIMEOUT)) {
                logger.warn(
                        RECONNECT.getMarker(),
                        "Reconnect flush didn't complete in {}, closing the data source anyway",
                        FLUSHER_TERMINATION_TIMEOUT);
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            logger.warn(RECONNECT.getMarker(), "Interrupted while waiting for reconnect flush to complete", e);
        }
        try {
            dataSource.close();
        } catch (final Exception e) {
            logger.error(EXCEPTION.getMarker(), "Failed to close reconnect data source during abort", e);
            // ignore exception to preserve caller exception propagation
        }
    }
}
