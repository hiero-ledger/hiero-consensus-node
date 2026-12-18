// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.blocks.impl;

import static com.hedera.hapi.block.stream.output.StateIdentifier.STATE_ID_BLOCK_STREAM_INFO;
import static com.hedera.hapi.node.base.BlockHashAlgorithm.SHA2_256;
import static com.hedera.hapi.node.base.BlockHashAlgorithm.SHA2_384;
import static com.hedera.hapi.util.HapiUtils.asInstant;
import static com.hedera.hapi.util.HapiUtils.asTimestamp;
import static com.hedera.node.app.blocks.BlockHashSigner.Request.SUCCINCT_SIGNATURE;
import static com.hedera.node.app.blocks.BlockStreamManager.PendingWork.GENESIS_WORK;
import static com.hedera.node.app.blocks.BlockStreamManager.PendingWork.NONE;
import static com.hedera.node.app.blocks.BlockStreamManager.PendingWork.POST_UPGRADE_WORK;
import static com.hedera.node.app.blocks.impl.streaming.FileBlockItemWriter.blockDirFor;
import static com.hedera.node.app.blocks.impl.streaming.FileBlockItemWriter.cleanUpPendingBlock;
import static com.hedera.node.app.blocks.impl.streaming.FileBlockItemWriter.loadContiguousPendingBlocks;
import static com.hedera.node.app.blocks.schemas.V0560BlockStreamSchema.BLOCK_STREAM_INFO_STATE_ID;
import static com.hedera.node.app.quiescence.TctProbe.blockStreamInfoFrom;
import static com.hedera.node.app.records.BlockRecordService.EPOCH;
import static com.hedera.node.app.records.impl.BlockRecordInfoUtils.RECORD_HASH_SIZE;
import static com.hedera.node.app.records.schemas.V0490BlockRecordSchema.BLOCKS_STATE_ID;
import static com.hedera.node.app.workflows.handle.HandleWorkflow.ALERT_MESSAGE;
import static com.hedera.node.config.types.StreamMode.BLOCKS;
import static com.hedera.node.config.types.StreamMode.BOTH;
import static java.util.Objects.requireNonNull;
import static org.hiero.consensus.main.model.QuiescenceCommand.QUIESCE;
import static org.hiero.consensus.platformstate.PlatformStateUtils.creationSemanticVersionOf;

import com.google.common.annotations.VisibleForTesting;
import com.hedera.hapi.block.stream.Block;
import com.hedera.hapi.block.stream.BlockItem;
import com.hedera.hapi.block.stream.BlockProof;
import com.hedera.hapi.block.stream.StateProof;
import com.hedera.hapi.block.stream.TssSignedBlockProof;
import com.hedera.hapi.block.stream.output.BlockHeader;
import com.hedera.hapi.block.stream.output.SingletonUpdateChange;
import com.hedera.hapi.block.stream.output.StateChange;
import com.hedera.hapi.block.stream.output.StateChanges;
import com.hedera.hapi.node.base.BlockHashAlgorithm;
import com.hedera.hapi.node.base.SemanticVersion;
import com.hedera.hapi.node.base.Timestamp;
import com.hedera.hapi.node.state.blockrecords.BlockInfo;
import com.hedera.hapi.node.state.blockstream.BlockStreamInfo;
import com.hedera.hapi.node.state.history.ChainOfTrustProof;
import com.hedera.hapi.node.state.history.HintsKeyWitness;
import com.hedera.hapi.platform.state.PlatformState;
import com.hedera.node.app.blocks.BlockHashSigner;
import com.hedera.node.app.blocks.BlockItemWriter;
import com.hedera.node.app.blocks.BlockStreamManager;
import com.hedera.node.app.blocks.BlockStreamService;
import com.hedera.node.app.blocks.InitialStateHash;
import com.hedera.node.app.blocks.impl.streaming.FileBlockItemWriter.OnDiskPendingBlock;
import com.hedera.node.app.blocks.impl.streaming.obs.BlockStreamingObs;
import com.hedera.node.app.hapi.utils.CommonUtils;
import com.hedera.node.app.hints.HintsLibrary;
import com.hedera.node.app.hints.impl.HintsContext;
import com.hedera.node.app.history.impl.HintsKeyWitnessVerifier;
import com.hedera.node.app.info.DiskStartupNetworks;
import com.hedera.node.app.info.DiskStartupNetworks.InfoType;
import com.hedera.node.app.quiescence.QuiescedHeartbeat;
import com.hedera.node.app.quiescence.QuiescenceController;
import com.hedera.node.app.quiescence.TctProbe;
import com.hedera.node.app.records.BlockRecordService;
import com.hedera.node.app.state.BlockProvenStateAccessor;
import com.hedera.node.app.store.ReadableStoreFactoryImpl;
import com.hedera.node.config.ConfigProvider;
import com.hedera.node.config.data.BlockRecordStreamConfig;
import com.hedera.node.config.data.BlockStreamConfig;
import com.hedera.node.config.data.ClprConfig;
import com.hedera.node.config.data.NetworkAdminConfig;
import com.hedera.node.config.data.QuiescenceConfig;
import com.hedera.node.config.data.StakingConfig;
import com.hedera.node.config.data.TssConfig;
import com.hedera.node.config.data.VersionConfig;
import com.hedera.node.config.types.DiskNetworkExport;
import com.hedera.node.config.types.PreferredSignerSetMode;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.config.api.Configuration;
import com.swirlds.metrics.api.Counter;
import com.swirlds.metrics.api.LongGauge;
import com.swirlds.metrics.api.Metrics;
import com.swirlds.platform.system.Platform;
import com.swirlds.platform.system.state.notifications.StateHashedNotification;
import com.swirlds.state.State;
import com.swirlds.state.spi.CommittableWritableStates;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import javax.inject.Inject;
import javax.inject.Singleton;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hiero.base.concurrent.AbstractTask;
import org.hiero.base.crypto.DigestType;
import org.hiero.base.crypto.Hash;
import org.hiero.consensus.main.model.ConsensusEvent;
import org.hiero.consensus.main.model.QuiescenceCommand;
import org.hiero.consensus.main.model.Round;
import org.hiero.consensus.platformstate.PlatformStateService;
import org.hiero.consensus.platformstate.ReadablePlatformStateStore;
import org.hiero.consensus.platformstate.V0540PlatformStateSchema;

@Singleton
public class BlockStreamManagerImpl implements BlockStreamManager {
    private static final Logger log = LogManager.getLogger(BlockStreamManagerImpl.class);

    private static final long NO_BLOCK_SIGNING_REQUESTED = -1L;
    /**
     * With this many blocks awaiting proof, the signer must stop holding back available signatures.
     */
    private static final int PENDING_PROOFS_TO_RELEASE_HELD_SIGNATURES = 3;

    private final int roundsPerBlock;
    private final Duration blockPeriod;
    private final boolean blockSizeCircuitBreakerApplicable;
    private final boolean maxBlockSizeThrottleApplicable;
    private final BlockHashSigner blockHashSigner;
    private final SemanticVersion version;
    private final SemanticVersion hapiVersion;
    private final ForkJoinPool executor;
    private final String diskNetworkExportFile;
    private final DiskNetworkExport diskNetworkExport;
    private final boolean diskNetworkExportTss;
    private final ConfigProvider configProvider;
    private final Supplier<BlockItemWriter> writerSupplier;
    private final BoundaryStateChangeListener boundaryStateChangeListener;

    @Nullable
    private final BlockProvenStateAccessor blockProvenStateAccessor;

    private final Lifecycle lifecycle;
    private final BlockHashManager blockHashManager;
    private final RunningHashManager runningHashManager;
    private final Platform platform;
    private final QuiescenceController quiescenceController;
    private final QuiescedHeartbeat quiescedHeartbeat;

    // The status of pending work
    private PendingWork pendingWork = NONE;
    // The last time at which interval-based processing was done
    private Instant lastIntervalProcessTime = Instant.EPOCH;
    // The last consensus time for a top-level transaction; since only top-level transactions
    // can trigger stake period side effects, it is important to distinguish this from the
    // last-used consensus time for _any_ transaction (which might be children)
    private Instant lastTopLevelTime = Instant.EPOCH;
    // All this state is scoped to producing the current block
    private long blockNumber;
    private int eventIndex = 0;
    private final Map<Hash, Integer> eventIndexInBlock = new ConcurrentHashMap<>();
    private final AtomicReference<QuiescenceCommand> lastQuiescenceCommand = new AtomicReference<>();
    // The last non-empty (i.e., not skipped) round number that will eventually get a start-of-state hash
    private Bytes lastBlockHash;
    // Cutover only: carries over the final original record hash until `startBlock()` is called for the first time. This
    // should always be null except during cutover's gap between `init()` and the first call to `startBlock()`
    private Bytes cutoverTrailingBlockHash;
    private long lastRoundOfPrevBlock;
    // A block's starting timestamp is defined as the consensus timestamp of the round's first transaction
    private Timestamp blockTimestamp;
    private Instant consensusTimeCurrentRound;
    private Timestamp lastUsedTime;
    private BlockItemWriter writer;
    // The circuit-breaker size configuration snapshot for the current block.
    private boolean blockSizeCircuitBreakerEnabled;
    private long maxBlockSizeBytes;
    private long maxBlockExecutionSizeBytes;
    // The canonical serialized size of all items accepted into the current block, excluding its asynchronous proof.
    private long currentBlockSizeBytes;
    // Once open, no more output from savepoint stacks is accepted until the next block starts. Only ever engages
    // in StreamMode.BOTH (preview block stream); see blockSizeCircuitBreakerApplicable.
    private boolean savepointOutputSuppressed;
    // Independent of the circuit breaker above: in StreamMode.BLOCKS (canonical), tracks the same running size
    // against the maxBlockExecutionSizeBytes limit, but never suppresses output — HandleWorkflow consults
    // hasReachedMaxBlockSize() to reject further submitted and scheduled transactions with normal consensus throttle
    // fees instead.
    // Separate state from the circuit breaker so other consumers of isSavepointOutputSuppressed()
    // (e.g. trace-data serialization)
    // are unaffected by this StreamMode.BLOCKS-only mechanism.
    private boolean maxBlockSizeThrottleEnabled;
    private long currentThrottleBlockSizeBytes;
    private boolean maxBlockSizeReached;

    // Trailing-hash transition logging. We emit a decoded, human-readable dump of both trailing windows
    // (trailingBlockHashes and trailingOutputHashes) at the two moments their layout changes: the block digest
    // transition (e.g. SHA-384 -> SHA-256) and the block-stream cutover. Each moment is logged twice — a BEFORE
    // snapshot (the window entering the transition block) and an AFTER snapshot (the window entering the next
    // block, i.e. after the transition block committed) — so operators and tests can verify the exact values on
    // both sides. The digest length of the previous block, seeded from state on the first block so a transition
    // that coincides with a restart is still detected; -1 until seeded.
    private int previousDigestLength = -1;
    // When non-null, the next block start emits the AFTER snapshot for this transition label.
    private String pendingTransitionLabel;

    // Block merkle subtrees and leaves
    private IncrementalStreamingHasher previousBlockHashes;
    private IncrementalStreamingHasher consensusHeaderHasher;
    private IncrementalStreamingHasher inputTreeHasher;
    private IncrementalStreamingHasher outputTreeHasher;
    private IncrementalStreamingHasher stateChangesHasher;
    private IncrementalStreamingHasher traceDataHasher;

    private BlockStreamManagerTask worker;
    private final boolean hintsEnabled;
    private final boolean quiescenceEnabled;

    /**
     * Blocks awaiting proof via ledger signature on their block hash (or a subsequent block hash).
     */
    private final Queue<PendingBlock> pendingBlocks = new ConcurrentLinkedQueue<>();
    /**
     * The number of blocks awaiting proof via ledger signature on their block hash (or a subsequent block hash).
     */
    private final AtomicInteger pendingBlockProofCount = new AtomicInteger(0);

    /**
     * One-shot transition flag: flips {@code false → true} the first time
     * {@link #finishProofWithSignature} embeds a WRAPS recursive proof into a block signature.
     * After that block, captured cross-network state proofs reference WRAPS-carrying state and
     * peer ledgers' {@code NativeTssVerifier.verifyTss} accepts them. Logged exactly once for
     * test-harness use (see {@code MultiNetworkExtension.awaitWrapsSyncPoint}).
     */
    private final AtomicBoolean wrapsProofMaterialized = new AtomicBoolean(false);
    /**
     * Guards the future returned to callers waiting for all pending block proofs to complete.
     */
    private final Object pendingBlockProofsFutureLock = new Object();
    /**
     * A future that completes when there are no blocks awaiting proof.
     */
    @Nullable
    private CompletableFuture<Void> pendingBlockProofsFuture = null;
    /**
     * Whether the current pending block proofs future has been requested by a caller.
     */
    private boolean pendingBlockProofsFutureRequested = false;
    /**
     * Guards the latest block signing submission future.
     */
    private final Object latestBlockSigningFutureLock = new Object();
    /**
     * The latest block number for which this node has requested signing.
     */
    private long latestBlockSigningBlockNumber = NO_BLOCK_SIGNING_REQUESTED;
    /**
     * A future that completes to the latest requested block number when this node submits its partial signature.
     */
    @NonNull
    private CompletableFuture<Long> latestBlockSigningFuture =
            CompletableFuture.completedFuture(NO_BLOCK_SIGNING_REQUESTED);
    /**
     * Futures that resolve when the end-of-round state hash is available for a given round number.
     */
    private final Map<Long, CompletableFuture<Bytes>> endRoundStateHashes = new ConcurrentHashMap<>();

    /**
     * Set on any thread when the platform reaches CATASTROPHIC_FAILURE; read on the handler thread to stop the
     * block stream and trigger the one-shot triage flush at the next round boundary.
     */
    private volatile boolean fatalShutdownRequested = false;

    private volatile boolean roundInProgress = false;
    /**
     * Completed once the triage flush has run (by the handler thread, or by the status-thread fallback in
     * {@link #awaitFatalShutdown}). Pre-allocated and never reassigned; {@code isDone()} (checked under
     * {@link #fatalShutdownLock}) is the one-shot done-guard.
     */
    private final CompletableFuture<Void> fatalShutdownFuture = new CompletableFuture<>();
    /**
     * Guards the one-shot triage flush so its body runs at most once and completes {@link #fatalShutdownFuture}
     * exactly once across the handler thread and the status-thread fallback.
     */
    private final Object fatalShutdownLock = new Object();
    /**
     * Contents files ({@code .pnd.gz}/{@code .open.gz}) written by the triage flush, for staging by the ISS-block
     * capture pipeline. Written under the flush locks; read after {@link #awaitFatalShutdown}. Thread-safe for the
     * lock-free read.
     */
    private final List<Path> flushedTriageBlockFiles = new CopyOnWriteArrayList<>();

    /**
     * False until the node has tried to recover any blocks pending TSS signature still on disk.
     */
    private boolean hasCheckedForPendingBlocks = false;
    /**
     * The counter for the number of blocks closed with indirect proofs.
     */
    private final Counter indirectProofCounter;
    /**
     * Counts proofs written with a hinTS signature from the same signer set as the previously written proof, which a
     * verifier can check without authenticating another aggregate public key.
     */
    private final Counter signerSetReusedCounter;
    /**
     * Counts proofs written with a hinTS signature from a different signer set than the previously written proof.
     */
    private final Counter signerSetChangedCounter;
    /**
     * The verification key and signer set identity of the last proof written with a hinTS signature, if any.
     */
    @Nullable
    private Bytes lastProofSignerSet;

    private final BlockStreamingObs streamingObs;

    private final Counter blockSizeCircuitBreakerTripsCounter;
    private final Counter maxBlockSizeThrottleTripsCounter;
    private final Counter maxBlockSizeThrottleRejectionsCounter;
    private final Counter maxBlockSizeThrottleRejectedBytesCounter;
    private final Counter maxBlockSizeThrottleScheduledRejectionsCounter;
    private final Counter maxBlockSizeThrottleScheduledRejectedBytesCounter;
    private final Counter signedTxnsInSizeLimitedBlocksCounter;
    private final LongGauge bytesAtMaxBlockSizeCutoffGauge;

    @Inject
    public BlockStreamManagerImpl(
            @NonNull final BlockHashSigner blockHashSigner,
            @NonNull final Supplier<BlockItemWriter> writerSupplier,
            @NonNull final ExecutorService executor,
            @NonNull final ConfigProvider configProvider,
            @NonNull final BoundaryStateChangeListener boundaryStateChangeListener,
            @NonNull final Platform platform,
            @NonNull final QuiescenceController quiescenceController,
            @NonNull final InitialStateHash initialStateHash,
            @NonNull final SemanticVersion version,
            @NonNull final Lifecycle lifecycle,
            @NonNull final QuiescedHeartbeat quiescedHeartbeat,
            @NonNull final Metrics metrics,
            @Nullable final BlockProvenStateAccessor blockProvenStateAccessor,
            @NonNull final BlockStreamingObs streamingObs) {
        this.blockHashSigner = requireNonNull(blockHashSigner);
        this.platform = requireNonNull(platform);
        this.quiescenceController = requireNonNull(quiescenceController);
        this.version = requireNonNull(version);
        this.writerSupplier = requireNonNull(writerSupplier);
        this.executor = (ForkJoinPool) requireNonNull(executor);
        this.boundaryStateChangeListener = requireNonNull(boundaryStateChangeListener);
        this.lifecycle = requireNonNull(lifecycle);
        this.configProvider = requireNonNull(configProvider);
        this.quiescedHeartbeat = requireNonNull(quiescedHeartbeat);
        this.blockProvenStateAccessor = blockProvenStateAccessor;
        final var config = configProvider.getConfiguration();
        this.hintsEnabled = config.getConfigData(TssConfig.class).hintsEnabled();
        this.quiescenceEnabled = config.getConfigData(QuiescenceConfig.class).enabled();
        this.hapiVersion = hapiVersionFrom(config);
        final var blockStreamConfig = config.getConfigData(BlockStreamConfig.class);
        this.roundsPerBlock = blockStreamConfig.roundsPerBlock();
        this.blockPeriod = blockStreamConfig.blockPeriod();
        final var streamMode = blockStreamConfig.streamMode();
        this.blockSizeCircuitBreakerApplicable = streamMode == BOTH;
        this.maxBlockSizeThrottleApplicable = streamMode == BLOCKS;
        final var networkAdminConfig = config.getConfigData(NetworkAdminConfig.class);
        this.diskNetworkExport = networkAdminConfig.diskNetworkExport();
        this.diskNetworkExportFile = networkAdminConfig.diskNetworkExportFile();
        this.diskNetworkExportTss = networkAdminConfig.diskNetworkExportTss();
        this.blockHashManager = new BlockHashManager(config);
        this.runningHashManager = new RunningHashManager(this::digestOrThrow);
        this.lastRoundOfPrevBlock = initialStateHash.roundNum();
        this.streamingObs = requireNonNull(streamingObs);
        final var hashFuture = initialStateHash.hashFuture();
        endRoundStateHashes.put(lastRoundOfPrevBlock, hashFuture);
        indirectProofCounter = requireNonNull(metrics)
                .getOrCreate(new Counter.Config("block", "numIndirectProofs")
                        .withDescription("Number of blocks closed with indirect proofs"));
        signerSetReusedCounter = metrics.getOrCreate(new Counter.Config("block", "numProofsReusingSignerSet")
                .withDescription("Number of block proofs whose hinTS signature has the same signer set, and so the "
                        + "same aggregate public key, as the previously written proof"));
        signerSetChangedCounter = metrics.getOrCreate(new Counter.Config("block", "numProofsChangingSignerSet")
                .withDescription("Number of block proofs whose hinTS signature has a different signer set than the "
                        + "previously written proof"));
        blockSizeCircuitBreakerTripsCounter = metrics.getOrCreate(new Counter.Config(
                        "block", "numBlockSizeCircuitBreakerTrips")
                .withDescription("Number of preview blocks whose savepoint output was suppressed by the size limit"));
        maxBlockSizeThrottleTripsCounter = metrics.getOrCreate(new Counter.Config(
                        "block", "numMaxBlockSizeThrottleTrips")
                .withDescription("Number of canonical blocks that reached the max block size limit, rejecting further"
                        + " dispatches with THROTTLED_AT_CONSENSUS for the rest of the block"));
        maxBlockSizeThrottleRejectionsCounter =
                metrics.getOrCreate(new Counter.Config("block", "numMaxBlockSizeThrottleRejections")
                        .withDescription("Number of submitted transactions rejected with THROTTLED_AT_CONSENSUS because"
                                + " the canonical block had reached the max block size limit"));
        maxBlockSizeThrottleRejectedBytesCounter =
                metrics.getOrCreate(new Counter.Config("block", "maxBlockSizeThrottleRejectedBytes")
                        .withDescription("Serialized bytes of block items written for submitted transactions rejected"
                                + " because the canonical block had reached the max block size limit"));
        maxBlockSizeThrottleScheduledRejectionsCounter =
                metrics.getOrCreate(new Counter.Config("block", "numMaxBlockSizeThrottleScheduledRejections")
                        .withDescription("Number of due scheduled transactions rejected with THROTTLED_AT_CONSENSUS"
                                + " because the canonical block had reached the max block size limit; each rejected"
                                + " schedule is consumed and never retried"));
        maxBlockSizeThrottleScheduledRejectedBytesCounter =
                metrics.getOrCreate(new Counter.Config("block", "maxBlockSizeThrottleScheduledRejectedBytes")
                        .withDescription("Serialized bytes of block items written for due scheduled transactions"
                                + " rejected because the canonical block had reached the max block size limit"));
        signedTxnsInSizeLimitedBlocksCounter =
                metrics.getOrCreate(new Counter.Config("block", "numSignedTxnsInSizeLimitedBlocks")
                        .withDescription("Number of signed transactions written to canonical blocks with the max block"
                                + " size limit enabled, both before and after the limit is reached"));
        bytesAtMaxBlockSizeCutoffGauge = metrics.getOrCreate(new LongGauge.Config("block", "bytesAtMaxBlockSizeCutoff")
                .withDescription("Serialized size in bytes of the most recent canonical block when it reached the"
                        + " max block size limit"));
        if (!quiescenceEnabled) {
            log.info("Quiescence is disabled");
            quiescedHeartbeat.shutdown();
        }
        log.info(
                "Initialized BlockStreamManager from round {} with end-of-round state hash {}",
                lastRoundOfPrevBlock,
                hashFuture.isDone() ? hashFuture.join().toHex() : "<PENDING>");
    }

    @Override
    public boolean hasLedgerId() {
        return blockHashSigner.isReady();
    }

    @Override
    public void init(
            @NonNull final State state, @Nullable final Bytes lastBlockHash, final boolean cutoverSchemaExecuted) {
        final Bytes effectiveLastBlockHash;
        boolean previousBlockHashesUpdated = false;

        // Cutover case
        if (cutoverSchemaExecuted
                && loadCutoverData(
                        configProvider
                                .getConfiguration()
                                .getConfigData(BlockStreamConfig.class)
                                .enableCutover(),
                        state)) {
            log.info("Preview block stream overwrite executed; loading block stream info from cutover data");

            // Initialize with the real cutover data. Note BlockHashManager.startBlock() will append prevBlockHash to
            // trailingBlockHashes, so include all hashes <b>except the final record hash</b> to avoid an off-by-one
            // error
            final var lastBlockInfoEver = state.getReadableStates(BlockRecordService.NAME)
                    .<BlockInfo>getSingleton(BLOCKS_STATE_ID)
                    .get();
            final var fullBlockHashes = lastBlockInfoEver.blockHashes().toByteArray();
            if (fullBlockHashes.length < RECORD_HASH_SIZE) {
                throw new IllegalStateException(
                        "Cutover requires at least one record block hash in BlockInfo.blockHashes, but found "
                                + fullBlockHashes.length + " bytes (need >= " + RECORD_HASH_SIZE + ")");
            }
            final List<Bytes> wrappedPrevRecordBlockRootHashes =
                    lastBlockInfoEver.wrappedIntermediatePreviousBlockRootHashes();
            effectiveLastBlockHash = lastBlockInfoEver.previousWrappedRecordBlockRootHash();

            // Update in-memory vars
            this.cutoverTrailingBlockHash =
                    Bytes.wrap(fullBlockHashes, fullBlockHashes.length - RECORD_HASH_SIZE, RECORD_HASH_SIZE);
            this.previousBlockHashes = new IncrementalStreamingHasher(
                    digestOrThrow(),
                    wrappedPrevRecordBlockRootHashes.stream()
                            .map(Bytes::toByteArray)
                            .toList(),
                    lastBlockInfoEver.wrappedIntermediateBlockRootsLeafCount());
            this.previousBlockHashes.addNodeByHash(
                    lastBlockInfoEver.previousWrappedRecordBlockRootHash().toByteArray());
            previousBlockHashesUpdated = true;
        } else if (Objects.equals(hashOfZero(), lastBlockHash)) {
            // Genesis case
            effectiveLastBlockHash = lastBlockHash;
            this.previousBlockHashes = new IncrementalStreamingHasher(digestOrThrow(), new ArrayList<>(), 0);
        } else {
            final var blockStreamInfo = state.getReadableStates(BlockStreamService.NAME)
                    .<BlockStreamInfo>getSingleton(BLOCK_STREAM_INFO_STATE_ID)
                    .get();
            requireNonNull(blockStreamInfo);

            // Block N's own hash is not stored in its own state (it commits over the state change that
            // writes this very singleton), so reconstruct it from the persisted subtree roots. We keep the
            // previous-block-hashes hasher as live state for ongoing production; reconstructLastBlockHash()
            // re-derives the same all-previous-blocks root internally.
            this.previousBlockHashes = new IncrementalStreamingHasher(
                    digestOrThrow(),
                    blockStreamInfo.intermediatePreviousBlockRootHashes().stream()
                            .map(Bytes::toByteArray)
                            .toList(),
                    blockStreamInfo.intermediateBlockRootsLeafCount());
            // For the first post-cutover block the window holds the record hash, not the wrapped parent production
            // used; provide the wrapped parent from BlockInfo so reconstruction links to the correct parent.
            effectiveLastBlockHash = reconstructLastBlockHash(
                    blockStreamInfo, digestType(), firstPostCutoverParentHash(state, blockStreamInfo));
        }
        this.lastBlockHash = effectiveLastBlockHash;
        if (!previousBlockHashesUpdated && !Objects.equals(effectiveLastBlockHash, hashOfZero())) {
            previousBlockHashes.addNodeByHash(effectiveLastBlockHash.toByteArray());
        }
    }

    public static Bytes reconstructLastBlockHash(
            @NonNull final BlockStreamInfo blockStreamInfo, @NonNull final DigestType digestType) {
        return reconstructLastBlockHash(blockStreamInfo, digestType, null);
    }

    /**
     * Reconstructs the root hash of the last completed block from its persisted {@link BlockStreamInfo}.
     *
     * <p>The parent (block N-1) is normally recovered from the trailing-block-hash window. For the first post-cutover
     * block the window holds the original 48-byte record hash (kept for the EVM BLOCKHASH history), but the block's
     * actual parent was the <b>wrapped</b> record block root. Since the wrapped root cannot be derived from the record
     * hash, callers that have it (reading {@code BlockInfo.previousWrappedRecordBlockRootHash}) pass it in via
     * {@code providedParentHash}; it then overrides the window-derived parent. All other callers pass {@code null}.
     *
     * @param blockStreamInfo the persisted block stream info of the last completed block
     * @param digestType the active digest type
     * @param providedParentHash the parent (block N-1) root hash to use instead of the window, or {@code null} to
     *                           derive the parent from the trailing-block-hash window as usual
     */
    public static Bytes reconstructLastBlockHash(
            @NonNull final BlockStreamInfo blockStreamInfo,
            @NonNull final DigestType digestType,
            @Nullable final Bytes providedParentHash) {
        requireNonNull(blockStreamInfo);
        requireNonNull(digestType);
        if (blockStreamInfo.blockNumber() < 0L) {
            return BlockRootTreeHasher.emptySubtreeFor(digestType);
        }
        // Block N's subtree roots were persisted with the digest N was built with, which may differ from the active
        // digest after a SHA-384 -> SHA-256 switch (the switch happens at a restart, after which init() runs this).
        // Recompute N's root hash with N's OWN digest, inferred from the persisted consensus-header-root length, so
        // the reconstructed value equals the real hash of block N and the first block under the new digest links to
        // the correct parent (rather than a hash recomputed under the wrong digest). When that length is not a
        // recognized digest size (e.g. an empty/absent root), fall back to the passed digest.
        final long consensusHeaderRootLen =
                blockStreamInfo.consensusHeaderRootHash().length();
        final DigestType blockDigest;
        if (consensusHeaderRootLen == DigestType.SHA_256.digestLength()) {
            blockDigest = DigestType.SHA_256;
        } else if (consensusHeaderRootLen == DigestType.SHA_384.digestLength()) {
            blockDigest = DigestType.SHA_384;
        } else {
            blockDigest = digestType;
        }
        final int hashSize = blockDigest.digestLength();
        final Bytes prevBlockHash;
        if (providedParentHash != null) {
            // The caller supplied the real parent (block N-1) root hash. This is the first post-cutover block: its
            // parent was the wrapped record block root, but the trailing window holds the original record hash (kept
            // for the EVM BLOCKHASH history), which cannot be turned into the wrapped root. Use the provided value.
            prevBlockHash = providedParentHash;
        } else if (blockStreamInfo.blockNumber() == 0L) {
            prevBlockHash = BlockRootTreeHasher.emptySubtreeFor(blockDigest);
        } else {
            // The trailing window may be in 48-byte padded mode (mixed era) or compacted 32-byte native mode; the
            // persisted trailing_block_hashes_compacted flag gives the stride directly, so realBlockHashByBlockNumber
            // strips any left-padding and recovers the true (unpadded) hash of block N-1, which feeds
            // computeBlockRootHash.
            prevBlockHash = BlockImplUtils.realBlockHashByBlockNumber(
                    blockStreamInfo.trailingBlockHashes(),
                    blockStreamInfo.blockNumber() - 1,
                    blockStreamInfo.blockNumber() - 1,
                    hashSize,
                    blockStreamInfo.trailingBlockHashesCompacted());
        }
        final var prevBlocksHasher = new IncrementalStreamingHasher(
                blockDigest.buildDigest(),
                blockStreamInfo.intermediatePreviousBlockRootHashes().stream()
                        .map(Bytes::toByteArray)
                        .toList(),
                blockStreamInfo.intermediateBlockRootsLeafCount());
        final var allPrevBlocksHash = Bytes.wrap(prevBlocksHasher.computeRootHash());

        // The final state-changes subtree root isn't persisted directly (only the penultimate roots are), so
        // reconstruct the final state-change block item that wrote this very singleton and complete the subtree.
        final var stateChangesHasher = new IncrementalStreamingHasher(
                blockDigest.buildDigest(),
                blockStreamInfo.rightmostPrecedingStateChangesTreeHashes().stream()
                        .map(Bytes::toByteArray)
                        .toList(),
                blockStreamInfo.numPrecedingStateChangesItems());
        final var lastBlockFinalStateChange = StateChange.newBuilder()
                .stateId(STATE_ID_BLOCK_STREAM_INFO.protoOrdinal())
                .singletonUpdate(SingletonUpdateChange.newBuilder()
                        .blockStreamInfoValue(blockStreamInfo)
                        .build())
                .build();
        final var lastStateChanges = BlockItem.newBuilder()
                // The final state changes block item for the last block uses blockEndTime, the last state change time.
                .stateChanges(new StateChanges(blockStreamInfo.blockEndTime(), List.of(lastBlockFinalStateChange)))
                .build();
        stateChangesHasher.addLeaf(BlockItem.PROTOBUF.toBytes(lastStateChanges).toByteArray());
        final var lastBlockFinalStateChangesHash = Bytes.wrap(stateChangesHasher.computeRootHash());

        // Straight to BlockRootTree rather than through combine(), which also derives the sibling hashes
        // that only a pending proof needs
        return BlockRootTree.computeBlockRootHash(
                blockDigest,
                blockStreamInfo.blockTimeOrThrow(),
                prevBlockHash,
                allPrevBlocksHash,
                blockStreamInfo.startOfBlockStateHash(),
                blockStreamInfo.consensusHeaderRootHash(),
                blockStreamInfo.inputTreeRootHash(),
                blockStreamInfo.outputItemRootHash(),
                lastBlockFinalStateChangesHash,
                blockStreamInfo.traceDataRootHash());
    }

    /**
     * Returns the wrapped record block root to use as the parent when reconstructing the given {@link BlockStreamInfo},
     * or {@code null} when the normal trailing-window parent should be used.
     *
     * <p>Only the first post-cutover block needs this: its parent was the wrapped record block root, but the trailing
     * window holds the original record hash (kept for the EVM BLOCKHASH history), which cannot be turned into the
     * wrapped root. The wrapped root is already persisted in {@code BlockInfo.previousWrappedRecordBlockRootHash}; this
     * reads it rather than storing a redundant copy in {@link BlockStreamInfo}. See
     * {@link #firstPostCutoverParentHash(BlockInfo, BlockStreamInfo)} for how the first post-cutover block is identified.
     *
     * @param state the current state
     * @param blockStreamInfo the block stream info being reconstructed
     * @return the wrapped parent root hash, or {@code null} if the trailing window should be used
     */
    @Nullable
    public static Bytes firstPostCutoverParentHash(
            @NonNull final State state, @NonNull final BlockStreamInfo blockStreamInfo) {
        final var blockRecordStates = state.getReadableStates(BlockRecordService.NAME);
        if (blockRecordStates == null) {
            return null;
        }
        final var blockInfo =
                blockRecordStates.<BlockInfo>getSingleton(BLOCKS_STATE_ID).get();
        return firstPostCutoverParentHash(blockInfo, blockStreamInfo);
    }

    /**
     * Returns the wrapped record block root to use as the parent when reconstructing the given {@link BlockStreamInfo},
     * or {@code null} when the normal trailing-window parent should be used. This is the pure predicate behind
     * {@link #firstPostCutoverParentHash(State, BlockStreamInfo)}; it is also used by offline callers that already hold
     * the {@link BlockInfo} (e.g. read from a block's own state-change updates) rather than a live {@link State}.
     *
     * <p>The first post-cutover block is identified by its previous-blocks tree: the cutover seeds that tree with the
     * wrapped record history ({@code BlockInfo.wrappedIntermediateBlockRootsLeafCount} leaves) and adds the wrapped
     * parent, so only the first post-cutover block persists one more leaf than the wrapped history. Block numbers
     * can't be used: after cutover {@code BlockInfo.lastBlockNumber} stays at the last record block in BLOCKS mode,
     * but keeps advancing with the record stream in BOTH mode, while the wrapped fields stay frozen in both.
     *
     * @param blockInfo the post-cutover block info, or {@code null} if none is available
     * @param blockStreamInfo the block stream info being reconstructed
     * @return the wrapped parent root hash, or {@code null} if the trailing window should be used
     */
    @Nullable
    public static Bytes firstPostCutoverParentHash(
            @Nullable final BlockInfo blockInfo, @NonNull final BlockStreamInfo blockStreamInfo) {
        if (blockInfo == null || !blockInfo.previewStreamOverwritten()) {
            return null;
        }
        if (blockStreamInfo.intermediateBlockRootsLeafCount()
                != blockInfo.wrappedIntermediateBlockRootsLeafCount() + 1) {
            return null;
        }
        final var wrappedParent = blockInfo.previousWrappedRecordBlockRootHash();
        return wrappedParent.length() == 0 ? null : wrappedParent;
    }

    @Override
    public void startRound(@NonNull final Round round, @NonNull final State state) {
        try {
            startRoundInternal(round, state);
        } catch (final RuntimeException e) {
            // A failed start means no matching endRound will run for this round; clear the in-progress flag so a
            // concurrent fatal-shutdown waiter does not block on a round boundary that will never arrive.
            roundInProgress = false;
            throw e;
        }
    }

    private void startRoundInternal(@NonNull final Round round, @NonNull final State state) {
        if (lastBlockHash == null) {
            throw new IllegalStateException("Last block hash must be initialized before starting a round");
        }
        roundInProgress = true;
        // After catastrophic failure the block stream is stopped; capture any open/pending blocks for triage (once)
        // and do not open a new block.
        if (fatalShutdownRequested) {
            flushOpenAndPendingBlocksForTriage();
            roundInProgress = false;
            return;
        }

        // In case we hash this round, include a future for the end-of-round state hash
        endRoundStateHashes.put(round.getRoundNum(), new CompletableFuture<>());

        // Writer will be null when beginning a new block
        if (writer == null) {
            final var blockStreamConfig = configProvider.getConfiguration().getConfigData(BlockStreamConfig.class);
            maxBlockSizeBytes = blockStreamConfig.maxBlockSizeBytes();
            blockSizeCircuitBreakerEnabled = blockSizeCircuitBreakerApplicable && maxBlockSizeBytes > 0;
            currentBlockSizeBytes = 0;
            savepointOutputSuppressed = false;
            maxBlockExecutionSizeBytes = blockStreamConfig.maxBlockExecutionSizeBytes();
            maxBlockSizeThrottleEnabled = maxBlockSizeThrottleApplicable
                    && blockStreamConfig.maxBlockSizeLimitEnabled()
                    && maxBlockExecutionSizeBytes > 0;
            currentThrottleBlockSizeBytes = 0;
            maxBlockSizeReached = false;
            writer = writerSupplier.get();
            blockTimestamp = asTimestamp(firstConsensusTimestampOf(round));

            final var blockStreamInfo = blockStreamInfoFrom(state, hashOfZero().equals(lastBlockHash));
            lastUsedTime = blockStreamInfo.blockEndTimeOrElse(Timestamp.DEFAULT);
            pendingWork = classifyPendingWork(blockStreamInfo, version);
            lastTopLevelTime = asInstant(blockStreamInfo.lastHandleTimeOrElse(EPOCH));
            lastIntervalProcessTime = asInstant(blockStreamInfo.lastIntervalProcessTimeOrElse(EPOCH));
            // During cutover, the trailing block hashes use the original record hash
            // (not the wrapped record root hash stored in lastBlockHash).
            final boolean isCutoverBlock = cutoverTrailingBlockHash != null;
            final var trailingHash = isCutoverBlock ? cutoverTrailingBlockHash : lastBlockHash;
            cutoverTrailingBlockHash = null;
            final var blockInfo = state.getReadableStates(BlockRecordService.NAME)
                    .<BlockInfo>getSingleton(BLOCKS_STATE_ID)
                    .get();
            final boolean postCutover = blockInfo != null && blockInfo.previewStreamOverwritten();
            logTrailingHashTransitions(blockStreamInfo);
            blockHashManager.startBlock(blockStreamInfo, trailingHash, postCutover);
            runningHashManager.startBlock(blockStreamInfo, isCutoverBlock);

            lifecycle.onOpenBlock(state);

            resetSubtrees();

            blockNumber = blockStreamInfo.blockNumber() + 1;
            blockHashSigner.onBlockStarted(blockNumber);
            if (hintsEnabled && !hasCheckedForPendingBlocks) {
                final var platformState = state.getReadableStates(PlatformStateService.NAME)
                        .<PlatformState>getSingleton(V0540PlatformStateSchema.PLATFORM_STATE_STATE_ID)
                        .get();
                if (platformState != null && platformState.hasLastFrozenTime()) {
                    recoverPendingBlocks();
                }
                hasCheckedForPendingBlocks = true;
            }
            // No-op if quiescence is disabled
            quiescenceController.startingBlock(blockNumber);
            worker = new BlockStreamManagerTask();
            final var header = BlockHeader.newBuilder()
                    .number(blockNumber)
                    .hashAlgorithm(blockHashAlgorithm())
                    .softwareVersion(creationSemanticVersionOf(state))
                    .blockTimestamp(blockTimestamp)
                    .hapiProtoVersion(hapiVersion);
            streamingObs.onBlockInit(blockNumber);
            writeItem(BlockItem.newBuilder().blockHeader(header).build());
        }
        consensusTimeCurrentRound = round.getConsensusTimestamp();
    }

    /**
     * Initializes the block stream manager after a restart or during reconnect with the hash of the last block
     * incorporated in the state used in the restart or reconnect. (At genesis, this hash should be the
     * {@link #HASH_OF_ZERO_384}.)
     *
     * @param blockHash the hash of the last block
     */
    @VisibleForTesting
    void initLastBlockHash(@NonNull final Bytes blockHash) {
        lastBlockHash = requireNonNull(blockHash);
    }

    /**
     * Recovers the contents and proof context of any pending blocks from disk.
     */
    private void recoverPendingBlocks() {
        final var config = configProvider.getConfiguration();
        final var blockDirPath = blockDirFor(config);
        log.info(
                "Attempting to recover any pending blocks contiguous to #{} still on disk @ {}",
                blockNumber,
                blockDirPath.toAbsolutePath());
        try {
            final var onDiskPendingBlocks = loadContiguousPendingBlocks(
                    blockDirPath, blockNumber, maxReadDepth(config), maxReadBytesSize(config));
            if (onDiskPendingBlocks.isEmpty()) {
                log.info("No contiguous pending blocks found for block #{}", blockNumber);
                return;
            }

            for (final var pendingBlock : recoverableSuffixOf(onDiskPendingBlocks)) {
                addPendingBlock(pendingBlock);
                log.info("Recovered pending block #{}", pendingBlock.number());
            }
        } catch (Exception e) {
            log.warn("Failed to load pending blocks", e);
        }
    }

    /**
     * Re-creates in-memory pending blocks for as many of the given on-disk pending blocks as possible while keeping
     * the result contiguous. Since an indirect proof for a pending block requires the sibling hashes of every later
     * block up to the one whose signature anchors the proof, a recovered block is only useful if all blocks after it
     * were also recovered; so blocks are recovered newest-first and recovery stops at the first failure, discarding
     * any older blocks as unprovable.
     *
     * @param onDiskPendingBlocks the on-disk pending blocks, in ascending block number order
     * @return the recovered pending blocks, in ascending block number order
     */
    @VisibleForTesting
    List<PendingBlock> recoverableSuffixOf(@NonNull final List<OnDiskPendingBlock> onDiskPendingBlocks) {
        final LinkedList<PendingBlock> recovered = new LinkedList<>();
        for (int i = onDiskPendingBlocks.size() - 1; i >= 0; i--) {
            final var block = onDiskPendingBlocks.get(i);
            try {
                final var pendingWriter = writerSupplier.get();

                pendingWriter.openBlock(block.number());
                block.items()
                        .forEach(item -> pendingWriter.writePbjItemAndBytes(item, BlockItem.PROTOBUF.toBytes(item)));
                recovered.addFirst(new PendingBlock(
                        block.number(),
                        block.contentsPath(),
                        block.blockHash(),
                        block.pendingProof().previousBlockHash(),
                        block.proofBuilder(),
                        pendingWriter,
                        block.pendingProof().blockTimestamp(),
                        // Recovered blocks do not retain the state roots CLPR needs for snapshot registration.
                        Bytes.EMPTY,
                        Bytes.EMPTY,
                        block.siblingHashesIfUseful()));
            } catch (Exception e) {
                log.warn(
                        "Failed to recover pending block #{}; discarding {} older pending block(s) that could not"
                                + " be proven without it",
                        block.number(),
                        i,
                        e);
                break;
            }
        }
        return recovered;
    }

    private void addPendingBlock(@NonNull final PendingBlock pendingBlock) {
        requireNonNull(pendingBlock);
        synchronized (pendingBlockProofsFutureLock) {
            pendingBlocks.add(pendingBlock);
            final int previousPendingBlocks = pendingBlockProofCount.getAndIncrement();
            if (previousPendingBlocks == 0) {
                pendingBlockProofsFuture = new CompletableFuture<>();
                pendingBlockProofsFutureRequested = false;
            } else if (pendingBlockProofsFuture == null || pendingBlockProofsFuture.isDone()) {
                pendingBlockProofsFuture = new CompletableFuture<>();
                pendingBlockProofsFutureRequested = false;
                log.warn(
                        "Recreated pending block proofs future while {} block proofs are pending",
                        pendingBlockProofCount.get());
            }
        }
    }

    private void markPendingBlockProofComplete(@NonNull final PendingBlock completedBlock) {
        requireNonNull(completedBlock);
        final CompletableFuture<Void> futureToComplete;
        final boolean futureWasRequested;
        synchronized (pendingBlockProofsFutureLock) {
            final int remainingPendingBlocks = pendingBlockProofCount.decrementAndGet();
            if (remainingPendingBlocks < 0) {
                log.warn("Pending block proof count went below zero; resetting to zero");
                pendingBlockProofCount.set(0);
            }
            if (pendingBlockProofCount.get() != 0
                    || pendingBlockProofsFuture == null
                    || pendingBlockProofsFuture.isDone()) {
                return;
            }
            futureToComplete = pendingBlockProofsFuture;
            futureWasRequested = pendingBlockProofsFutureRequested;
            pendingBlockProofsFutureRequested = false;
        }
        if (futureWasRequested) {
            log.info("All pending block proofs completed after proving block #{}", completedBlock.number());
        }
        futureToComplete.complete(null);
    }

    @Override
    public void confirmPendingWorkFinished() {
        if (pendingWork == NONE) {
            // Should never happen but throwing IllegalStateException might make the situation even worse, so just log
            log.error("HandleWorkflow confirmed finished work but none was pending");
        }
        pendingWork = NONE;
    }

    @Override
    public @NonNull PendingWork pendingWork() {
        return pendingWork;
    }

    @Override
    public @NonNull Instant lastIntervalProcessTime() {
        return lastIntervalProcessTime;
    }

    @Override
    public void setLastIntervalProcessTime(@NonNull final Instant lastIntervalProcessTime) {
        this.lastIntervalProcessTime = requireNonNull(lastIntervalProcessTime);
    }

    @Override
    public @NonNull final Instant lastTopLevelConsensusTime() {
        return lastTopLevelTime;
    }

    @Override
    public void setLastTopLevelTime(@NonNull final Instant lastTopLevelTime) {
        this.lastTopLevelTime = requireNonNull(lastTopLevelTime);
    }

    @Override
    public @NonNull Instant lastUsedConsensusTime() {
        return asInstant(lastUsedTime);
    }

    @Override
    public boolean willCloseBlock(@NonNull final State state, final long roundNum) {
        if (fatalShutdownRequested) {
            return false;
        }
        final var storeFactory = new ReadableStoreFactoryImpl(state);
        final var platformStateStore = storeFactory.readableStore(ReadablePlatformStateStore.class);
        final long freezeRoundNumber = platformStateStore.getLatestFreezeRound();
        return shouldCloseBlock(roundNum, freezeRoundNumber);
    }

    @Override
    public boolean endRound(@NonNull final State state, final long roundNum) {
        try {
            return endRoundInternal(state, roundNum);
        } finally {
            // Always clear the in-progress flag, even if endRoundInternal threw, so a concurrent fatal-shutdown
            // waiter does not block on a round boundary that will never arrive.
            roundInProgress = false;
            // A fatal shutdown can be signalled AFTER endRoundInternal's own fatalShutdownRequested check (so it took
            // the normal path and did not flush). Capture the open/pending blocks now, on the handler thread that owns
            // the writer: this completes fatalShutdownFuture so awaitFatalShutdown's waiter is released immediately
            // (rather than stalling the whole timeout) and the open block is not lost. Idempotent, and a no-op on the
            // normal, non-fatal path.
            if (fatalShutdownRequested) {
                flushOpenAndPendingBlocksForTriage();
            }
        }
    }

    /**
     * Neither a growing proof backlog nor quiescence should wait on a signature held for a preferred signer set, so
     * releases any that are held when proofs back up, or when only block signatures keep this node from quiescing.
     * Signatures are only ever held with preferred signer sets enabled, so otherwise there is nothing to check.
     */
    private void releaseHeldSignaturesIfWaitingCosts() {
        final var tssConfig = configProvider.getConfiguration().getConfigData(TssConfig.class);
        if (tssConfig.preferredSignerSetMode() != PreferredSignerSetMode.ENABLED) {
            return;
        }
        if (pendingBlockProofCount.get() >= PENDING_PROOFS_TO_RELEASE_HELD_SIGNATURES) {
            // This also stops new holds for a while, which covers quiescence as well
            blockHashSigner.releaseHeldSignatures(BlockHashSigner.HoldRelease.PROOF_BACKLOG);
        } else if (quiescenceEnabled && quiescenceController.quiescesOnceFinalizedBlocksAreSigned()) {
            blockHashSigner.releaseHeldSignatures(BlockHashSigner.HoldRelease.QUIESCENCE);
        }
    }

    private boolean endRoundInternal(@NonNull final State state, final long roundNum) {
        final var storeFactory = new ReadableStoreFactoryImpl(state);
        final var platformStateStore = storeFactory.readableStore(ReadablePlatformStateStore.class);
        final long freezeRoundNumber = platformStateStore.getLatestFreezeRound();
        final boolean closesBlock = shouldCloseBlock(roundNum, freezeRoundNumber);
        // After catastrophic failure the block stream is stopped; dump the in-progress block + any pending blocks for
        // triage (once) instead of running the normal close. This captures the open block as-is on the handler thread
        // and issues no new signing request during shutdown.
        if (fatalShutdownRequested) {
            flushOpenAndPendingBlocksForTriage();
            return false;
        }
        if (closesBlock) {
            lifecycle.onCloseBlock(state);
            // No-op if quiescence is disabled
            quiescenceController.finishHandlingInProgressBlock();
            state.commitSingletons();
            // Flush all boundary state changes besides the BlockStreamInfo
            writeItem(flushChangesFromListener(boundaryStateChangeListener));
            worker.sync();

            // This block's starting state hash is the end state hash of the last non-empty round
            final var blockStartStateHash = requireNonNull(endRoundStateHashes.get(lastRoundOfPrevBlock))
                    .join();
            // Now clean up hash futures for rounds before the one closing this block
            for (long i = lastRoundOfPrevBlock; i < roundNum; i++) {
                endRoundStateHashes.remove(i);
            }
            // And update the last non-empty round number to this round
            lastRoundOfPrevBlock = roundNum;

            // Branch 1: lastBlockHash
            // Branch 2: previous block hashes root hash
            // Branch 3: blockStartStateHash
            // Branch 4 final hash:
            final var consensusHeaderHash = Bytes.wrap(consensusHeaderHasher.computeRootHash());
            // Branch 5 final hash:
            final var inputsHash = Bytes.wrap(inputTreeHasher.computeRootHash());
            // Branch 6 final hash:
            final var outputsHash = Bytes.wrap(outputTreeHasher.computeRootHash());
            // Branch 7 (penultimate status only because there will be one more state change when the block stream info
            // object is stored)
            final var interimStateChanges = stateChangesHasher.intermediateHashingState();
            final var interimStateChangeLeaves = stateChangesHasher.leafCount();
            // Branch 8 final hash:
            final var traceDataHash = Bytes.wrap(traceDataHasher.computeRootHash());

            // Put this block hash context in state via the block stream info
            final var writableState = state.getWritableStates(BlockStreamService.NAME);
            final var blockStreamInfoState = writableState.<BlockStreamInfo>getSingleton(BLOCK_STREAM_INFO_STATE_ID);
            final var newBlockStreamInfo = new BlockStreamInfo(
                    blockNumber,
                    blockTimestamp(),
                    runningHashManager.latestHashes(),
                    blockHashManager.blockHashes(),
                    inputsHash,
                    blockStartStateHash,
                    interimStateChangeLeaves,
                    interimStateChanges,
                    lastUsedTime,
                    pendingWork != POST_UPGRADE_WORK,
                    version,
                    asTimestamp(lastIntervalProcessTime),
                    asTimestamp(lastTopLevelTime),
                    consensusHeaderHash,
                    outputsHash,
                    traceDataHash,
                    previousBlockHashes.intermediateHashingState(),
                    previousBlockHashes.leafCount(),
                    blockHashManager.compacted());
            blockStreamInfoState.put(newBlockStreamInfo);
            ((CommittableWritableStates) writableState).commit();

            // Produce one more state change item (i.e. putting the block stream info just constructed into state)
            writeItem(flushChangesFromListener(boundaryStateChangeListener));
            worker.sync();

            final var stateChangesHash = Bytes.wrap(stateChangesHasher.computeRootHash());

            final var prevBlockRootsHash = Bytes.wrap(previousBlockHashes.computeRootHash());

            final var rootAndSiblingHashes = combine(
                    lastBlockHash,
                    prevBlockRootsHash,
                    blockStartStateHash,
                    consensusHeaderHash,
                    inputsHash,
                    outputsHash,
                    stateChangesHash,
                    traceDataHash,
                    newBlockStreamInfo.blockTime());
            final var finalBlockRootHash = rootAndSiblingHashes.blockRootHash();
            final var signedPreviousBlockHash = lastBlockHash;
            final var signedBlockTimestamp = blockTimestamp;
            final var signedDigestType = digestType();

            // Create BlockFooter with the three essential hashes:
            final var blockFooter = com.hedera.hapi.block.stream.output.BlockFooter.newBuilder()
                    // 1. previousBlockRootHash - Root hash of the previous block (N-1)
                    .previousBlockRootHash(lastBlockHash)
                    // 2. rootHashOfAllBlockHashesTree - Root streaming tree of all block hashes 0..N-1
                    .rootHashOfAllBlockHashesTree(prevBlockRootsHash)
                    // 3. startOfBlockStateRootHash - State hash at the beginning of current block
                    .startOfBlockStateRootHash(blockStartStateHash)
                    .build();

            // Write BlockFooter to block stream (last item before BlockProof)
            final var footerItem =
                    BlockItem.newBuilder().blockFooter(blockFooter).build();
            streamingObs.onBlockFooterCreate(blockNumber);
            writeItem(footerItem);
            worker.sync();

            // Create a pending block, waiting to be signed
            final var blockProofBuilder = BlockProof.newBuilder().block(blockNumber);
            addPendingBlock(new PendingBlock(
                    blockNumber,
                    null,
                    finalBlockRootHash,
                    lastBlockHash,
                    blockProofBuilder,
                    writer,
                    blockTimestamp,
                    blockStartStateHash,
                    consensusHeaderHash,
                    rootAndSiblingHashes.siblingHashes()));

            // Update in-memory state to prepare for the next block
            lastBlockHash = finalBlockRootHash;
            previousBlockHashes.addNodeByHash(lastBlockHash.toByteArray());
            writer = null;

            final var signedBlockNumber = blockNumber;
            final var attempt = blockHashSigner.sign(finalBlockRootHash, SUCCINCT_SIGNATURE);
            trackLatestBlockSigningFuture(signedBlockNumber, attempt.submissionFuture());
            releaseHeldSignaturesIfWaitingCosts();
            attempt.signatureFuture()
                    .thenAcceptAsync(signature -> {
                        if (signature == null || Objects.equals(signature, Bytes.EMPTY)) {
                            log.debug(
                                    "Signature future completed with empty signature for block num {}, final block hash {}",
                                    signedBlockNumber,
                                    finalBlockRootHash);
                        } else {
                            // Complete the block before best-effort publication can contend with reconciliation.
                            finishProofWithSignature(
                                    finalBlockRootHash,
                                    signature,
                                    attempt.verificationKey(),
                                    attempt.chainOfTrustProof());
                            if (attempt.constructionId() > 0 && attempt.verificationKey() != null) {
                                try {
                                    final var witness = HintsKeyWitness.newBuilder()
                                            .targetHintsConstructionId(attempt.constructionId())
                                            .timestamp(signedBlockTimestamp)
                                            .siblingHash(BlockRootTree.timestampSiblingHash(
                                                    signedDigestType,
                                                    signedPreviousBlockHash,
                                                    rootAndSiblingHashes.siblingHashes()))
                                            .signature(signature)
                                            .hashAlgorithm(signedDigestType == DigestType.SHA_256 ? SHA2_256 : SHA2_384)
                                            .build();
                                    // Publish even if this block has already been closed with an indirect proof.
                                    // The callback is tied to the original signing attempt and only submits work.
                                    if (HintsKeyWitnessVerifier.rootHash(witness)
                                            .equals(finalBlockRootHash)) {
                                        blockHashSigner.publishKeyWitness(attempt.verificationKey(), witness);
                                    } else {
                                        log.error(
                                                "Witness root differs from signed block root for block #{}; skipping publication",
                                                signedBlockNumber);
                                    }
                                } catch (RuntimeException e) {
                                    log.warn(
                                            "Failed to offer key witness for directly signed block #{}",
                                            signedBlockNumber,
                                            e);
                                }
                            }
                        }
                        if (quiescenceEnabled) {
                            final var lastCommand = lastQuiescenceCommand.get();
                            final var commandNow = quiescenceController.getQuiescenceStatus();
                            if (commandNow != lastCommand
                                    && lastQuiescenceCommand.compareAndSet(lastCommand, commandNow)) {
                                log.info("Updating quiescence command from {} to {}", lastCommand, commandNow);
                                platform.quiescenceCommand(commandNow);
                                if (commandNow == QUIESCE) {
                                    final var config = configProvider.getConfiguration();
                                    final var blockStreamConfig = config.getConfigData(BlockStreamConfig.class);
                                    quiescedHeartbeat.start(
                                            blockStreamConfig.quiescedHeartbeatInterval(),
                                            new TctProbe(
                                                    blockStreamConfig.maxConsecutiveScheduleSecondsToProbe(),
                                                    config.getConfigData(StakingConfig.class)
                                                            .periodMins(),
                                                    state));
                                }
                            }
                        }
                    })
                    .exceptionally(t -> {
                        if (t instanceof CancellationException || t.getCause() instanceof CancellationException) {
                            // Expected when the node falls BEHIND and cancels in-flight hinTS signings
                            log.info("Signing cancelled for block #{} ({})", signedBlockNumber, finalBlockRootHash);
                            return null;
                        }
                        if (t.getCause() instanceof IllegalStateException illegalStateException) {
                            if (HintsContext.INVALID_AGGREGATE_SIGNATURE_MESSAGE.equals(
                                    illegalStateException.getMessage())) {
                                log.error(
                                        "Invalid signature detected on block #{} ({})",
                                        signedBlockNumber,
                                        finalBlockRootHash,
                                        t);
                                return null;
                            }
                        }
                        final boolean alreadyClosed = t instanceof CompletionException completionException
                                && completionException.getCause() instanceof IllegalStateException e
                                && Optional.ofNullable(e.getMessage())
                                        .filter(m ->
                                                m.startsWith("Cannot write to a FileBlockItemWriter that is not open"))
                                        .isPresent();
                        if (alreadyClosed) {
                            log.info(
                                    "Block #{} with hash {} already closed, skipping direct proof",
                                    signedBlockNumber,
                                    finalBlockRootHash);
                        } else {
                            log.warn(
                                    "Unhandled exception while signing block #{} with hash {}",
                                    signedBlockNumber,
                                    finalBlockRootHash,
                                    t);
                        }
                        return null;
                    });

            final var exportNetworkToDisk = switch (diskNetworkExport) {
                case NEVER -> false;
                case EVERY_BLOCK -> true;
                case ONLY_FREEZE_BLOCK -> roundNum == freezeRoundNumber;
            };
            if (exportNetworkToDisk) {
                final var exportPath = Paths.get(diskNetworkExportFile);
                final var infoTypes = EnumSet.of(InfoType.ROSTER, InfoType.NODE_DETAILS);
                if (diskNetworkExportTss) {
                    log.warn("Including dev-only TSS metadata in exported network info; private key "
                            + "material is embedded only under non-PROD profiles");
                    infoTypes.add(InfoType.TSS);
                }
                log.info(
                        "Writing network info to disk @ {} (REASON = {})",
                        exportPath.toAbsolutePath(),
                        diskNetworkExport);
                DiskStartupNetworks.writeNetworkInfo(
                        state,
                        exportPath,
                        infoTypes,
                        configProvider.getConfiguration(),
                        platform.getSelfId().id());
            }

            // Clear the eventIndexInBlock map for the next block
            eventIndexInBlock.clear();
            eventIndex = 0;
        }
        // The round is finished; the handler is no longer mutating the writer/worker until the next startRound
        // (the in-progress flag is cleared by the endRound wrapper's finally).
        return closesBlock;
    }

    @Override
    public void writeItem(@NonNull final BlockItem item) {
        // After catastrophic failure the stream is stopped and the worker has been released; drop further items
        // rather than mutate the flushed snapshot or NPE on the null worker.
        if (fatalShutdownRequested) {
            return;
        }
        requireNonNull(item);
        accountForWrittenItems(List.of(item));
        updateLastUsedTimeFrom(item);
        worker.addItem(item);
    }

    @Override
    public void writeItem(@NonNull final Function<Timestamp, BlockItem> itemSpec) {
        requireNonNull(itemSpec);
        if (fatalShutdownRequested) {
            return;
        }
        writeItem(itemSpec.apply(lastUsedTime));
    }

    @Override
    public void writeSavepointItems(
            @NonNull final List<BlockItem> items, @NonNull final Instant lastUsedConsensusTime) {
        requireNonNull(items);
        requireNonNull(lastUsedConsensusTime);

        if (blockSizeCircuitBreakerEnabled) {
            if (savepointOutputSuppressed) {
                advanceLastUsedTimeTo(lastUsedConsensusTime);
                return;
            }
            final long candidateSize = serializedBlockSize(items);
            final long projectedSize = saturatedAdd(currentBlockSizeBytes, candidateSize);
            if (projectedSize > maxBlockSizeBytes) {
                tripBlockSizeCircuitBreaker(projectedSize, candidateSize);
                advanceLastUsedTimeTo(lastUsedConsensusTime);
                return;
            }
            currentBlockSizeBytes = projectedSize;
            items.forEach(item -> {
                updateLastUsedTimeFrom(item);
                worker.addItem(item);
            });
        } else {
            items.forEach(this::writeItem);
        }
        advanceLastUsedTimeTo(lastUsedConsensusTime);
    }

    @Override
    public boolean isSavepointOutputSuppressed() {
        return savepointOutputSuppressed;
    }

    @Override
    public boolean hasReachedMaxBlockSize() {
        return maxBlockSizeReached;
    }

    private void accountForWrittenItems(@NonNull final List<BlockItem> items) {
        if (blockSizeCircuitBreakerEnabled) {
            final long addedSize = serializedBlockSize(items);
            currentBlockSizeBytes = saturatedAdd(currentBlockSizeBytes, addedSize);
            if (!savepointOutputSuppressed && currentBlockSizeBytes > maxBlockSizeBytes) {
                tripBlockSizeCircuitBreaker(currentBlockSizeBytes, addedSize);
            }
        }
        trackMaxBlockSizeThrottle(items);
    }

    private void tripBlockSizeCircuitBreaker(final long projectedSize, final long addedSize) {
        savepointOutputSuppressed = true;
        blockSizeCircuitBreakerTripsCounter.increment();
        log.error(
                "Preview block #{} reached a projected serialized size of {} bytes after adding {} bytes, "
                        + "exceeding the {}-byte limit; suppressing savepoint output for the rest of the block",
                blockNumber,
                projectedSize,
                addedSize,
                maxBlockSizeBytes);
    }

    @Override
    public void recordSubmittedTransaction(@NonNull final List<BlockItem> items, final boolean rejectedForBlockSize) {
        recordBlockSizeRejection(
                items,
                rejectedForBlockSize,
                maxBlockSizeThrottleRejectionsCounter,
                maxBlockSizeThrottleRejectedBytesCounter);
    }

    @Override
    public void recordScheduledTransaction(@NonNull final List<BlockItem> items, final boolean rejectedForBlockSize) {
        recordBlockSizeRejection(
                items,
                rejectedForBlockSize,
                maxBlockSizeThrottleScheduledRejectionsCounter,
                maxBlockSizeThrottleScheduledRejectedBytesCounter);
    }

    private void recordBlockSizeRejection(
            @NonNull final List<BlockItem> items,
            final boolean rejectedForBlockSize,
            @NonNull final Counter rejectionsCounter,
            @NonNull final Counter rejectedBytesCounter) {
        if (!maxBlockSizeThrottleEnabled || !rejectedForBlockSize) {
            return;
        }
        rejectionsCounter.increment();
        final long rejectedBytes = serializedBlockSize(items);
        if (rejectedBytes > 0) {
            rejectedBytesCounter.add(rejectedBytes);
        }
    }

    /**
     * Independent of the circuit breaker above: in {@code StreamMode.BLOCKS}, tracks the running size against
     * the {@code maxBlockExecutionSizeBytes} limit, but never suppresses output. Once tripped, {@link
     * #hasReachedMaxBlockSize()} reports {@code true} for the rest of the block, and {@code HandleWorkflow}
     * is expected to reject further non-exempt submitted transactions and scheduled executions with {@code
     * THROTTLED_AT_CONSENSUS} using normal consensus throttle fee charging rather than let them run. Scheduled
     * executions with a throttle-exempt payer keep running (their output still counts toward the running size);
     * block signatures remain eligible to run.
     */
    private void trackMaxBlockSizeThrottle(@NonNull final List<BlockItem> items) {
        if (!maxBlockSizeThrottleEnabled) {
            return;
        }
        final long addedSize = serializedBlockSize(items);
        currentThrottleBlockSizeBytes = saturatedAdd(currentThrottleBlockSizeBytes, addedSize);
        final long signedTxns =
                items.stream().filter(BlockItem::hasSignedTransaction).count();
        if (signedTxns > 0) {
            signedTxnsInSizeLimitedBlocksCounter.add(signedTxns);
        }
        if (!maxBlockSizeReached && currentThrottleBlockSizeBytes > maxBlockExecutionSizeBytes) {
            bytesAtMaxBlockSizeCutoffGauge.set(currentThrottleBlockSizeBytes);
            maxBlockSizeReached = true;
            maxBlockSizeThrottleTripsCounter.increment();
            log.warn(
                    "Block #{} reached a serialized size of {} bytes after adding {} bytes, exceeding the "
                            + "{}-byte max-block-size-throttle limit; rejecting further dispatches in this block"
                            + " with THROTTLED_AT_CONSENSUS",
                    blockNumber,
                    currentThrottleBlockSizeBytes,
                    addedSize,
                    maxBlockExecutionSizeBytes);
        }
    }

    private static long serializedBlockSize(@NonNull final List<BlockItem> items) {
        // A Block is only a repeated BlockItem field, so measuring a Block containing this batch gives its exact
        // contribution to the canonical, uncompressed protobuf representation.
        return Block.PROTOBUF.measureRecord(new Block(items));
    }

    private static long saturatedAdd(final long a, final long b) {
        return a > Long.MAX_VALUE - b ? Long.MAX_VALUE : a + b;
    }

    private void updateLastUsedTimeFrom(@NonNull final BlockItem item) {
        lastUsedTime = switch (item.item().kind()) {
            case STATE_CHANGES -> item.stateChangesOrThrow().consensusTimestampOrThrow();
            case TRANSACTION_RESULT -> item.transactionResultOrThrow().consensusTimestampOrThrow();
            default -> lastUsedTime;
        };
    }

    private void advanceLastUsedTimeTo(@NonNull final Instant consensusTime) {
        if (lastUsedTime == null || consensusTime.isAfter(asInstant(lastUsedTime))) {
            lastUsedTime = asTimestamp(consensusTime);
        }
    }

    @Override
    public @Nullable Bytes prngSeed() {
        // After catastrophic failure the worker has been released and the stream is stopped; there is no seed to give.
        if (fatalShutdownRequested) {
            return null;
        }
        // Incorporate all pending results before returning the seed to guarantee
        // no two consecutive transactions ever get the same seed
        worker.sync();
        final var seed = runningHashManager.nMinus3Hash;
        return seed == null ? null : Bytes.wrap(runningHashManager.nMinus3Hash);
    }

    @Override
    public long blockNo() {
        return blockNumber;
    }

    @Override
    public @NonNull Timestamp blockTimestamp() {
        return requireNonNull(blockTimestamp);
    }

    @Override
    public @Nullable Bytes blockHashByBlockNumber(final long blockNo) {
        return blockHashManager.hashOfBlock(blockNo);
    }

    /**
     * If still pending, finishes the block proof for the block with the given hash using the given direct signature.
     * <p>
     * Synchronized to ensure that block proofs are always written in order, even in edge cases where multiple
     * pending block proofs become available at the same time.
     * <p>
     * <b>Note: It's critical to refrain from changing the signing algorithm while the chain of trust verification
     * is disabled!</b> See GitHub issue #22676 for more details.
     *
     * @param blockHash the block hash of the latest signed block. May be for a block later than the one being proven.
     * @param blockSignature the signature to use in the block proof
     * @param verificationKey if hinTS is enabled, the verification key to use in the block proof
     * @param chainOfTrustProof if history proofs are enabled, the chain of trust proof to use in the block proof
     */
    private synchronized void finishProofWithSignature(
            @NonNull final Bytes blockHash,
            @NonNull final Bytes blockSignature,
            @Nullable final Bytes verificationKey,
            @Nullable final ChainOfTrustProof chainOfTrustProof) {
        // Find the block whose hash is the signed message
        PendingBlock signedBlock = null;
        for (final var block : pendingBlocks) {
            if (block.blockHash().equals(blockHash)) {
                signedBlock = block;
                break;
            }
        }
        if (signedBlock == null) {
            log.debug("Ignoring signature on already proven block hash '{}'", blockHash);
            return;
        }
        final long blockNumber = signedBlock.number();

        final Bytes effectiveSignature;
        if (verificationKey != null && chainOfTrustProof != null) {
            if (wrapsProofMaterialized.compareAndSet(false, true)) {
                log.info(
                        "[CLPR-SYNC-POINT] block #{} is the first to embed the WRAPS recursive proof — "
                                + "cross-network state-proof verification is now enabled",
                        blockNumber);
            }
            effectiveSignature = verificationKey.append(blockSignature).append(chainOfTrustProof.wrapsProofOrThrow());
        } else if (verificationKey != null) {
            effectiveSignature = verificationKey.append(blockSignature);
        } else {
            effectiveSignature = blockSignature;
        }
        // Every proof written below carries this signature, so a verifier sees its signer set once per proof
        final var proofSignerSet = verificationKey == null ? null : signerSetOf(verificationKey, blockSignature);
        // Write proofs for all pending blocks up to and including the signed block number
        final var latestSignedBlockProof = TssSignedBlockProof.newBuilder()
                .blockSignature(effectiveSignature)
                .build();
        while (!pendingBlocks.isEmpty() && pendingBlocks.peek().number() <= blockNumber) {
            final var currentPendingBlock = pendingBlocks.poll();
            final BlockProof.Builder proof;
            if (currentPendingBlock.number() == blockNumber) {
                // Block signatures on the current block will always produce a TssSignedBlockProof
                proof = currentPendingBlock.proofBuilder().signedBlockProof(latestSignedBlockProof);
            } else {
                // This is a pending block whose block number precedes the signed block number, so we construct an
                // indirect state proof
                final StateProof stateProof;
                try {
                    stateProof = BlockStateProofGenerator.generateStateProof(
                            currentPendingBlock,
                            blockNumber,
                            effectiveSignature,
                            signedBlock.blockTimestamp(),
                            // Pass the remaining pending blocks, but don't remove them from the queue
                            pendingBlocks.stream(),
                            configProvider
                                    .getConfiguration()
                                    .getConfigData(BlockStreamConfig.class)
                                    .digestType());
                } catch (final IllegalStateException e) {
                    // This block can't be proven (e.g. a gap in the pending queue) and has already been polled from
                    // pendingBlocks, so release its writer and drop any on-disk pending files here — no later path
                    // will — then mark it complete so a freeze waiting on pendingBlockProofsFuture resolves instead
                    // of hanging on a block that will never be proven.
                    log.error(
                            "Cannot construct indirect proof for pending block #{}; dropping it",
                            currentPendingBlock.number(),
                            e);
                    currentPendingBlock.writer().flushIncompleteBlock();
                    if (currentPendingBlock.contentsPath() != null) {
                        cleanUpPendingBlock(currentPendingBlock.contentsPath());
                    }
                    markPendingBlockProofComplete(currentPendingBlock);
                    continue;
                }
                proof = currentPendingBlock.proofBuilder().blockStateProof(stateProof);

                if (log.isDebugEnabled()) {
                    logStateProof(effectiveSignature, currentPendingBlock, blockNumber, stateProof);
                }

                // Update the metrics
                indirectProofCounter.increment();
            }

            final var proofItem = BlockItem.newBuilder().blockProof(proof).build();
            streamingObs.onBlockProofCreate(currentPendingBlock.number());
            currentPendingBlock.writer().writePbjItemAndBytes(proofItem, BlockItem.PROTOBUF.toBytes(proofItem));
            currentPendingBlock.writer().closeCompleteBlock();
            countProofSignerSet(proofSignerSet);
            // Only report signatures to the quiescence controller if they were created in-memory first
            if (quiescenceEnabled && currentPendingBlock.contentsPath() == null) {
                quiescenceController.blockFullySigned(currentPendingBlock.number());
            }
            if (currentPendingBlock.contentsPath() != null) {
                cleanUpPendingBlock(currentPendingBlock.contentsPath());
            }

            markPendingBlockProofComplete(currentPendingBlock);

            // Register CLPR block metadata so ClprStateProofManager can build state proofs.
            // Only do this for in-memory blocks (startingStateHash non-empty) when CLPR is enabled,
            // and ONLY for the directly-signed block: `effectiveSignature` signs block N's root, but
            // an indirectly-proven pending block M < N has a Merkle path terminating at M's own root,
            // so pairing M's path with N's signature would register a snapshot that can never verify.
            if (blockProvenStateAccessor != null
                    && currentPendingBlock.number() == blockNumber
                    && !currentPendingBlock.startingStateHash().equals(Bytes.EMPTY)
                    && configProvider
                            .getConfiguration()
                            .getConfigData(ClprConfig.class)
                            .enabled()) {
                try {
                    final var path = PartialPathBuilder.startingStateToBlockRoot(
                            digestOrThrow(),
                            currentPendingBlock.previousBlockHash(),
                            currentPendingBlock.siblingHashes()[0].siblingHash(),
                            currentPendingBlock.startingStateHash(),
                            currentPendingBlock.consensusHeaderRootHash(),
                            currentPendingBlock.siblingHashes());
                    blockProvenStateAccessor.registerBlockMetadata(
                            currentPendingBlock.startingStateHash(),
                            currentPendingBlock.blockHash(),
                            effectiveSignature,
                            currentPendingBlock.blockTimestamp(),
                            path);
                } catch (final Exception e) {
                    log.warn(
                            "Failed to register CLPR block metadata for block #{}: {}",
                            currentPendingBlock.number(),
                            e.getMessage());
                }
            }
        }
    }

    /**
     * Classifies the type of work pending, if any, given the block stream info from state and the current
     * software version.
     *
     * @param blockStreamInfo the block stream info
     * @param version the version
     * @return the type of pending work given the block stream info and version
     */
    @VisibleForTesting
    static PendingWork classifyPendingWork(
            @NonNull final BlockStreamInfo blockStreamInfo, @NonNull final SemanticVersion version) {
        requireNonNull(version);
        requireNonNull(blockStreamInfo);
        if (EPOCH.equals(blockStreamInfo.lastHandleTimeOrElse(EPOCH))) {
            return GENESIS_WORK;
        } else if (impliesPostUpgradeWorkPending(blockStreamInfo, version)) {
            return POST_UPGRADE_WORK;
        } else {
            return NONE;
        }
    }

    private static boolean impliesPostUpgradeWorkPending(
            @NonNull final BlockStreamInfo blockStreamInfo, @NonNull final SemanticVersion version) {
        return !version.equals(blockStreamInfo.creationSoftwareVersion()) || !blockStreamInfo.postUpgradeWorkDone();
    }

    private boolean shouldCloseBlock(final long roundNumber, final long freezeRoundNumber) {
        // We need the signer to be ready
        if (!blockHashSigner.isReady()) {
            return false;
        }

        // During freeze round, we should close the block regardless of other conditions
        if (roundNumber == freezeRoundNumber || roundNumber == 1) {
            return true;
        }

        // If blockPeriod is 0, use roundsPerBlock
        if (blockPeriod.isZero()) {
            return roundNumber % roundsPerBlock == 0;
        }

        // For time-based blocks, check if enough consensus time has elapsed
        final var elapsed = Duration.between(asInstant(blockTimestamp), consensusTimeCurrentRound);
        return elapsed.compareTo(blockPeriod) >= 0;
    }

    private static void logStateProof(
            final @NonNull Bytes blockSignature,
            final PendingBlock currentPendingBlock,
            final long blockNumber,
            final StateProof stateProof) {
        final var tag = "Finishing proof (b=%s):".formatted(currentPendingBlock.number());
        log.debug("{} State proof inputs:", tag);
        log.debug("{}   - currentPendingBlock={}", tag, currentPendingBlock);
        log.debug("{}   - blockNumber={}", tag, blockNumber);
        log.debug("{}   - blockSignature={}", tag, blockSignature);
        log.debug("{}   - pending block siblings:", tag);
        final var pendingSibHashes = currentPendingBlock.siblingHashes();
        for (int i = 0; i < pendingSibHashes.length; i++) {
            final var sibling = pendingSibHashes[i];
            log.debug("{}     ||-- ({}) isFirst={}, siblingHash={}", i, tag, sibling.isFirst(), sibling.siblingHash());
        }

        log.debug("{} Generated state proof: {}", tag, stateProof);
    }

    class BlockStreamManagerTask {

        // First failure seen in this block's hashing pipeline; sync() rethrows it so the handler thread fails fast
        // instead of deadlocking on join() when a task never completes.
        final AtomicReference<Throwable> pipelineFailure = new AtomicReference<>();
        SequentialTask prevTask;
        SequentialTask currentTask;

        BlockStreamManagerTask() {
            prevTask = null;
            currentTask = new SequentialTask(pipelineFailure);
            currentTask.send();
        }

        void addItem(BlockItem item) {
            new ParallelTask(item, currentTask, pipelineFailure).send();
            SequentialTask nextTask = new SequentialTask(pipelineFailure);
            currentTask.send(nextTask);
            prevTask = currentTask;
            currentTask = nextTask;
        }

        void sync() {
            if (prevTask != null) {
                prevTask.join();
                final var failure = pipelineFailure.get();
                if (failure != null) {
                    throw new IllegalStateException("Block stream hashing pipeline failed", failure);
                }
            }
        }
    }

    class ParallelTask extends AbstractTask {

        final AtomicReference<Throwable> pipelineFailure;
        BlockItem item;
        SequentialTask out;

        ParallelTask(BlockItem item, SequentialTask out, AtomicReference<Throwable> pipelineFailure) {
            super(executor, 1);
            this.item = item;
            this.out = out;
            this.pipelineFailure = pipelineFailure;
        }

        @Override
        protected boolean onExecute() {
            byte[] bytes = null;
            try {
                bytes = BlockItem.PROTOBUF.toBytes(item).toByteArray();
            } catch (final Exception e) {
                log.error("{} - error serializing block item {}", ALERT_MESSAGE, item, e);
                pipelineFailure.compareAndSet(null, e);
            }
            // Always hand the item downstream (bytes is null on failure) so the sequential task fires and the chain
            // keeps advancing; it observes the recorded failure and skips its work.
            out.send(item, bytes);
            return true;
        }

        @Override
        protected void onException(final Throwable t) {
            // Reached only if a Throwable (e.g. an Error) escaped onExecute() and slipped past the catch above;
            // record it and still hand the item downstream so the sequential task fires and sync()/join() does not
            // hang.
            log.error("{} - error serializing block item {}", ALERT_MESSAGE, item, t);
            pipelineFailure.compareAndSet(null, t);
            out.send(item, null);
        }
    }

    class SequentialTask extends AbstractTask {

        final AtomicReference<Throwable> pipelineFailure;
        SequentialTask next;
        BlockItem item;
        byte[] serialized;

        SequentialTask(final AtomicReference<Throwable> pipelineFailure) {
            super(executor, 3);
            this.pipelineFailure = pipelineFailure;
        }

        @Override
        protected boolean onExecute() {
            // Skip hashing/writing once the pipeline has failed, but always advance the chain so sync()/join() does
            // not hang; a failure here is recorded rather than swallowed.
            if (pipelineFailure.get() == null) {
                try {
                    final var kind = item.item().kind();
                    switch (kind) {
                        case ROUND_HEADER, EVENT_HEADER -> consensusHeaderHasher.addLeaf(serialized);
                        case SIGNED_TRANSACTION -> inputTreeHasher.addLeaf(serialized);
                        case TRANSACTION_RESULT -> {
                            outputTreeHasher.addLeaf(serialized);

                            // Also update running hashes
                            final var hashedLeaf = BlockImplUtils.hashLeaf(digestOrThrow(), serialized);
                            runningHashManager.nextResultHash(ByteBuffer.wrap(hashedLeaf));
                        }
                        case TRANSACTION_OUTPUT, BLOCK_HEADER -> outputTreeHasher.addLeaf(serialized);
                        case STATE_CHANGES -> stateChangesHasher.addLeaf(serialized);
                        case TRACE_DATA -> traceDataHasher.addLeaf(serialized);
                        case BLOCK_FOOTER, BLOCK_PROOF -> {
                            // BlockFooter and BlockProof are not included in any merkle tree
                            // They are metadata about the block, not part of the hashed content
                        }
                    }

                    final BlockHeader header = item.blockHeader();
                    if (header != null) {
                        writer.openBlock(header.number());
                    }
                    writer.writePbjItemAndBytes(item, Bytes.wrap(serialized));
                } catch (final Exception e) {
                    log.error("{} - error hashing/writing block item {}", ALERT_MESSAGE, item, e);
                    pipelineFailure.compareAndSet(null, e);
                }
            }

            if (next != null) {
                next.send();
            }
            return true;
        }

        @Override
        protected void onException(final Throwable t) {
            // Reached only if a Throwable (e.g. an Error) escaped onExecute(); record it and keep the chain moving.
            log.error("{} - error executing block item hashing task", ALERT_MESSAGE, t);
            pipelineFailure.compareAndSet(null, t);
            if (next != null) {
                next.send();
            }
        }

        void send(SequentialTask next) {
            this.next = next;
            send();
        }

        void send(BlockItem item, byte[] serialized) {
            this.item = item;
            this.serialized = serialized;
            send();
        }
    }

    private SemanticVersion hapiVersionFrom(@NonNull final Configuration config) {
        return config.getConfigData(VersionConfig.class).hapiVersion();
    }

    private static class RunningHashManager {
        private final int hashSize;
        private final ThreadLocal<MessageDigest> digests;
        private final ThreadLocal<byte[]> hashes;

        byte[] nMinus3Hash;
        byte[] nMinus2Hash;
        byte[] nMinus1Hash;
        byte[] hash;

        RunningHashManager(@NonNull final Supplier<MessageDigest> digestSupplier) {
            requireNonNull(digestSupplier);
            this.hashSize = digestSupplier.get().getDigestLength();
            this.digests = ThreadLocal.withInitial(digestSupplier);
            this.hashes = ThreadLocal.withInitial(() -> new byte[hashSize]);
        }

        Bytes latestHashes() {
            final var all = new byte[][] {nMinus3Hash, nMinus2Hash, nMinus1Hash, hash};
            int numMissing = 0;
            while (numMissing < all.length && all[numMissing] == null) {
                numMissing++;
            }
            // Emit each present slot at its NATIVE length. Normally every slot is in {@link #hashSize} units,
            // but across a block-stream cutover the window transiently mixes full 48-byte SHA-384 seeds (not
            // yet rolled off) with 32-byte SHA-256 hashes; truncating them to hashSize would corrupt the seeds.
            int total = 0;
            for (int i = numMissing; i < all.length; i++) {
                total += all[i].length;
            }
            final byte[] result = new byte[total];
            int offset = 0;
            for (int i = numMissing; i < all.length; i++) {
                System.arraycopy(all[i], 0, result, offset, all[i].length);
                offset += all[i].length;
            }
            return Bytes.wrap(result);
        }

        /**
         * Starts managing running hashes for a new round, with the given trailing block hashes.
         *
         * <p>Normally the stored {@code trailingOutputHashes} are already in the active digest's units
         * ({@link #hashSize}). The one exception is the first block after a block-stream cutover: those seed
         * hashes are the pre-cutover block-stream running hashes, which are always SHA-384 (48 bytes). We seed
         * the chain from the full SHA-384 value so the running hash remains mathematically continuous across the
         * SHA-384 &rarr; SHA-256 transition (the first post-cutover {@code nextResultHash} digests the full
         * 48-byte seed; every subsequent hash is in {@link #hashSize} units).
         *
         * <p>For the blocks immediately following the cutover block, the stored window may still hold some of
         * the full 48-byte SHA-384 seed hashes that have not yet rolled off. Those blocks are not themselves
         * cutover blocks ({@code isCutoverBlock == false}), so we decode the per-entry sizes from the blob
         * length: the output window is at most four entries, and since there are always at least four
         * pre-cutover running hashes a mixed window is always exactly four entries. A length beyond
         * {@code 4 * hashSize} therefore encodes a leading run of {@code a = (len - 4*hashSize) / (48 - hashSize)}
         * SHA-384 (48-byte) entries followed by {@code 4 - a} {@link #hashSize}-byte entries; any shorter length
         * is a uniform {@link #hashSize} window.
         *
         * @param blockStreamInfo the trailing block hashes at the start of the round
         * @param isCutoverBlock whether this is the first block after a block-stream cutover
         */
        void startBlock(@NonNull final BlockStreamInfo blockStreamInfo, final boolean isCutoverBlock) {
            final var stored = blockStreamInfo.trailingOutputHashes();
            final long len = stored.length();
            final int sha384 = DigestType.SHA_384.digestLength();
            if (isCutoverBlock) {
                // The cutover block's seed is the four pre-cutover block-stream running hashes, all SHA-384.
                final var n = (int) (len / sha384);
                nMinus3Hash = n < 4 ? null : stored.toByteArray(0, sha384);
                nMinus2Hash = n < 3 ? null : stored.toByteArray((n - 3) * sha384, sha384);
                nMinus1Hash = n < 2 ? null : stored.toByteArray((n - 2) * sha384, sha384);
                hash = n < 1 ? new byte[hashSize] : stored.toByteArray((n - 1) * sha384, sha384);
            } else if (len > 4L * hashSize) {
                // Mixed post-cutover window: exactly four entries, the leading `a` still 48-byte SHA-384 seeds.
                final int a = (int) ((len - 4L * hashSize) / (sha384 - hashSize));
                final byte[][] slots = new byte[4][];
                int offset = 0;
                for (int i = 0; i < 4; i++) {
                    final int size = i < a ? sha384 : hashSize;
                    slots[i] = stored.toByteArray(offset, size);
                    offset += size;
                }
                nMinus3Hash = slots[0];
                nMinus2Hash = slots[1];
                nMinus1Hash = slots[2];
                hash = slots[3];
            } else {
                // Uniform window in the active digest's units.
                final var n = (int) (len / hashSize);
                nMinus3Hash = n < 4 ? null : stored.toByteArray(0, hashSize);
                nMinus2Hash = n < 3 ? null : stored.toByteArray((n - 3) * hashSize, hashSize);
                nMinus1Hash = n < 2 ? null : stored.toByteArray((n - 2) * hashSize, hashSize);
                hash = n < 1 ? new byte[hashSize] : stored.toByteArray((n - 1) * hashSize, hashSize);
            }
        }

        /**
         * Updates the running hashes for the given serialized output block item.
         *
         * @param hash the serialized output block item
         */
        void nextResultHash(@NonNull final ByteBuffer hash) {
            requireNonNull(hash);
            nMinus3Hash = nMinus2Hash;
            nMinus2Hash = nMinus1Hash;
            nMinus1Hash = this.hash;
            final var digest = digests.get();
            digest.update(this.hash);
            final var resultHash = hashes.get();
            hash.get(resultHash);
            digest.update(resultHash);
            this.hash = digest.digest();
        }
    }

    private class BlockHashManager {
        final int numTrailingBlocks;

        private Bytes blockHashes;

        /**
         * Whether {@link #blockHashes} is stored at the active digest's native entry size (vs. 48-byte padded) — the
         * window's {@code trailing_block_hashes_compacted} flag, carried forward from the previous block's
         * {@link BlockStreamInfo} and flipped true once the window compacts.
         */
        private boolean compacted;

        BlockHashManager(@NonNull final Configuration config) {
            this.numTrailingBlocks =
                    config.getConfigData(BlockRecordStreamConfig.class).numOfBlockHashesInState();
        }

        /**
         * Starts managing running hashes for a new round, with the given trailing block hashes.
         *
         * @param blockStreamInfo the trailing block hashes at the start of the round
         * @param prevBlockHash the hash of the previous block, to append to the trailing block hashes
         * @param postCutover whether the preview stream has been overwritten (from {@code BlockInfo}); only then may
         * the trailing window be compacted to the active digest length
         */
        void startBlock(
                @NonNull final BlockStreamInfo blockStreamInfo,
                @NonNull Bytes prevBlockHash,
                final boolean postCutover) {
            // Keep all entries a uniform size: pad to RECORD_HASH_SIZE while any genuine pre-cutover hash remains,
            // then compact the window to the active digest length once none do and the stream has cut over (i.e.
            // the state's previewStreamOverwritten flag is set); before cutover the window is never compacted.
            final var appended = BlockImplUtils.appendTrailingBlockHash(
                    prevBlockHash,
                    blockStreamInfo.trailingBlockHashes(),
                    numTrailingBlocks,
                    RECORD_HASH_SIZE,
                    digestOrThrow().getDigestLength(),
                    postCutover,
                    blockStreamInfo.trailingBlockHashesCompacted());
            blockHashes = appended.window();
            compacted = appended.compacted();
        }

        /**
         * Returns the hash of the block with the given number, or null if it is not available. Note that,
         * <ul>
         *     <li>We never know the hash of the {@code N+1} block currently being created.</li>
         *     <li>We start every block {@code N} by concatenating the {@code N-1} block hash to the trailing
         *     hashes up to block {@code N-2} that were in state at the end of block {@code N-1}.
         * </ul>
         *
         * @param blockNo the block number
         * @return the hash of the block with the given number, or null if it is not available
         */
        @Nullable
        Bytes hashOfBlock(final long blockNo) {
            // The window may be in 48-byte padded mode or compacted 32-byte native mode; the compacted flag gives the
            // stride directly, and realBlockHashByBlockNumber strips any left-padding to recover the real hash.
            return BlockImplUtils.realBlockHashByBlockNumber(
                    blockHashes, blockNumber - 1, blockNo, digestOrThrow().getDigestLength(), compacted);
        }

        /**
         * Returns whether the current trailing window is stored at the active digest's native entry size (its
         * {@code trailing_block_hashes_compacted} flag), to persist into the block's {@link BlockStreamInfo}.
         */
        boolean compacted() {
            return compacted;
        }

        /**
         * Returns the trailing block hashes.
         *
         * @return the trailing block hashes
         */
        Bytes blockHashes() {
            return blockHashes;
        }
    }

    @Override
    public void notify(@NonNull final StateHashedNotification notification) {
        endRoundStateHashes
                .get(notification.round())
                .complete(notification.hash().getBytes());
    }

    @Override
    public void notifyFatalEvent() {
        if (!fatalShutdownRequested) {
            log.fatal("Catastrophic failure signalled; stopping block stream and scheduling a triage flush of "
                    + "open/pending blocks at the next round boundary");
        }
        fatalShutdownRequested = true;
    }

    @Override
    public void awaitFatalShutdown(@NonNull final java.time.Duration timeout) {
        requireNonNull(timeout);
        if (!fatalShutdownRequested) {
            log.warn("awaitFatalShutdown called without a prior notifyFatalEvent; ignoring");
            return;
        }
        if (!roundInProgress) {
            log.fatal("No round in progress at fatal shutdown; flushing open and pending blocks for triage directly");
            flushOpenAndPendingBlocksForTriage();
        } else {
            log.fatal("Awaiting handler-thread triage flush (round in progress) within {}", timeout);
            try {
                fatalShutdownFuture.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                log.fatal("Interrupted while awaiting triage flush", e);
            } catch (final TimeoutException e) {
                log.fatal(
                        "Open in-progress block NOT captured for triage: handler still in a round after {}; "
                                + "flushing already-closed pending blocks only",
                        timeout);
            } catch (final ExecutionException e) {
                log.fatal("Triage flush failed while awaiting it", e);
            }
            flushPendingBlocksOnlyForTriage();
        }
        log.fatal("Block stream fatal shutdown complete");
    }

    /**
     * One-shot, idempotent flush of the in-progress block plus all pending blocks to local disk for triage (e.g. ISS
     * diagnosis).
     */
    private void flushOpenAndPendingBlocksForTriage() {
        synchronized (fatalShutdownLock) {
            if (fatalShutdownFuture.isDone()) {
                return;
            }
            try {
                // Quiesce in-flight writes to the in-progress writer. Done OUTSIDE synchronized(this) on purpose: it
                // joins block-item write tasks on the (common) ForkJoinPool, and the signing callbacks that complete
                // proofs also run on that pool while synchronized(this). Holding the monitor across this join could
                // otherwise starve it if the pool were saturated with those callbacks.
                if (worker != null) {
                    try {
                        worker.sync();
                    } catch (final Exception e) {
                        log.fatal("Failed to sync in-flight block items before triage flush", e);
                    }
                }
                // Only the pending-block drain shares writers with finishProofWithSignature, so only it needs the lock.
                synchronized (this) {
                    drainAndFlushPendingBlocks();
                }
                // The in-progress writer is handler-owned (quiesced above) and is never touched by signing callbacks,
                // so it can be flushed without the monitor. flushIncompleteBlock persists the open, unproven block as
                // a ".open.gz" triage artifact (in every writer mode, incl. gRPC) that is never auto-recovered.
                if (writer != null) {
                    log.fatal("Flushing in-progress block {} to disk for triage", blockNumber);
                    try {
                        final Path flushed = writer.flushIncompleteBlock();
                        if (flushed != null) {
                            flushedTriageBlockFiles.add(flushed);
                        }
                    } catch (final Exception e) {
                        log.fatal("Failed to flush in-progress block {}", blockNumber, e);
                    }
                    writer = null;
                }
                worker = null;
            } finally {
                fatalShutdownFuture.complete(null);
            }
        }
    }

    /**
     * Status-thread fallback used by {@link #awaitFatalShutdown} when the handler thread does not reach a round
     * boundary within the timeout. Flushes ONLY already-closed pending blocks (their writers are quiescent once
     * enqueued); it never touches the handler-owned in-progress {@code writer}/{@code worker}, so it is race-free
     * from the status thread. No-op if the handler flush already drained the queue.
     */
    private void flushPendingBlocksOnlyForTriage() {
        synchronized (this) {
            drainAndFlushPendingBlocks();
        }
    }

    /**
     * Drains {@code pendingBlocks}, flushing each to disk as a recoverable pending block and keeping the pending-proof
     * bookkeeping consistent (so a freeze waiting on {@link #pendingBlockProofsFuture()} does not hang). Callers must
     * hold {@code synchronized(this)} to exclude {@link #finishProofWithSignature}.
     */
    private void drainAndFlushPendingBlocks() {
        PendingBlock block;
        while ((block = pendingBlocks.poll()) != null) {
            log.fatal("Flushing pending block #{} to disk before fatal shutdown", block.number());
            try {
                final Path flushed = block.writer().flushPendingBlock(block.asPendingProof());
                if (flushed != null) {
                    flushedTriageBlockFiles.add(flushed);
                }
            } catch (final Exception e) {
                log.fatal("Failed to flush pending block #{}", block.number(), e);
            }
            markPendingBlockProofComplete(block);
        }
    }

    @Override
    @NonNull
    public List<Path> flushedTriageBlockFiles() {
        return List.copyOf(flushedTriageBlockFiles);
    }

    @Override
    public @NonNull CompletableFuture<Void> pendingBlockProofsFuture() {
        synchronized (pendingBlockProofsFutureLock) {
            if (pendingBlockProofCount.get() == 0) {
                return CompletableFuture.completedFuture(null);
            }
            if (pendingBlockProofsFuture == null || pendingBlockProofsFuture.isDone()) {
                pendingBlockProofsFuture = new CompletableFuture<>();
                pendingBlockProofsFutureRequested = false;
                log.warn(
                        "Recreated pending block proofs future while {} block proofs are pending",
                        pendingBlockProofCount.get());
            }
            if (!pendingBlockProofsFutureRequested) {
                final var oldestPendingBlock = pendingBlocks.peek();
                log.info(
                        "Freeze completion is waiting for {} pending block proof(s); oldestPendingBlock={}",
                        pendingBlockProofCount.get(),
                        oldestPendingBlock == null ? "<unknown>" : oldestPendingBlock.number());
                pendingBlockProofsFutureRequested = true;
            }
            return pendingBlockProofsFuture;
        }
    }

    /**
     * Returns the verification key followed by the bytes identifying a hinTS signature's signer set, or null if the
     * signature has no such bytes.
     */
    private static @Nullable Bytes signerSetOf(@NonNull final Bytes verificationKey, @NonNull final Bytes signature) {
        final var identity = HintsLibrary.signerSetIdentity(signature);
        return identity == null ? null : verificationKey.append(identity);
    }

    /**
     * Counts whether a written proof's signer set is the same as the previously written proof's. Must be called
     * while holding this object's lock, as from {@link #finishProofWithSignature}.
     */
    private void countProofSignerSet(@Nullable final Bytes signerSet) {
        if (signerSet == null) {
            return;
        }
        if (signerSet.equals(lastProofSignerSet)) {
            signerSetReusedCounter.increment();
        } else {
            if (lastProofSignerSet != null) {
                signerSetChangedCounter.increment();
            }
            lastProofSignerSet = signerSet;
        }
    }

    private void trackLatestBlockSigningFuture(
            final long blockNumber, @NonNull final CompletableFuture<Void> submissionFuture) {
        requireNonNull(submissionFuture);
        synchronized (latestBlockSigningFutureLock) {
            latestBlockSigningBlockNumber = blockNumber;
            latestBlockSigningFuture = submissionFuture.thenApply(ignore -> blockNumber);
        }
    }

    @Override
    public boolean allBlocksSigned() {
        final long latestBlockNumber;
        final CompletableFuture<Long> latestSigningFuture;
        synchronized (latestBlockSigningFutureLock) {
            latestBlockNumber = latestBlockSigningBlockNumber;
            latestSigningFuture = latestBlockSigningFuture;
        }
        try {
            return latestSigningFuture.isDone()
                    && latestSigningFuture.getNow(NO_BLOCK_SIGNING_REQUESTED) == latestBlockNumber;
        } catch (final CancellationException | CompletionException e) {
            return false;
        }
    }

    @Override
    public void trackEventHash(@NonNull Hash eventHash) {
        eventIndexInBlock.put(eventHash, eventIndex++);
    }

    @Override
    public Optional<Integer> getEventIndex(@NonNull Hash eventHash) {
        return Optional.ofNullable(eventIndexInBlock.get(eventHash));
    }

    private BlockItem flushChangesFromListener(@NonNull final BoundaryStateChangeListener boundaryStateChangeListener) {
        final var stateChanges = new StateChanges(lastUsedTime, boundaryStateChangeListener.allStateChanges());
        boundaryStateChangeListener.reset();
        return BlockItem.newBuilder().stateChanges(stateChanges).build();
    }

    /**
     * Resets the hashers for the block root tree's per-block sub-trees (branches 4-8, see
     * {@link BlockRootTree}).
     * Since these subtrees only contain data specific to the current block, they need to be reset whenever a
     * new block starts.
     */
    private void resetSubtrees() {
        // Branch 4
        consensusHeaderHasher = new IncrementalStreamingHasher(digestOrThrow(), List.of(), 0);
        // Branch 5
        inputTreeHasher = new IncrementalStreamingHasher(digestOrThrow(), List.of(), 0);
        // Branch 6
        outputTreeHasher = new IncrementalStreamingHasher(digestOrThrow(), List.of(), 0);
        // Branch 7
        stateChangesHasher = new IncrementalStreamingHasher(digestOrThrow(), List.of(), 0);
        // Branch 8
        traceDataHasher = new IncrementalStreamingHasher(digestOrThrow(), List.of(), 0);
    }

    /**
     * Emits a decoded dump of the trailing-hash windows at the block digest transition (e.g. SHA-384 -> SHA-256).
     * Logs a BEFORE snapshot (the window entering the transition block) now, and an AFTER snapshot (the window
     * entering the following block) on the next call. The previous block's digest length is seeded from the
     * incoming consensus header root on the first block so a transition that coincides with a restart is still
     * detected.
     *
     * <p>The block-stream cutover is logged separately, by {@code V0740BlockStreamSchema.restart}, which can see
     * the genuine pre-cutover window before it overwrites it (this restarted node cannot).
     *
     * @param blockStreamInfo the trailing hashes as of the end of the previous block (i.e. entering this block)
     */
    private void logTrailingHashTransitions(@NonNull final BlockStreamInfo blockStreamInfo) {
        final int activeDigestLength = digestOrThrow().getDigestLength();
        if (pendingTransitionLabel != null) {
            log.info(
                    "{}",
                    BlockImplUtils.describeTrailingWindows(
                            pendingTransitionLabel,
                            blockStreamInfo.trailingBlockHashes(),
                            blockStreamInfo.trailingOutputHashes(),
                            blockStreamInfo.blockNumber(),
                            activeDigestLength));
            pendingTransitionLabel = null;
        }
        if (previousDigestLength == -1) {
            // The stored consensus header root was hashed with the previous block's digest (empty at genesis); the
            // output window can't tell, since a cutover seed holds 48-byte record hashes on any digest
            final int storedLength =
                    (int) blockStreamInfo.consensusHeaderRootHash().length();
            previousDigestLength = storedLength == 0 ? activeDigestLength : storedLength;
        }
        if (previousDigestLength != activeDigestLength) {
            final String t =
                    "SHA-" + (previousDigestLength * 8) + " -> SHA-" + (activeDigestLength * 8) + " transition";
            // Decode the BEFORE snapshot in the prior era's digest length so it reads truthfully (e.g. a native
            // 48-byte SHA-384 window), rather than as a "pre-compaction" window of the new, shorter digest.
            log.info(
                    "{}",
                    BlockImplUtils.describeTrailingWindows(
                            "BEFORE " + t,
                            blockStreamInfo.trailingBlockHashes(),
                            blockStreamInfo.trailingOutputHashes(),
                            blockStreamInfo.blockNumber(),
                            previousDigestLength));
            pendingTransitionLabel = "AFTER " + t;
        }
        previousDigestLength = activeDigestLength;
    }

    private DigestType digestType() {
        return configProvider
                .getConfiguration()
                .getConfigData(BlockStreamConfig.class)
                .digestType();
    }

    private MessageDigest digestOrThrow() {
        return CommonUtils.digestOrThrow(digestType());
    }

    private Bytes hashOfZero() {
        return BlockStreamManager.hashOfZero(configProvider
                .getConfiguration()
                .getConfigData(BlockStreamConfig.class)
                .digestType());
    }

    private BlockHashAlgorithm blockHashAlgorithm() {
        return configProvider
                                .getConfiguration()
                                .getConfigData(BlockStreamConfig.class)
                                .digestType()
                        == DigestType.SHA_256
                ? SHA2_256
                : SHA2_384;
    }

    /**
     * Fills the {@link BlockRootTree} branches with this block's sub-tree roots and computes its root hash.
     * Since it's not known whether the pending proof will be directly signed at this point in the block's
     * lifecycle, the sibling hashes required for an indirect proof are also computed.
     * <p>
     * All of these values have already been hashed, whether as a leaf node (prefixed with
     * {@link BlockImplUtils#LEAF_PREFIX}) or as an internal node (prefixed with
     * {@link BlockImplUtils#INTERNAL_NODE_PREFIX}), so they are not hashed again until combined with
     * another hash.
     * <p>
     * At the genesis block {@code prevBlockHash} is {@link BlockStreamManager#HASH_OF_ZERO_384}; for all other
     * blocks it is the previous block's root hash.
     * @return the block root hash and all possibly-required sibling hashes, ordered from bottom (the
     * branch level) to top (the root)
     */
    private BlockRootTreeHasher.RootAndSiblingHashes combine(
            @NonNull final Bytes prevBlockHash,
            @NonNull final Bytes prevBlockRootsHash,
            @NonNull final Bytes startingStateHash,
            @NonNull final Bytes consensusHeaderHash,
            @NonNull final Bytes inputsHash,
            @NonNull final Bytes outputsHash,
            @NonNull final Bytes stateChangesHash,
            @NonNull final Bytes traceDataHash,
            @NonNull final Timestamp firstConsensusTimeOfCurrentBlock) {
        requireNonNull(prevBlockHash);
        final var timestampLeafHash =
                BlockImplUtils.hashLeaf(digestOrThrow(), Timestamp.PROTOBUF.toBytes(firstConsensusTimeOfCurrentBlock));
        return BlockRootTree.computeRootAndSiblings(
                digestType(),
                timestampLeafHash,
                prevBlockHash,
                prevBlockRootsHash,
                startingStateHash,
                consensusHeaderHash,
                inputsHash,
                outputsHash,
                stateChangesHash,
                traceDataHash);
    }

    private static Instant firstConsensusTimestampOf(final Round round) {
        for (final ConsensusEvent consensusEvent : round.getConsensusEvents()) {
            final var eventTimestamp = consensusEvent.getConsensusTimestamp();
            if (eventTimestamp != null && eventTimestamp.isAfter(Instant.EPOCH)) {
                return eventTimestamp;
            }
        }
        // No events with valid timestamps; fall back to round's consensus timestamp
        return round.getConsensusTimestamp();
    }

    private static int maxReadDepth(@NonNull final Configuration config) {
        requireNonNull(config);
        return config.getConfigData(BlockStreamConfig.class).maxReadDepth();
    }

    private static int maxReadBytesSize(@NonNull final Configuration config) {
        requireNonNull(config);
        return config.getConfigData(BlockStreamConfig.class).maxReadBytesSize();
    }

    /**
     * Returns true iff the following persistent-state and configuration safeguards are met:
     * <ul>
     *     <li>The {@code enableCutover} flag is set to true</li>
     *     <li>The preview {@code BlockStreamInfo} object has been overwritten with the real wrapped record
     *     block hash (i.e. cutover) data from {@code BlockInfo}</li>
     *     <li>{@code BlockInfo.previewStreamOverwritten} has been marked as true</li>
     *     <li>{@code BlockStreamInfo.blockNumber} is equal to {@code BlockInfo.lastBlockNumber}</li>
     * </ul>
     *
     * <p>The caller separately requires the authoritative, non-persisted signal that the schema overwrite executed
     * during this startup. Equal block numbers alone are insufficient because record and block streams can continue
     * advancing in lockstep after cutover.
     *
     * <p>If any of these safeguards are not met this method returns false, indicating that the block stream manager
     * should proceed with normal initialization.
     */
    private static boolean loadCutoverData(final boolean cutoverEnabled, final @NonNull State state) {
        if (!cutoverEnabled) {
            log.info("Cutover not enabled, skipping cutover init logic");
            return false;
        }
        final var blockInfo = state.getReadableStates(BlockRecordService.NAME)
                .<BlockInfo>getSingleton(BLOCKS_STATE_ID)
                .get();
        if (blockInfo == null || !blockInfo.previewStreamOverwritten()) {
            log.info(
                    "Preview block stream info not overwritten, skipping cutover init logic (previewStreamOverwritten={})",
                    blockInfo != null ? false : "null");
            return false;
        }

        final var blockStreamInfo = state.getReadableStates(BlockStreamService.NAME)
                .<BlockStreamInfo>getSingleton(BLOCK_STREAM_INFO_STATE_ID)
                .get();
        if (blockStreamInfo == null || blockStreamInfo.blockNumber() != blockInfo.lastBlockNumber()) {
            log.info(
                    "Block streams cutover data already superseded (bsi#{} vs bi#{}), using normal init path",
                    blockStreamInfo != null ? blockStreamInfo.blockNumber() : "null",
                    blockInfo.lastBlockNumber());
            return false;
        }
        return true;
    }
}
