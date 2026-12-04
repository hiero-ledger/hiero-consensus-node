// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.bdd.junit.support.validators.block;

import static com.hedera.hapi.block.stream.output.StateIdentifier.STATE_ID_FILES;
import static com.hedera.hapi.block.stream.output.StateIdentifier.STATE_ID_LEDGER_ID;
import static com.hedera.hapi.node.base.HederaFunctionality.HINTS_PARTIAL_SIGNATURE;
import static com.hedera.hapi.node.base.HederaFunctionality.LEDGER_ID_PUBLICATION;
import static com.hedera.hapi.util.HapiUtils.asInstant;
import static com.hedera.node.app.hapi.utils.CommonPbjConverters.MAX_PBJ_RECORD_SIZE;
import static com.hedera.node.app.hapi.utils.CommonUtils.noThrowHashOf;
import static com.hedera.node.app.hapi.utils.CommonUtils.sha256DigestOrThrow;
import static com.hedera.node.app.hapi.utils.CommonUtils.sha384DigestOrThrow;
import static com.hedera.node.app.hapi.utils.blocks.BlockStreamUtils.stateNameOf;
import static com.hedera.node.app.history.impl.HistoryLibraryImpl.WRAPS;
import static com.hedera.node.app.service.entityid.impl.schemas.V0590EntityIdSchema.ENTITY_COUNTS_STATE_ID;
import static com.hedera.pbj.runtime.Codec.DEFAULT_MAX_DEPTH;
import static com.hedera.services.bdd.junit.hedera.ExternalPath.*;
import static com.hedera.services.bdd.junit.hedera.NodeSelector.byNodeId;
import static com.hedera.services.bdd.junit.hedera.utils.WorkingDirUtils.STATE_METADATA_FILE;
import static com.hedera.services.bdd.junit.hedera.utils.WorkingDirUtils.workingDirFor;
import static com.hedera.services.bdd.junit.support.validators.block.RootHashUtils.extractRootMnemonic;
import static com.hedera.services.bdd.spec.HapiPropertySource.inPriorityOrder;
import static com.hedera.services.bdd.spec.TargetNetworkType.SUBPROCESS_NETWORK;
import static com.swirlds.platform.system.InitTrigger.GENESIS;
import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.hedera.cryptography.hints.HintsLibraryBridge;
import com.hedera.cryptography.tss.TSS;
import com.hedera.hapi.block.stream.Block;
import com.hedera.hapi.block.stream.BlockItem;
import com.hedera.hapi.block.stream.BlockProof;
import com.hedera.hapi.block.stream.MerkleSiblingHash;
import com.hedera.hapi.block.stream.output.BlockFooter;
import com.hedera.hapi.block.stream.output.SingletonUpdateChange;
import com.hedera.hapi.block.stream.output.StateChanges;
import com.hedera.hapi.block.stream.output.StateIdentifier;
import com.hedera.hapi.node.base.BlockHashAlgorithm;
import com.hedera.hapi.node.base.Timestamp;
import com.hedera.hapi.node.state.blockrecords.BlockInfo;
import com.hedera.hapi.node.state.entity.EntityCounts;
import com.hedera.hapi.node.state.primitives.ProtoBytes;
import com.hedera.hapi.node.tss.LedgerIdPublicationTransactionBody;
import com.hedera.node.app.ServicesMain;
import com.hedera.node.app.blocks.BlockStreamManager;
import com.hedera.node.app.blocks.impl.BlockImplUtils;
import com.hedera.node.app.blocks.impl.IncrementalStreamingHasher;
import com.hedera.node.app.config.BootstrapConfigProviderImpl;
import com.hedera.node.app.hapi.utils.blocks.BlockStreamAccess;
import com.hedera.node.app.hapi.utils.blocks.BlockStreamUtils;
import com.hedera.node.app.hapi.utils.blocks.StateChangePartials;
import com.hedera.node.app.hints.HintsLibrary;
import com.hedera.node.app.hints.impl.HintsLibraryImpl;
import com.hedera.node.app.history.HistoryLibrary;
import com.hedera.node.app.history.impl.HistoryLibraryImpl;
import com.hedera.node.app.info.DiskStartupNetworks;
import com.hedera.node.app.records.BlockRecordService;
import com.hedera.node.app.service.entityid.EntityIdService;
import com.hedera.node.config.data.VersionConfig;
import com.hedera.pbj.runtime.Codec;
import com.hedera.pbj.runtime.ParseException;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.hedera.services.bdd.junit.hedera.subprocess.SubProcessNetwork;
import com.hedera.services.bdd.junit.support.BlockStreamValidator;
import com.hedera.services.bdd.junit.support.translators.inputs.TransactionParts;
import com.hedera.services.bdd.spec.HapiSpec;
import com.hedera.services.bdd.spec.props.JutilPropertySource;
import com.swirlds.base.time.Time;
import com.swirlds.state.StateLifecycleManager;
import com.swirlds.state.lifecycle.Service;
import com.swirlds.state.merkle.VirtualMapState;
import com.swirlds.state.merkle.VirtualMapStateImpl;
import com.swirlds.state.spi.CommittableWritableStates;
import com.swirlds.state.spi.WritableSingletonState;
import com.swirlds.virtualmap.VirtualMap;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hiero.base.crypto.Cryptography;
import org.hiero.base.crypto.DigestType;
import org.hiero.base.crypto.Hash;
import org.hiero.base.crypto.Mnemonics;
import org.hiero.base.file.FileSystemManager;
import org.hiero.consensus.PathsConfig;
import org.hiero.consensus.fakes.noop.NoOpMetrics;
import org.hiero.consensus.main.model.NodeId;
import org.junit.jupiter.api.Assertions;

/**
 * A validator that asserts the state changes in the block stream, when applied directly to a {@link VirtualMapState}
 * initialized with the genesis {@link Service} schemas, match every block's starting state hash
 * and result in the given final root hash.
 */
@SuppressWarnings("removal")
public class StateChangesValidator implements BlockStreamValidator {

    private static final Logger logger = LogManager.getLogger(StateChangesValidator.class);
    private static final long DEFAULT_HINTS_THRESHOLD_DENOMINATOR = 2;
    private static final SplittableRandom RANDOM = new SplittableRandom(System.currentTimeMillis());
    public static final AtomicBoolean AT_LEAST_ONE_WRAPS_ASSERTION_ENABLED = new AtomicBoolean(true);
    public static final AtomicBoolean ADAPTIVE_SIGNATURE_CHECKS_ENABLED = new AtomicBoolean(false);
    // The saved-state root hash in the state-metadata file is the platform signed-state Merkle root, hashed with the
    // platform digest Cryptography.DEFAULT_DIGEST_TYPE. That is a distinct knob from the block-stream digest
    // (BlockStreamConfig.digestType): the SHA-384 -> SHA-256 cutover flips BOTH together in production (two coupled
    // changes: the DEFAULT_DIGEST_TYPE constant and the blockStream.digestType property), so keying off
    // DEFAULT_DIGEST_TYPE here tracks the state-hash length (48 -> 32) in lockstep with that rollout. The two can also
    // be set independently for testing; this
    // field correctly follows the platform/state digest regardless, since it sizes the state-metadata hash, not a
    // block hash.
    private static final int HASH_SIZE = Cryptography.DEFAULT_DIGEST_TYPE.digestLength();

    private static final int HINTS_VERIFICATION_KEY_LENGTH = HintsLibraryImpl.VK_LENGTH;

    /**
     * The probability that the validator will verify an intermediate block proof; we always verify the first and
     * the last one that has an available block proof. (The blocks immediately preceding a freeze will not have proofs.)
     */
    private static final double PROOF_VERIFICATION_PROB = 0.05;

    private static final int HINTS_SIGNATURE_LENGTH = HintsLibraryImpl.SIGNATURE_LENGTH;
    /**
     * Must match the private constant in {@code com.hedera.cryptography.tss.TSS}.
     */
    private static final int COMPRESSED_WRAPS_PROOF_LENGTH = 11368;

    private static final Pattern NUMBER_PATTERN = Pattern.compile("\\d+");

    private final long hintsThresholdDenominator;
    // The digest in effect for the block currently being validated. Starts at the configured value but switches
    // when a block header declares a different hash algorithm (e.g. SHA-384 -> SHA-256), mirroring the node.
    private DigestType digestType;

    // Snapshot of the cross-block "all previous blocks" tree as it stood just before the most recent block hash was
    // folded in, plus that hash. On a digest switch this lets the validator mirror the node: the node restores the
    // persisted intermediate tree (which EXCLUDES the last block) and re-folds the last block's hash under the NEW
    // digest (BlockStreamManagerImpl.init). Reseeding from the already-folded state instead would compute a
    // sibling-pair fold at an odd insertion under the OLD digest and diverge from the producer.
    private List<Bytes> preFoldIntermediateState = List.of();
    private long preFoldLeafCount = 0;
    private Bytes lastFoldedBlockHash = null;

    private final boolean assertAtLeastOneWraps;
    private final Hash initializedGenesisStateHash;
    private final Path pathToNode0SwirldsLog;
    private final Bytes expectedRootHash;
    private final StateChangesSummary stateChangesSummary = new StateChangesSummary(new TreeMap<>());
    private final Map<String, Set<Object>> entityChanges = new LinkedHashMap<>();
    private final StateLifecycleManager<VirtualMapState, VirtualMap> stateLifecycleManager;

    private Instant lastStateChangesTime;
    private StateChanges lastStateChanges;
    private VirtualMapState state;

    @Nullable
    private Bytes ledgerIdFromState;

    /**
     * Whether the state changes being applied are from the genesis block.
     */
    private boolean applyingGenesisBlock;

    /**
     * Whether the ledger id was already set in the genesis block, as when a network warm-starts from TSS
     * fixtures in its startup network; such a ledger id is never published in a ledger id publication.
     */
    private boolean ledgerIdSetAtGenesis;

    @Nullable
    private LedgerIdPublicationTransactionBody ledgerIdPublication;

    @Nullable
    private final HintsLibrary hintsLibrary;

    @Nullable
    private final HistoryLibrary historyLibrary;

    @NonNull
    private final Supplier<IndirectProofSequenceValidator> proofSeqFactory;

    private final CutoverEnabled cutoverEnabled;

    @Nullable
    private final Path preservedPreviewBlocksDir;

    private final Map<Bytes, Set<Long>> signers = new HashMap<>();
    private final Map<Bytes, Long> blockNumbers = new HashMap<>();

    private boolean observedCompressedWrapsProof;

    /**
     * Tracks a sequence of indirect state proofs preceding a signed block proof. This field should <b>not</b>
     * be used to track non-contiguous state proofs.
     */
    @Nullable
    private IndirectProofSequenceValidator indirectProofSeq;

    public enum HintsEnabled {
        YES,
        NO
    }

    public enum HistoryEnabled {
        YES,
        NO
    }

    public enum StateProofsEnabled {
        YES,
        NO
    }

    public enum CutoverEnabled {
        YES,
        NO
    }

    static void main() {
        final var node0Dir = Paths.get("hedera-node/test-clients")
                .resolve(workingDirFor(0, "hapi"))
                .toAbsolutePath()
                .normalize();
        // 3 if debugging most PR checks, 4 if debugging the HAPI (Restart) check
        final long hintsThresholdDenominator = 3;
        final long shard = 11;
        final long realm = 12;
        final var validator = new StateChangesValidator(
                Bytes.fromHex(
                        "50ea5c2588457b952dba215bcefc5f54a1b87c298e5c0f2a534a8eb7177354126c55ee5c23319187e964443e4c17c007"),
                node0Dir.resolve("output/swirlds.log"),
                node0Dir.resolve("data/config"),
                HintsEnabled.YES,
                HistoryEnabled.YES,
                hintsThresholdDenominator,
                false,
                StateProofsEnabled.NO,
                shard,
                realm,
                CutoverEnabled.NO,
                null,
                DigestType.valueOf(System.getProperty("blockStream.digestType", "SHA_384")));
        final var blocks = BlockStreamAccess.BLOCK_STREAM_ACCESS.readBlocks(
                node0Dir.resolve("data/blockStreams/block-%d.%d.3".formatted(shard, realm)));
        validator.validateBlocks(blocks);
    }

    public static final Factory FACTORY = new Factory() {
        @NonNull
        @Override
        public BlockStreamValidator create(@NonNull final HapiSpec spec) {
            return newValidatorFor(spec);
        }

        @Override
        public boolean appliesTo(@NonNull HapiSpec spec) {
            // Embedded networks don't have saved states or a Merkle tree to validate hashes against
            return spec.targetNetworkOrThrow().type() == SUBPROCESS_NETWORK;
        }
    };

    /**
     * Constructs a validator that will assert the state changes in the block stream are consistent with the
     * root hash found in the latest saved state directory from a node targeted by the given spec.
     *
     * @param spec the spec
     * @return the validator
     */
    public static StateChangesValidator newValidatorFor(@NonNull final HapiSpec spec) {
        requireNonNull(spec);
        final var latestStateDir = findMaybeLatestSavedStateFor(spec);
        if (latestStateDir == null) {
            throw new AssertionError("No saved state directory found");
        }
        final var rootHash = findRootHashFrom(latestStateDir.resolve(STATE_METADATA_FILE));
        if (rootHash == null) {
            throw new AssertionError("No root hash found in state metadata file");
        }
        if (!(spec.targetNetworkOrThrow() instanceof SubProcessNetwork subProcessNetwork)) {
            throw new IllegalArgumentException("Cannot validate state changes for an embedded network");
        }

        final var node0 = subProcessNetwork.getRequiredNode(byNodeId(0));
        // Read TSS config from the node's actual application.properties so that properties written
        // by copyBootstrapAssets() (e.g. from configuration/dev) are respected. Fall back to
        // spec.startupProperties() for anything not explicitly in the file
        final var nodeStartupProperties = inPriorityOrder(
                new JutilPropertySource(node0.getExternalPath(APPLICATION_PROPERTIES)), spec.startupProperties());
        final boolean isHintsEnabled = nodeStartupProperties.getBoolean("tss.hintsEnabled");
        final boolean isHistoryEnabled = nodeStartupProperties.getBoolean("tss.historyEnabled");
        final boolean stateProofsEnabled = nodeStartupProperties.getBoolean("block.stateproof.verification.enabled");
        final boolean adaptiveChecksEnabled = ADAPTIVE_SIGNATURE_CHECKS_ENABLED.get();
        // When forceMockSignatures=true, nodes hash with the block-stream digest instead of signing with TSS.
        // The TSS libraries cannot verify these hashes, so skip them unless adaptive checks are enabled
        // (which detect and handle digest-sized mock signatures via assertMockSignature()).
        final boolean isForceMockSignatures = nodeStartupProperties.getBoolean("tss.forceMockSignatures");
        final boolean useTssLibraries = !isForceMockSignatures || adaptiveChecksEnabled;
        // Detect if cutover executed by checking for preserved preview blocks on disk
        final Path preservedPreviewBlocksDir =
                node0.metadata().workingDir().resolve("data").resolve("cutover").resolve("preservedPreviewBlocks");
        final boolean isCutoverEnabled = Files.isDirectory(preservedPreviewBlocksDir);
        return new StateChangesValidator(
                rootHash,
                node0.getExternalPath(SWIRLDS_LOG),
                node0.getExternalPath(DATA_CONFIG_DIR),
                (useTssLibraries && (adaptiveChecksEnabled || isHintsEnabled)) ? HintsEnabled.YES : HintsEnabled.NO,
                (useTssLibraries && (adaptiveChecksEnabled || isHistoryEnabled))
                        ? HistoryEnabled.YES
                        : HistoryEnabled.NO,
                Optional.ofNullable(System.getProperty("hapi.spec.hintsThresholdDenominator"))
                        .map(Long::parseLong)
                        .orElse(DEFAULT_HINTS_THRESHOLD_DENOMINATOR),
                Optional.ofNullable(System.getProperty("hapi.spec.assertAtLeastOneWraps"))
                        .map(Boolean::parseBoolean)
                        .orElse(false),
                stateProofsEnabled ? StateProofsEnabled.YES : StateProofsEnabled.NO,
                spec.shard(),
                spec.realm(),
                isCutoverEnabled ? CutoverEnabled.YES : CutoverEnabled.NO,
                preservedPreviewBlocksDir,
                DigestType.valueOf(Optional.ofNullable(nodeStartupProperties.get("blockStream.digestType"))
                        .orElse("SHA_384")));
    }

    public StateChangesValidator(
            @NonNull final Bytes expectedRootHash,
            @NonNull final Path pathToNode0SwirldsLog,
            @NonNull final Path pathToUpgradeSysFilesLoc,
            @NonNull final HintsEnabled hintsEnabled,
            @NonNull final HistoryEnabled historyEnabled,
            final long hintsThresholdDenominator,
            final boolean assertAtLeastOneWraps,
            @NonNull final StateProofsEnabled stateProofsEnabled,
            final long shard,
            final long realm,
            @NonNull final CutoverEnabled cutoverEnabled,
            @Nullable final Path preservedPreviewBlocksDir,
            @NonNull final DigestType digestType) {
        this.expectedRootHash = requireNonNull(expectedRootHash);
        this.pathToNode0SwirldsLog = requireNonNull(pathToNode0SwirldsLog);
        this.hintsThresholdDenominator = hintsThresholdDenominator;
        this.digestType = requireNonNull(digestType);
        this.assertAtLeastOneWraps = assertAtLeastOneWraps;
        this.cutoverEnabled = requireNonNull(cutoverEnabled);
        this.preservedPreviewBlocksDir = preservedPreviewBlocksDir;

        System.setProperty(
                "networkAdmin.upgradeSysFilesLoc",
                pathToUpgradeSysFilesLoc.toAbsolutePath().toString());
        System.setProperty("tss.hintsEnabled", "" + (hintsEnabled == HintsEnabled.YES));
        System.setProperty("tss.historyEnabled", "" + (historyEnabled == HistoryEnabled.YES));
        System.setProperty(
                "block.stateproof.verification.enabled", "" + (stateProofsEnabled == StateProofsEnabled.YES));
        System.setProperty("hedera.shard", String.valueOf(shard));
        System.setProperty("hedera.realm", String.valueOf(realm));

        unarchiveGenesisNetworkJson(pathToUpgradeSysFilesLoc);
        final var bootstrapConfig = new BootstrapConfigProviderImpl().getConfiguration();
        final var versionConfig = bootstrapConfig.getConfigData(VersionConfig.class);
        final var servicesVersion = versionConfig.servicesVersion();
        final var metrics = new NoOpMetrics();
        final var platformConfig = ServicesMain.buildPlatformConfig();
        final var pathsConfig = platformConfig.getConfigData(PathsConfig.class);
        final var fileSystemManager = new FileSystemManager(pathsConfig.savedStateDir(), pathsConfig.tmpDir());
        final var hedera = ServicesMain.newHedera(
                platformConfig, fileSystemManager, metrics, Time.getCurrent(), NodeId.FIRST_NODE_ID);
        this.stateLifecycleManager = hedera.getStateLifecycleManager();
        final var genesisState = hedera.getStateLifecycleManager().getMutableState();
        this.state = stateLifecycleManager.copyMutableState();
        final var genesisStateHash = genesisState.getHash();
        hedera.initializeStatesApi(state, GENESIS, platformConfig);
        final var initializedGenesisState = state;
        this.state = hedera.getStateLifecycleManager().copyMutableState();
        // get the state hash before applying the state changes from current block
        this.initializedGenesisStateHash = initializedGenesisState.getHash();
        assertEquals(genesisStateHash, initializedGenesisStateHash, "Genesis state hash should be empty");
        logger.info("Genesis state hash was empty - {}", genesisStateHash);
        this.hintsLibrary = (hintsEnabled == HintsEnabled.YES) ? new HintsLibraryImpl() : null;
        this.historyLibrary = (historyEnabled == HistoryEnabled.YES) ? new HistoryLibraryImpl() : null;
        this.proofSeqFactory = (stateProofsEnabled == StateProofsEnabled.YES)
                ? () -> new IndirectProofSequenceValidator(this.digestType)
                : () -> null;

        logger.info("Registered all Service and migrated state definitions to version {}", servicesVersion);
    }

    @Override
    public void validateBlocks(@NonNull final List<Block> blocks) {
        logger.info("Beginning validation of expected root hash {}", expectedRootHash);
        var previousBlockHash = BlockStreamManager.hashOfZero(digestType);
        var startOfStateHash = requireNonNull(initializedGenesisStateHash).getBytes();
        var incrementalBlockHashes = new IncrementalStreamingHasher(digest(), List.of(), 0);

        // If cutover is enabled, first process preview blocks for state changes and hash chain
        if (cutoverEnabled == CutoverEnabled.YES && preservedPreviewBlocksDir != null) {
            logger.info("Cutover enabled, reading preserved preview blocks from {}", preservedPreviewBlocksDir);
            final var previewBlocks =
                    BlockStreamAccess.BLOCK_STREAM_ACCESS.readBlocksIgnoringMarkers(preservedPreviewBlocksDir);
            logger.info("Read {} preview blocks", previewBlocks.size());

            for (final var block : previewBlocks) {
                final var previewState = state;
                this.state = stateLifecycleManager.copyMutableState();
                startOfStateHash = requireNonNull(previewState.getHash()).getBytes();
                validateStartOfBlockStateHash(block, startOfStateHash);

                // A preview block may be the SHA-384 -> SHA-256 transition block; adopt its declared digest.
                // The preview loop folds every footer-bearing block, so its transition predecessor is always folded.
                incrementalBlockHashes = withBlockDigest(block, incrementalBlockHashes, false);
                // Apply state changes from preview blocks to build up state
                long eventNodeId = -1;
                for (final var item : block.items()) {
                    if (item.hasStateChanges()) {
                        final var changes = item.stateChangesOrThrow();
                        lastStateChanges = changes;
                        lastStateChangesTime = asInstant(changes.consensusTimestampOrThrow());
                        applyStateChanges(changes);
                    } else if (item.hasEventHeader()) {
                        eventNodeId =
                                item.eventHeaderOrThrow().eventCoreOrThrow().creatorNodeId();
                    } else if (item.hasSignedTransaction()) {
                        observeSignedTransaction(item, eventNodeId);
                    }
                }

                // Verify preview block hash chain
                if (block.items().stream().anyMatch(BlockItem::hasBlockFooter)) {
                    final var footer = block.items().stream()
                            .filter(BlockItem::hasBlockFooter)
                            .findFirst()
                            .orElseThrow()
                            .blockFooterOrThrow();
                    assertEquals(
                            previousBlockHash,
                            footer.previousBlockRootHash(),
                            "Preview block footer previousBlockRootHash mismatch");

                    // Compute preview block root hash using the same structure
                    final var blockNum = block.items().stream()
                            .filter(BlockItem::hasBlockHeader)
                            .findFirst()
                            .map(item -> item.blockHeaderOrThrow().number())
                            .orElse(-1L);
                    final var blockTimestamp = block.items().stream()
                            .filter(BlockItem::hasBlockHeader)
                            .findFirst()
                            .map(item -> item.blockHeaderOrThrow().blockTimestamp())
                            .orElse(null);

                    if (blockTimestamp != null) {
                        final IncrementalStreamingHasher previewInputHasher =
                                new IncrementalStreamingHasher(digest(), List.of(), 0);
                        final IncrementalStreamingHasher previewOutputHasher =
                                new IncrementalStreamingHasher(digest(), List.of(), 0);
                        final IncrementalStreamingHasher previewConsensusHasher =
                                new IncrementalStreamingHasher(digest(), List.of(), 0);
                        final IncrementalStreamingHasher previewStateChangesHasher =
                                new IncrementalStreamingHasher(digest(), List.of(), 0);
                        final IncrementalStreamingHasher previewTraceDataHasher =
                                new IncrementalStreamingHasher(digest(), List.of(), 0);
                        for (final var item : block.items()) {
                            hashSubTrees(
                                    item,
                                    previewInputHasher,
                                    previewOutputHasher,
                                    previewConsensusHasher,
                                    previewStateChangesHasher,
                                    previewTraceDataHasher);
                        }
                        final var previewStateChangesHash = Bytes.wrap(previewStateChangesHasher.computeRootHash());
                        final var previewRootAndSiblings = computeBlockHash(
                                blockTimestamp,
                                previousBlockHash,
                                incrementalBlockHashes,
                                startOfStateHash,
                                previewInputHasher,
                                previewOutputHasher,
                                previewConsensusHasher,
                                previewStateChangesHash,
                                previewTraceDataHasher);
                        previousBlockHash = previewRootAndSiblings.blockRootHash();
                        foldBlockHash(incrementalBlockHashes, previousBlockHash);
                        logger.info("Preview block #{}: hash verified", blockNum);
                    }
                }
            }
            logger.info(
                    "Finished processing {} preview blocks, transitioning to post-cutover blocks",
                    previewBlocks.size());

            // At the cutover boundary, reinitialize hash state from the first post-cutover
            // block's BlockInfo
            final var firstPostCutoverBlock = blocks.getFirst();
            final var priorBlockInfo = state.getReadableStates(BlockRecordService.NAME)
                    .<BlockInfo>getSingleton(StateIdentifier.STATE_ID_BLOCKS.protoOrdinal())
                    .get();
            final var blockInfo = BlockStreamAccess.computeSingletonValueFromUpdates(
                    List.of(firstPostCutoverBlock),
                    SingletonUpdateChange::blockInfoValue,
                    StateIdentifier.STATE_ID_BLOCKS.protoOrdinal(),
                    priorBlockInfo == null
                            ? null
                            : SingletonUpdateChange.newBuilder()
                                    .blockInfoValue(priorBlockInfo)
                                    .build());
            if (blockInfo != null
                    && blockInfo.previousWrappedRecordBlockRootHash() != null
                    && !blockInfo.previousWrappedRecordBlockRootHash().equals(Bytes.EMPTY)) {
                logger.info(
                        """
                                Reinitializing hash state at cutover boundary from BlockInfo:
                                  previousWrappedRecordBlockRootHash={}
                                  wrappedIntermediateCount={}
                                  wrappedIntermediateLeafCount={}""",
                        blockInfo.previousWrappedRecordBlockRootHash().toHex(),
                        blockInfo.wrappedIntermediatePreviousBlockRootHashes().size(),
                        blockInfo.wrappedIntermediateBlockRootsLeafCount());
                previousBlockHash = blockInfo.previousWrappedRecordBlockRootHash();
                // Rebuild the incremental block hashes tree from wrapped intermediate hashes, using the digest the
                // first post-cutover block declares (the digest may have changed during the preview blocks).
                digestType = blockDigestOf(firstPostCutoverBlock);
                incrementalBlockHashes = new IncrementalStreamingHasher(
                        digest(),
                        blockInfo.wrappedIntermediatePreviousBlockRootHashes().stream()
                                .map(Bytes::toByteArray)
                                .toList(),
                        blockInfo.wrappedIntermediateBlockRootsLeafCount());
                foldBlockHash(incrementalBlockHashes, blockInfo.previousWrappedRecordBlockRootHash());
            } else {
                throw new AssertionError(
                        "Cutover enabled but first post-cutover block has no BlockInfo with wrapped hashes");
            }

            // Update startOfStateHash to reflect state after processing all preview blocks
            final var previewState = state;
            this.state = stateLifecycleManager.copyMutableState();
            startOfStateHash = requireNonNull(previewState.getRoot().getHash()).getBytes();
            logger.info("State hash after preview blocks: {}", startOfStateHash.toHex());
        }

        final int n = blocks.size();
        int lastVerifiableIndex = n - 1;
        while (lastVerifiableIndex >= 0
                && !blocks.get(lastVerifiableIndex).items().getLast().hasBlockProof()) {
            lastVerifiableIndex--;
        }
        boolean hashChainBroken = false;
        for (int i = 0; i < n; i++) {
            final var block = blocks.get(i);
            // Adopt the digest this block declares, in case its hash algorithm differs from the previous block's.
            incrementalBlockHashes = withBlockDigest(block, incrementalBlockHashes, hashChainBroken);
            var shouldVerifyProof = shouldVerifyProof(i, lastVerifiableIndex)
                    // Don't leave the at-least-one-WRAPS assertion to sampling what may be a short window of blocks
                    || (!observedCompressedWrapsProof
                            && hintsLibrary != null
                            && historyLibrary != null
                            && carriesCompressedWrapsProof(block));
            if (i != 0) {
                final var stateToBeCopied = state;
                this.state = stateLifecycleManager.copyMutableState();
                startOfStateHash =
                        requireNonNull(stateToBeCopied.getRoot().getHash()).getBytes();
            }
            // Check every block boundary, even when its proof is absent, not sampled, or skipped
            // while recovering the block hash chain after a restart.
            final var footer = validateStartOfBlockStateHash(block, startOfStateHash);
            final IncrementalStreamingHasher inputTreeHasher = new IncrementalStreamingHasher(digest(), List.of(), 0);
            final IncrementalStreamingHasher outputTreeHasher = new IncrementalStreamingHasher(digest(), List.of(), 0);
            final IncrementalStreamingHasher consensusHeaderHasher =
                    new IncrementalStreamingHasher(digest(), List.of(), 0);
            final IncrementalStreamingHasher stateChangesHasher =
                    new IncrementalStreamingHasher(digest(), List.of(), 0);
            final IncrementalStreamingHasher traceDataHasher = new IncrementalStreamingHasher(digest(), List.of(), 0);

            long firstBlockRound = -1;
            long eventNodeId = -1;
            Timestamp firstConsensusTimestamp = null;
            applyingGenesisBlock = block.items().getFirst().blockHeaderOrThrow().number() == 0;
            for (final var item : block.items()) {
                if (firstConsensusTimestamp == null && item.hasBlockHeader()) {
                    firstConsensusTimestamp = item.blockHeaderOrThrow().blockTimestamp();
                    assertTrue(
                            firstConsensusTimestamp != null
                                    && !Objects.equals(firstConsensusTimestamp, Timestamp.DEFAULT),
                            "Block header timestamp is unset");
                }
                if (firstBlockRound == -1 && item.hasRoundHeader()) {
                    firstBlockRound = item.roundHeaderOrThrow().roundNumber();
                }
                if (shouldVerifyProof) {
                    hashSubTrees(
                            item,
                            inputTreeHasher,
                            outputTreeHasher,
                            consensusHeaderHasher,
                            stateChangesHasher,
                            traceDataHasher);
                }
                if (item.hasStateChanges()) {
                    final var changes = item.stateChangesOrThrow();
                    final var at = asInstant(changes.consensusTimestampOrThrow());
                    // (FUTURE) Re-enable after state change ordering is fixed as part of mega-map work
                    if (false && lastStateChanges != null && at.isBefore(requireNonNull(lastStateChangesTime))) {
                        Assertions.fail("State changes are not in chronological order - last changes were \n "
                                + lastStateChanges + "\ncurrent changes are \n  " + changes);
                    }
                    lastStateChanges = changes;
                    lastStateChangesTime = at;
                    applyStateChanges(item.stateChangesOrThrow());
                } else if (item.hasEventHeader()) {
                    eventNodeId = item.eventHeaderOrThrow().eventCoreOrThrow().creatorNodeId();
                } else if (item.hasSignedTransaction()) {
                    observeSignedTransaction(item, eventNodeId);
                }
            }
            assertNotNull(firstConsensusTimestamp, "No parseable timestamp found for block #" + i);

            // An incomplete block (missing proof) can appear in the middle of the list
            // when nodes are restarted and all nodes wrote the block before the async proof arrived
            final long blockNumber =
                    block.items().getFirst().blockHeaderOrThrow().number();
            final boolean blockHasProof = block.items().getLast().hasBlockProof();
            if (i <= lastVerifiableIndex && blockHasProof) {
                assertTrue(
                        block.items().get(block.items().size() - 2).hasBlockFooter(),
                        "Field blockFooter is null for block #" + blockNumber + " at index " + i);
                final var lastBlockItem = block.items().getLast();
                assertTrue(lastBlockItem.hasBlockProof());
                final var blockProof = lastBlockItem.blockProofOrThrow();

                if (hashChainBroken) {
                    // An incomplete block broke the hash chain; add the skipped block's hash
                    // (carried in this block's footer as previousBlockRootHash) to the incremental
                    // hasher so the chain stays in sync for future proof verifications, and skip
                    // proof verification for this block since we don't have its expected predecessor.
                    final var skippedBlockHash = footer.previousBlockRootHash();
                    foldBlockHash(incrementalBlockHashes, skippedBlockHash);
                    shouldVerifyProof = false;
                    hashChainBroken = false;
                } else {
                    assertEquals(
                            previousBlockHash,
                            footer.previousBlockRootHash(),
                            "Previous block hash mismatch for block " + blockProof.block());
                }

                if (shouldVerifyProof) {
                    final var lastStateChange = lastStateChanges.stateChanges().getLast();
                    assertTrue(
                            lastStateChange.hasSingletonUpdate(),
                            "Final state change " + lastStateChange + " does not match expected singleton update type");
                    assertTrue(
                            lastStateChange.singletonUpdateOrThrow().hasBlockStreamInfoValue(),
                            "Final state change " + lastStateChange
                                    + " does not match final block BlockStreamInfo update type");

                    // The state changes hasher already incorporated the last state change, so compute its root hash
                    final var finalStateChangesHash = Bytes.wrap(stateChangesHasher.computeRootHash());

                    final var thisBlockNum =
                            block.items().getFirst().blockHeaderOrThrow().number();
                    final var expectedRootAndSiblings = computeBlockHash(
                            firstConsensusTimestamp,
                            previousBlockHash,
                            incrementalBlockHashes,
                            startOfStateHash,
                            inputTreeHasher,
                            outputTreeHasher,
                            consensusHeaderHasher,
                            finalStateChangesHash,
                            traceDataHasher);
                    final var expectedBlockHash = expectedRootAndSiblings.blockRootHash();
                    blockNumbers.put(expectedBlockHash, thisBlockNum);
                    validateBlockProof(
                            thisBlockNum,
                            firstBlockRound,
                            blockProof,
                            expectedBlockHash,
                            previousBlockHash,
                            firstConsensusTimestamp,
                            expectedRootAndSiblings.siblingHashes());
                    previousBlockHash = expectedBlockHash;
                } else if (i + 1 < n) {
                    // Guard against the last block landing here: the hashChainBroken branch above
                    // forces shouldVerifyProof=false regardless of index, so it may equal n - 1.
                    final var fromFooter = currentBlockHashFromNextBlockFooter(blocks.get(i + 1));
                    if (fromFooter != null) {
                        previousBlockHash = fromFooter;
                    } else {
                        logger.warn(
                                "Could not recover hash of block #{} at index {} from next block's footer; "
                                        + "incremental block-hashes chain may be stale",
                                blockNumber,
                                i);
                    }
                }

                foldBlockHash(incrementalBlockHashes, previousBlockHash);
            } else if (i <= lastVerifiableIndex) {
                logger.warn("Skipping proof verification for incomplete block #{} at index {}", blockNumber, i);
                hashChainBroken = true;
            }
        }
        logger.info("Summary of changes by service:\n{}", stateChangesSummary);

        final var entityCounts =
                state.getWritableStates(EntityIdService.NAME).<EntityCounts>getSingleton(ENTITY_COUNTS_STATE_ID);
        assertEntityCountsMatch(entityCounts);

        // To make sure that VirtualMapMetadata is persisted after all changes from the block stream were applied
        stateLifecycleManager.copyMutableState();
        final var rootHash = requireNonNull(state.getHash()).getBytes();
        logger.info("Validating root hash {} for {}", rootHash, state.getInfoJson());

        if (!expectedRootHash.equals(rootHash)) {
            final var expectedRootMnemonic = getMaybeLastHashMnemonics(pathToNode0SwirldsLog);
            if (expectedRootMnemonic == null) {
                throw new AssertionError("No expected root mnemonic found in " + pathToNode0SwirldsLog);
            }
            final var actualRootMnemonic =
                    Mnemonics.generateMnemonic(state.getRoot().getHash());
            final var errorMsg = new StringBuilder("Hashes did not match for the following states,");

            if (!expectedRootMnemonic.equals(actualRootMnemonic)) {
                errorMsg.append("\n    * ")
                        .append("root mnemonic ")
                        .append(" - expected ")
                        .append(expectedRootMnemonic)
                        .append(", was ")
                        .append(actualRootMnemonic);
            }
            Assertions.fail(errorMsg.toString());
        }

        if (historyLibrary != null) {
            if (ledgerIdPublication != null) {
                assertEquals(ledgerIdFromState, ledgerIdPublication.ledgerId());
            } else {
                assertTrue(ledgerIdSetAtGenesis, "Ledger id not published despite TSS history enabled");
            }
        }
        if (shouldAssertAtLeastOneWraps(assertAtLeastOneWraps) && !observedCompressedWrapsProof) {
            Assertions.fail("Expected at least one verified TSS signature backed by a compressed WRAPS proof");
        }
    }

    static boolean shouldAssertAtLeastOneWraps(final boolean assertAtLeastOneWraps) {
        return assertAtLeastOneWraps && AT_LEAST_ONE_WRAPS_ASSERTION_ENABLED.get();
    }

    private void assertEntityCountsMatch(final WritableSingletonState<EntityCounts> entityCounts) {
        final var actualCounts = requireNonNull(entityCounts.get());
        final var expectedNumAirdrops = entityChanges.getOrDefault(
                stateNameOf(StateIdentifier.STATE_ID_PENDING_AIRDROPS.protoOrdinal()), Set.of());
        final var expectedNumStakingInfos = entityChanges.getOrDefault(
                stateNameOf(StateIdentifier.STATE_ID_STAKING_INFOS.protoOrdinal()), Set.of());
        final var expectedNumContractStorageSlots =
                entityChanges.getOrDefault(stateNameOf(StateIdentifier.STATE_ID_STORAGE.protoOrdinal()), Set.of());
        final var expectedNumTokenRelations =
                entityChanges.getOrDefault(stateNameOf(StateIdentifier.STATE_ID_TOKEN_RELS.protoOrdinal()), Set.of());
        final var expectedNumAccounts =
                entityChanges.getOrDefault(stateNameOf(StateIdentifier.STATE_ID_ACCOUNTS.protoOrdinal()), Set.of());
        final var expectedNumAliases =
                entityChanges.getOrDefault(stateNameOf(StateIdentifier.STATE_ID_ALIASES.protoOrdinal()), Set.of());
        final var expectedNumContractBytecodes =
                entityChanges.getOrDefault(stateNameOf(StateIdentifier.STATE_ID_BYTECODE.protoOrdinal()), Set.of());
        final var expectedNumFiles = entityChanges.getOrDefault(stateNameOf(STATE_ID_FILES.protoOrdinal()), Set.of());
        final var expectedNumNfts =
                entityChanges.getOrDefault(stateNameOf(StateIdentifier.STATE_ID_NFTS.protoOrdinal()), Set.of());
        final var expectedNumNodes =
                entityChanges.getOrDefault(stateNameOf(StateIdentifier.STATE_ID_NODES.protoOrdinal()), Set.of());
        final var expectedNumSchedules = entityChanges.getOrDefault(
                stateNameOf(StateIdentifier.STATE_ID_SCHEDULES_BY_ID.protoOrdinal()), Set.of());
        final var expectedNumTokens =
                entityChanges.getOrDefault(stateNameOf(StateIdentifier.STATE_ID_TOKENS.protoOrdinal()), Set.of());
        final var expectedNumTopics =
                entityChanges.getOrDefault(stateNameOf(StateIdentifier.STATE_ID_TOPICS.protoOrdinal()), Set.of());
        final var expectedNumClprChannels = entityChanges.getOrDefault(
                stateNameOf(StateIdentifier.STATE_ID_CLPR_CHANNELS.protoOrdinal()), Set.of());
        final var expectedNumClprConnectors = entityChanges.getOrDefault(
                stateNameOf(StateIdentifier.STATE_ID_CLPR_CONNECTORS.protoOrdinal()), Set.of());

        assertEquals(expectedNumAirdrops.size(), actualCounts.numAirdrops(), "Airdrop counts mismatch");
        assertEquals(expectedNumTokens.size(), actualCounts.numTokens(), "Token counts mismatch");
        assertEquals(
                expectedNumTokenRelations.size(), actualCounts.numTokenRelations(), "Token relation counts mismatch");
        assertEquals(expectedNumAccounts.size(), actualCounts.numAccounts(), "Account counts mismatch");
        assertEquals(expectedNumAliases.size(), actualCounts.numAliases(), "Alias counts mismatch");
        assertEquals(expectedNumStakingInfos.size(), actualCounts.numStakingInfos(), "Staking info counts mismatch");
        assertEquals(expectedNumNfts.size(), actualCounts.numNfts(), "Nft counts mismatch");

        assertEquals(
                expectedNumContractStorageSlots.size(),
                actualCounts.numContractStorageSlots(),
                "Contract storage slot counts mismatch");
        assertEquals(
                expectedNumContractBytecodes.size(),
                actualCounts.numContractBytecodes(),
                "Contract bytecode counts mismatch");

        assertEquals(expectedNumFiles.size(), actualCounts.numFiles(), "File counts mismatch");
        assertEquals(expectedNumNodes.size(), actualCounts.numNodes(), "Node counts mismatch");
        assertEquals(expectedNumSchedules.size(), actualCounts.numSchedules(), "Schedule counts mismatch");
        assertEquals(expectedNumTopics.size(), actualCounts.numTopics(), "Topic counts mismatch");
        assertEquals(expectedNumClprChannels.size(), actualCounts.numClprChannels(), "CLPR channel counts mismatch");
        assertEquals(
                expectedNumClprConnectors.size(), actualCounts.numClprConnectors(), "CLPR connector counts mismatch");
    }

    private void hashSubTrees(
            final BlockItem item,
            final IncrementalStreamingHasher inputTreeHasher,
            final IncrementalStreamingHasher outputTreeHasher,
            final IncrementalStreamingHasher consensusHeaderHasher,
            final IncrementalStreamingHasher stateChangesHasher,
            final IncrementalStreamingHasher traceDataHasher) {
        final var serialized = BlockItem.PROTOBUF.toBytes(item).toByteArray();

        switch (item.item().kind()) {
            case EVENT_HEADER, ROUND_HEADER -> consensusHeaderHasher.addLeaf(serialized);
            case SIGNED_TRANSACTION -> inputTreeHasher.addLeaf(serialized);
            case TRANSACTION_RESULT, TRANSACTION_OUTPUT, BLOCK_HEADER -> outputTreeHasher.addLeaf(serialized);
            case STATE_CHANGES -> stateChangesHasher.addLeaf(serialized);
            case TRACE_DATA -> traceDataHasher.addLeaf(serialized);
            default -> {
                // Other items are not part of the input/output trees
            }
        }
    }

    /**
     * Returns the given block's own root hash by reading the next block's {@link BlockFooter}'s
     * {@code previousBlockRootHash}. Handles both complete blocks (items end with
     * {@code [..., footer, proof]}, footer at index {@code size - 2}) and incomplete blocks flushed
     * at a freeze round without a proof (items end with {@code [..., footer]}, footer at index
     * {@code size - 1}). Returns {@code null} if the next block has no recognizable footer.
     */
    @Nullable
    static Bytes currentBlockHashFromNextBlockFooter(@NonNull final Block nextBlock) {
        final var items = nextBlock.items();
        if (items.isEmpty()) {
            return null;
        }
        final var last = items.getLast();
        if (last.hasBlockFooter()) {
            return last.blockFooterOrThrow().previousBlockRootHash();
        }
        final int secondToLastIndex = items.size() - 2;
        if (secondToLastIndex >= 0 && items.get(secondToLastIndex).hasBlockFooter()) {
            return items.get(secondToLastIndex).blockFooterOrThrow().previousBlockRootHash();
        }
        return null;
    }

    private MessageDigest digest() {
        return digestType == DigestType.SHA_256 ? sha256DigestOrThrow() : sha384DigestOrThrow();
    }

    /**
     * Returns the digest declared by a block's header ({@code hash_algorithm}), defaulting to SHA-384 when the
     * block has no header or an unrecognized algorithm.
     */
    private static DigestType blockDigestOf(@NonNull final Block block) {
        return block.items().stream()
                .filter(BlockItem::hasBlockHeader)
                .findFirst()
                .map(item -> item.blockHeaderOrThrow().hashAlgorithm() == BlockHashAlgorithm.SHA2_256
                        ? DigestType.SHA_256
                        : DigestType.SHA_384)
                .orElse(DigestType.SHA_384);
    }

    /**
     * Switches {@link #digestType} to the digest declared by {@code block}'s header when it differs from the digest
     * currently in effect (e.g. at the SHA-384 -&gt; SHA-256 transition block). When it changes, the cross-block
     * "all previous blocks" tree must continue under the new digest, so it is re-seeded — mirroring how the node
     * rebuilds its previous-block hasher after the switch. Returns the hasher to use going forward (the same
     * instance if nothing changed).
     *
     * <p>How the node restores at a restart (BlockStreamManagerImpl.init, non-cutover branch) depends on whether the
     * transition predecessor block was folded into the cross-block tree:
     * <ul>
     *   <li><b>predecessor folded</b> (the switch follows a complete block N): the node restores N's persisted
     *       intermediate tree, which EXCLUDES N itself, then re-folds N's own hash under the NEW digest. We mirror
     *       that from the {@code preFold*} snapshot plus a replay of {@link #lastFoldedBlockHash}.</li>
     *   <li><b>predecessor skipped</b> ({@code transitionPredecessorSkipped}; the final pre-switch block was
     *       incomplete, so it set {@code hashChainBroken} without being folded): the node restores that block's
     *       persisted tree — which still EXCLUDES the block's own hash — and folds the recovered hash under the NEW
     *       digest. Because we never folded that block either, our current (already-excluding) state is byte-identical
     *       to the node's restored tree, so we reseed from it verbatim with NO replay; the {@code hashChainBroken}
     *       branch in {@link #validateBlocks} folds the recovered predecessor hash next. Replaying
     *       {@link #lastFoldedBlockHash} here would instead recompute an earlier, already-committed subtree under the
     *       new digest and diverge from the producer's stream.</li>
     * </ul>
     */
    private IncrementalStreamingHasher withBlockDigest(
            @NonNull final Block block,
            @NonNull final IncrementalStreamingHasher incrementalBlockHashes,
            final boolean transitionPredecessorSkipped) {
        final var blockDigestType = blockDigestOf(block);
        if (blockDigestType == digestType) {
            return incrementalBlockHashes;
        }
        digestType = blockDigestType;
        if (transitionPredecessorSkipped) {
            // The pre-switch block was not folded; our current state already excludes it, matching the tree the node
            // restores. Carry it over under the new digest with no replay — the hashChainBroken branch folds the
            // recovered predecessor hash next.
            return new IncrementalStreamingHasher(
                    digest(),
                    incrementalBlockHashes.intermediateHashingState().stream()
                            .map(Bytes::toByteArray)
                            .toList(),
                    incrementalBlockHashes.leafCount());
        }
        // Mirror the node (BlockStreamManagerImpl.init): restore the persisted intermediate tree, which EXCLUDES the
        // last folded block, then re-fold the last block's hash under the NEW digest. Reseeding from the current
        // (already-folded) state would compute a sibling-pair fold at an odd insertion under the OLD digest and
        // diverge from the producer's stream.
        final var reseeded = new IncrementalStreamingHasher(
                digest(),
                preFoldIntermediateState.stream().map(Bytes::toByteArray).toList(),
                preFoldLeafCount);
        if (lastFoldedBlockHash != null) {
            reseeded.addNodeByHash(lastFoldedBlockHash.toByteArray());
        }
        return reseeded;
    }

    /**
     * Folds {@code blockHash} into the cross-block "all previous blocks" tree, first snapshotting the tree's
     * pre-fold intermediate state and the hash itself so a later digest switch can replay this fold under the new
     * digest exactly as the node does. All block-hash folds must go through this method so the snapshot stays current.
     */
    private void foldBlockHash(
            @NonNull final IncrementalStreamingHasher incrementalBlockHashes, @NonNull final Bytes blockHash) {
        preFoldIntermediateState = incrementalBlockHashes.intermediateHashingState();
        preFoldLeafCount = incrementalBlockHashes.leafCount();
        lastFoldedBlockHash = blockHash;
        incrementalBlockHashes.addNodeByHash(blockHash.toByteArray());
    }

    private Bytes hashLeaf(final Bytes leafData) {
        final var digest = digest();
        digest.update(BlockImplUtils.LEAF_PREFIX);
        digest.update(leafData.toByteArray());
        return Bytes.wrap(digest.digest());
    }

    private Bytes hashInternalNode(final Bytes leftChildHash, final Bytes rightChildHash) {
        final var digest = digest();
        digest.update(BlockImplUtils.INTERNAL_NODE_PREFIX);
        digest.update(leftChildHash.toByteArray());
        digest.update(rightChildHash.toByteArray());
        return Bytes.wrap(digest.digest());
    }

    /**
     * The root of the eight empty reserved branches 9-16, derived here rather than read from production.
     */
    private Bytes emptyReservedHalf() {
        final var emptyLeaf = hashLeaf(Bytes.EMPTY);
        final var pairOfEmpties = hashInternalNode(emptyLeaf, emptyLeaf);
        final var fourEmpties = hashInternalNode(pairOfEmpties, pairOfEmpties);
        return hashInternalNode(fourEmpties, fourEmpties);
    }

    private record RootAndSiblingHashes(Bytes blockRootHash, MerkleSiblingHash[] siblingHashes) {}

    private RootAndSiblingHashes computeBlockHash(
            final Timestamp blockTimestamp,
            final Bytes previousBlockHash,
            final IncrementalStreamingHasher prevBlockRootsHasher,
            final Bytes startOfBlockStateHash,
            final IncrementalStreamingHasher inputTreeHasher,
            final IncrementalStreamingHasher outputTreeHasher,
            final IncrementalStreamingHasher consensusHeaderHasher,
            final Bytes finalStateChangesHash,
            final IncrementalStreamingHasher traceDataHasher) {
        final var prevBlocksRootHash = Bytes.wrap(prevBlockRootsHasher.computeRootHash());
        final var consensusHeaderHash = Bytes.wrap(consensusHeaderHasher.computeRootHash());
        final var inputTreeHash = Bytes.wrap(inputTreeHasher.computeRootHash());
        final var outputTreeHash = Bytes.wrap(outputTreeHasher.computeRootHash());
        final var traceDataHash = Bytes.wrap(traceDataHasher.computeRootHash());

        // Built by hand, on purpose. This validator must not share the block root tree implementation with
        // block production: if it did, any error in that implementation would be reproduced here and the
        // validator would pass regardless. Branches 1-8 carry data, branches 9-16 are reserved and empty.
        final var branches12 = hashInternalNode(previousBlockHash, prevBlocksRootHash);
        final var branches34 = hashInternalNode(startOfBlockStateHash, consensusHeaderHash);
        final var branches56 = hashInternalNode(inputTreeHash, outputTreeHash);
        final var branches78 = hashInternalNode(finalStateChangesHash, traceDataHash);
        final var branches1234 = hashInternalNode(branches12, branches34);
        final var branches5678 = hashInternalNode(branches56, branches78);
        final var assignedHalf = hashInternalNode(branches1234, branches5678);

        final var reservedHalf = emptyReservedHalf();
        final var subtreesRoot = hashInternalNode(assignedHalf, reservedHalf);
        final var timestampLeaf = hashLeaf(Timestamp.PROTOBUF.toBytes(blockTimestamp));
        final var root = hashInternalNode(timestampLeaf, subtreesRoot);

        // The right sibling of branch 1's ancestor at each level, bottom-up
        return new RootAndSiblingHashes(root, new MerkleSiblingHash[] {
            new MerkleSiblingHash(false, prevBlocksRootHash),
            new MerkleSiblingHash(false, branches34),
            new MerkleSiblingHash(false, branches5678),
            new MerkleSiblingHash(false, reservedHalf)
        });
    }

    private boolean indirectProofsNeedVerification() {
        return indirectProofSeq != null && indirectProofSeq.containsIndirectProofs();
    }

    boolean shouldVerifyProof(final int index, final int lastVerifiableIndex) {
        return index == 0
                || index == lastVerifiableIndex
                || indirectProofSeq != null
                || RANDOM.nextDouble() < PROOF_VERIFICATION_PROB;
    }

    static BlockFooter validateStartOfBlockStateHash(
            @NonNull final Block block, @NonNull final Bytes startOfStateHash) {
        final var blockNumber = block.items().getFirst().blockHeaderOrThrow().number();
        final var footer = block.items().stream()
                .filter(BlockItem::hasBlockFooter)
                .findFirst()
                .map(BlockItem::blockFooterOrThrow)
                .orElse(null);
        assertNotNull(footer, "Missing block footer for block #" + blockNumber);
        assertEquals(
                footer.startOfBlockStateRootHash(),
                startOfStateHash,
                "Wrong start of block state hash for block #" + blockNumber);
        return footer;
    }

    /**
     * Whether a signature on block {@code blockNumber} is verified by the hinTS library alone, rather than with
     * {@code TSS.verifyTSS()} (which requires a chain of trust from the ledger id).
     */
    private boolean verifiesWithHintsOnly(final long blockNumber) {
        return historyLibrary == null;
    }

    /**
     * Whether {@code signature} is a valid signature on {@code blockHash}, by the checks used for block
     * {@code blockNumber}'s own signed proof.
     */
    private boolean isValidBlockSignature(
            final long blockNumber, @NonNull final Bytes signature, @NonNull final Bytes blockHash) {
        if (verifiesWithHintsOnly(blockNumber)) {
            // C.f. cases in BlockStreamManagerImpl.finishProofWithSignature(); cannot use the
            // convenience API directly here since we don't have a chain-of-trust proof
            final var vk = signature.slice(0, HintsLibraryImpl.VK_LENGTH);
            final var sig = signature.slice(HintsLibraryImpl.VK_LENGTH, HintsLibraryImpl.SIGNATURE_LENGTH);
            return requireNonNull(hintsLibrary).verifyAggregate(sig, blockHash, vk, 1, hintsThresholdDenominator);
        }
        return TSS.verifyTSS(
                requireNonNull(ledgerIdFromState).toByteArray(), signature.toByteArray(), blockHash.toByteArray());
    }

    private void validateBlockProof(
            final long blockNumber,
            final long firstRound,
            @NonNull final BlockProof proof,
            @NonNull final Bytes expectedBlockHash,
            @NonNull final Bytes previousBlockHash,
            @NonNull final Timestamp blockTimestamp,
            @NonNull final MerkleSiblingHash[] expectedSiblingHashes) {
        assertEquals(blockNumber, proof.block());

        logger.info("Validating block proof for block #{}", blockNumber);
        // Our proof method will be different depending on whether this is a direct or indirect proof.
        // Direct proofs have a signed block proof; indirect proofs do not.
        if (!proof.hasSignedBlockProof()) {
            // This is an indirect proof, so a block state proof must be present
            assertTrue(
                    proof.hasBlockStateProof(),
                    "Indirect proof for block #%s is missing a block state proof".formatted(blockNumber));
            // If we don't currently have an indirect proof sequence, create one
            if (indirectProofSeq == null) {
                indirectProofSeq = proofSeqFactory.get();
            }
            // The indirect proof seq field could still be null if the factory doesn't produce a validator
            if (indirectProofSeq != null) {
                // We can't verify the indirect proof until we have a signed block proof, so store the indirect proof
                // for later verification and short-circuit the remainder of the proof verification
                indirectProofSeq.registerProof(
                        blockNumber,
                        proof,
                        expectedBlockHash,
                        previousBlockHash,
                        blockTimestamp,
                        expectedSiblingHashes);
            }
            return;
        } else if (indirectProofsNeedVerification()) {
            if (indirectProofSeq != null) {
                indirectProofSeq.registerProof(
                        blockNumber,
                        proof,
                        expectedBlockHash,
                        previousBlockHash,
                        blockTimestamp,
                        expectedSiblingHashes);
            }
        }
        // If hints are enabled, verify the signature using the hints library
        if (hintsLibrary != null) {
            final var signature = proof.signedBlockProofOrThrow().blockSignature();
            if (ADAPTIVE_SIGNATURE_CHECKS_ENABLED.get() && signature.length() == digestType.digestLength()) {
                assertMockSignature(proof, expectedBlockHash);
                return;
            }
            final boolean valid = isValidBlockSignature(blockNumber, signature, expectedBlockHash);
            if (verifiesWithHintsOnly(blockNumber)) {
                if (!valid) {
                    Assertions.fail(() -> "Invalid signature in proof (start round #" + firstRound + ") - " + proof);
                } else {
                    logger.info("Verified signature on #{}", proof.block());
                }
            } else {
                // Every block proof's chain of trust from the ledger id is a WRAPS proof; even block zero's
                requireNonNull(ledgerIdFromState);
                final var usedCompressedWrapsProof = hasCompressedWrapsProof(signature);
                if (!valid) {
                    final var details = invalidSigDetails(
                            ledgerIdFromState.toByteArray(), signature.toByteArray(), expectedBlockHash.toByteArray());
                    Assertions.fail(() -> "Invalid TSS signature in proof (start round #" + firstRound + " @ "
                            + asInstant(blockTimestamp) + "; best-guess---" + details + ") - " + proof);
                }
                observedCompressedWrapsProof |= usedCompressedWrapsProof;
                logger.info("Verified signature on #{} via TSS", blockNumber);
            }
            if (indirectProofsNeedVerification()) {
                logger.info("Verifying contiguous indirect proofs prior to block {}", blockNumber);
                requireNonNull(indirectProofSeq)
                        .verify(embeddedSignature ->
                                isValidBlockSignature(blockNumber, embeddedSignature, expectedBlockHash));
                indirectProofSeq = null; // Clear out the indirect proof sequence after verification
            }
        } else {
            // Without a hints library there is nothing to verify a real signature against, so only a
            // mock signature can be checked here; asserting one against a TSS signature just reports
            // a spurious mismatch.
            final var signature = proof.signedBlockProofOrThrow().blockSignature();
            if (signature.length() == digestType.digestLength()) {
                assertMockSignature(proof, expectedBlockHash);
            } else {
                logger.warn(
                        "Skipping signature check on #{}; hints are disabled for this validator but the "
                                + "proof carries a {}-byte signature, not a {}-byte mock",
                        proof.block(),
                        signature.length(),
                        digestType.digestLength());
            }
        }
    }

    private void observeSignedTransaction(@NonNull final BlockItem item, final long eventNodeId) {
        final var parts = TransactionParts.from(item.signedTransactionOrThrow());
        if (parts.function() == HINTS_PARTIAL_SIGNATURE) {
            final var op = parts.body().hintsPartialSignatureOrThrow();
            final var all = signers.computeIfAbsent(op.message(), k -> new HashSet<>());
            all.add(eventNodeId);
            if (blockNumbers.containsKey(op.message())) {
                logger.info(
                        "#{} ({}...) now signed by {}",
                        blockNumbers.get(op.message()),
                        op.message().toString().substring(0, 8),
                        all);
            }
        } else if (parts.function() == LEDGER_ID_PUBLICATION) {
            ledgerIdPublication = parts.body().ledgerIdPublicationOrThrow();
        }
    }

    private void assertMockSignature(@NonNull final BlockProof proof, @NonNull final Bytes expectedBlockHash) {
        // The node's mock signature is noThrowHashOf(blockHash, digestType) (TssBlockHashSigner.sign), so it follows
        // the block-stream digest flag, not the platform digest.
        final var expectedMockSignature = Bytes.wrap(noThrowHashOf(expectedBlockHash.toByteArray(), digestType));
        assertEquals(
                expectedMockSignature,
                proof.signedBlockProofOrThrow().blockSignature(),
                "Signature mismatch for " + proof);
    }

    static boolean hasCompressedWrapsProof(@NonNull final Bytes tssSignature) {
        requireNonNull(tssSignature);
        return tssSignature.length() - HintsLibraryImpl.VK_LENGTH - HINTS_SIGNATURE_LENGTH
                == COMPRESSED_WRAPS_PROOF_LENGTH;
    }

    static boolean carriesCompressedWrapsProof(@NonNull final Block block) {
        requireNonNull(block);
        if (block.items().isEmpty()) {
            return false;
        }
        final var lastItem = block.items().getLast();
        return lastItem.hasBlockProof()
                && lastItem.blockProofOrThrow().hasSignedBlockProof()
                && hasCompressedWrapsProof(
                        lastItem.blockProofOrThrow().signedBlockProofOrThrow().blockSignature());
    }

    private void applyStateChanges(@NonNull final StateChanges stateChanges) {
        String lastService = null;
        CommittableWritableStates lastWritableStates = null;

        final int n = stateChanges.stateChanges().size();

        for (int i = 0; i < n; i++) {
            final var stateChange = stateChanges.stateChanges().get(i);

            final var stateName = stateNameOf(stateChange.stateId());
            final var delimIndex = stateName.indexOf('.');
            if (delimIndex == -1) {
                Assertions.fail("State name '" + stateName + "' is not in the correct format");
            }
            final var serviceName = stateName.substring(0, delimIndex);
            final var writableStates = state.getWritableStates(serviceName);
            final int stateId = stateChange.stateId();
            switch (stateChange.changeOperation().kind()) {
                case UNSET -> throw new IllegalStateException("Change operation is not set");
                case STATE_ADD, STATE_REMOVE -> {
                    // No-op
                }
                case SINGLETON_UPDATE -> {
                    final var singletonState = writableStates.getSingleton(stateId);
                    final var update = stateChange.singletonUpdateOrThrow();
                    // Decode the payload separately from its partial-update metadata.
                    final var value = BlockStreamUtils.singletonPutFor(
                            new SingletonUpdateChange(false, List.of(), update.newValue()));
                    final var singleton = update.partial()
                            ? applyPartial(
                                    valueCodecFor(serviceName, stateId),
                                    singletonState.get(),
                                    value,
                                    update.clearedFields())
                            : value;
                    singletonState.put(singleton);
                    stateChangesSummary.countSingletonPut(serviceName, stateId);
                    if (stateChange.stateId() == STATE_ID_LEDGER_ID.protoOrdinal()) {
                        ledgerIdFromState = ((ProtoBytes) singleton).value();
                        ledgerIdSetAtGenesis |= applyingGenesisBlock && ledgerIdFromState.length() > 0;
                    }
                }
                case MAP_UPDATE -> {
                    final var mapState = writableStates.get(stateId);
                    final var key = BlockStreamUtils.mapKeyFor(
                            stateChange.mapUpdateOrThrow().keyOrThrow());
                    final var update = stateChange.mapUpdateOrThrow();
                    final var payload = BlockStreamUtils.mapValueFor(update.valueOrThrow());
                    final var value = update.partial()
                            ? applyPartial(
                                    valueCodecFor(serviceName, stateId),
                                    mapState.get(key),
                                    payload,
                                    update.clearedFields())
                            : payload;
                    mapState.put(key, value);
                    entityChanges
                            .computeIfAbsent(stateName, k -> new HashSet<>())
                            .add(key);
                    stateChangesSummary.countMapUpdate(serviceName, stateId);
                }
                case MAP_DELETE -> {
                    final var mapState = writableStates.get(stateId);
                    mapState.remove(BlockStreamUtils.mapKeyFor(
                            stateChange.mapDeleteOrThrow().keyOrThrow()));
                    final var keyToRemove = BlockStreamUtils.mapKeyFor(
                            stateChange.mapDeleteOrThrow().keyOrThrow());
                    final var maybeTrackedKeys = entityChanges.get(stateName);
                    if (maybeTrackedKeys != null) {
                        maybeTrackedKeys.remove(keyToRemove);
                    }
                    stateChangesSummary.countMapDelete(serviceName, stateId);
                }
                case QUEUE_PUSH -> {
                    final var queueState = writableStates.getQueue(stateId);
                    queueState.add(BlockStreamUtils.queuePushFor(stateChange.queuePushOrThrow()));
                    stateChangesSummary.countQueuePush(serviceName, stateId);
                }
                case QUEUE_POP -> {
                    final var queueState = writableStates.getQueue(stateId);
                    queueState.poll();
                    stateChangesSummary.countQueuePop(serviceName, stateId);
                }
            }
            if ((lastService != null && !lastService.equals(serviceName))) {
                lastWritableStates.commit();
            }
            if (i == n - 1) {
                ((CommittableWritableStates) writableStates).commit();
            }
            lastService = serviceName;
            lastWritableStates = (CommittableWritableStates) writableStates;
        }
    }

    @SuppressWarnings("unchecked")
    private Codec<Object> valueCodecFor(final String serviceName, final int stateId) {
        return (Codec<Object>) ((VirtualMapStateImpl) state)
                .getServices()
                .get(serviceName)
                .get(stateId)
                .stateDefinition()
                .valueCodec();
    }

    /**
     * Reconstruct a full state value by splicing canonical field runs, then decoding with the state's codec.
     */
    static <T> T applyPartial(
            final Codec<T> codec, @Nullable final T prior, final T partial, final List<Integer> clearedFields) {
        final var merged = StateChangePartials.applyBytes(
                prior == null ? null : codec.toBytes(prior), codec.toBytes(partial), true, clearedFields);
        try {
            // Match the block reader's limit for state values containing uncompressed WRAPS proofs.
            return codec.parse(merged.toReadableSequentialData(), false, false, DEFAULT_MAX_DEPTH, MAX_PBJ_RECORD_SIZE);
        } catch (ParseException e) {
            throw new IllegalArgumentException("Invalid reconstructed state value", e);
        }
    }

    /**
     * If the given path does not contain the genesis network JSON, recovers it from the archive directory.
     *
     * @param path the path to the network directory
     * @throws IllegalStateException if the genesis network JSON cannot be found
     * @throws UncheckedIOException if an I/O error occurs
     */
    private void unarchiveGenesisNetworkJson(@NonNull final Path path) {
        final var desiredPath = path.resolve(DiskStartupNetworks.GENESIS_NETWORK_JSON);
        if (!desiredPath.toFile().exists()) {
            final var archivedPath =
                    path.resolve(DiskStartupNetworks.ARCHIVE).resolve(DiskStartupNetworks.GENESIS_NETWORK_JSON);
            if (!archivedPath.toFile().exists()) {
                throw new IllegalStateException("No archived genesis network JSON found at " + archivedPath);
            }
            try {
                Files.move(archivedPath, desiredPath);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    private record ServiceChangesSummary(
            Map<Integer, Long> singletonPuts,
            Map<Integer, Long> mapUpdates,
            Map<Integer, Long> mapDeletes,
            Map<Integer, Long> queuePushes,
            Map<Integer, Long> queuePops) {

        private static final String PREFIX = "    * ";

        public static ServiceChangesSummary newSummary(@NonNull final String serviceName) {
            return new ServiceChangesSummary(
                    new TreeMap<>(), new TreeMap<>(), new TreeMap<>(), new TreeMap<>(), new TreeMap<>());
        }

        @Override
        public String toString() {
            final var sb = new StringBuilder();
            singletonPuts.forEach((stateKey, count) -> sb.append(PREFIX)
                    .append(stateKey)
                    .append(" singleton put ")
                    .append(count)
                    .append(" times")
                    .append('\n'));
            mapUpdates.forEach((stateKey, count) -> sb.append(PREFIX)
                    .append(stateKey)
                    .append(" map updated ")
                    .append(count)
                    .append(" times, deleted ")
                    .append(mapDeletes.getOrDefault(stateKey, 0L))
                    .append(" times")
                    .append('\n'));
            queuePushes.forEach((stateKey, count) -> sb.append(PREFIX)
                    .append(stateKey)
                    .append(" queue pushed ")
                    .append(count)
                    .append(" times, popped ")
                    .append(queuePops.getOrDefault(stateKey, 0L))
                    .append(" times")
                    .append('\n'));
            return sb.toString();
        }
    }

    private record StateChangesSummary(Map<String, ServiceChangesSummary> serviceChanges) {
        @Override
        public String toString() {
            final var sb = new StringBuilder();
            serviceChanges.forEach((serviceName, summary) -> {
                sb.append("- ").append(serviceName).append(" -\n").append(summary);
            });
            return sb.toString();
        }

        public void countSingletonPut(String serviceName, int stateId) {
            serviceChanges
                    .computeIfAbsent(serviceName, ServiceChangesSummary::newSummary)
                    .singletonPuts()
                    .merge(stateId, 1L, Long::sum);
        }

        public void countMapUpdate(String serviceName, int stateId) {
            serviceChanges
                    .computeIfAbsent(serviceName, ServiceChangesSummary::newSummary)
                    .mapUpdates()
                    .merge(stateId, 1L, Long::sum);
        }

        public void countMapDelete(String serviceName, int stateId) {
            serviceChanges
                    .computeIfAbsent(serviceName, ServiceChangesSummary::newSummary)
                    .mapDeletes()
                    .merge(stateId, 1L, Long::sum);
        }

        public void countQueuePush(String serviceName, int stateId) {
            serviceChanges
                    .computeIfAbsent(serviceName, ServiceChangesSummary::newSummary)
                    .queuePushes()
                    .merge(stateId, 1L, Long::sum);
        }

        public void countQueuePop(String serviceName, int stateId) {
            serviceChanges
                    .computeIfAbsent(serviceName, ServiceChangesSummary::newSummary)
                    .queuePops()
                    .merge(stateId, 1L, Long::sum);
        }
    }

    private static @Nullable Bytes findRootHashFrom(@NonNull final Path stateMetadataPath) {
        try (final var lines = Files.lines(stateMetadataPath)) {
            return lines.filter(line -> line.startsWith("HASH:"))
                    .map(line -> line.substring(line.length() - 2 * HASH_SIZE))
                    .map(Bytes::fromHex)
                    .findFirst()
                    .orElse(null);
        } catch (IOException e) {
            logger.error("Failed to read state metadata file {}", stateMetadataPath, e);
            return null;
        }
    }

    private static @Nullable Path findMaybeLatestSavedStateFor(@NonNull final HapiSpec spec) {
        final var savedStateDirs = spec.getNetworkNodes().stream()
                .map(node -> node.getExternalPath(SAVED_STATES_DIR))
                .map(Path::toAbsolutePath)
                .toList();
        for (final var savedStatesDir : savedStateDirs) {
            try {
                final var latestRoundPath = findLargestNumberDirectory(savedStatesDir);
                if (latestRoundPath != null) {
                    return latestRoundPath;
                }
            } catch (IOException e) {
                logger.error("Failed to find the latest saved state directory in {}", savedStatesDir, e);
            }
        }
        return null;
    }

    private static @Nullable Path findLargestNumberDirectory(@NonNull final Path savedStatesDir) throws IOException {
        long latestRound = -1;
        Path latestRoundPath = null;
        try (final var stream = Files.newDirectoryStream(savedStatesDir, StateChangesValidator::isNumberDirectory)) {
            for (final var numberDirectory : stream) {
                final var round = Long.parseLong(numberDirectory.getFileName().toString());
                if (round > latestRound) {
                    latestRound = round;
                    latestRoundPath = numberDirectory;
                }
            }
        }
        return latestRoundPath;
    }

    private static boolean isNumberDirectory(@NonNull final Path path) {
        return path.toFile().isDirectory()
                && NUMBER_PATTERN.matcher(path.getFileName().toString()).matches();
    }

    private static @Nullable String getMaybeLastHashMnemonics(final Path path) {
        String rootMnemonicLine = null;
        try {
            final var lines = Files.readAllLines(path);
            for (final var line : lines) {
                if (line.startsWith("(root)")) {
                    rootMnemonicLine = line;
                    break;
                }
            }
        } catch (IOException e) {
            logger.error("Could not read root mnemonic from {}", path, e);
            return null;
        }
        logger.info("Read root mnemonic:\n{}", rootMnemonicLine);
        return rootMnemonicLine == null ? null : extractRootMnemonic(rootMnemonicLine);
    }

    private static String invalidSigDetails(
            @NonNull final byte[] ledgerId, @NonNull final byte[] tssSignature, @NonNull final byte[] message) {
        final byte[] hintsVerificationKey = Arrays.copyOfRange(tssSignature, 0, HINTS_VERIFICATION_KEY_LENGTH);
        final byte[] abProof = Arrays.copyOfRange(
                tssSignature, HINTS_VERIFICATION_KEY_LENGTH + HINTS_SIGNATURE_LENGTH, tssSignature.length);
        if (abProof.length != COMPRESSED_WRAPS_PROOF_LENGTH) {
            return "chain-of-trust proof has " + abProof.length + " bytes, not the " + COMPRESSED_WRAPS_PROOF_LENGTH
                    + " bytes of a compressed WRAPS proof";
        }
        if (!WRAPS.verifyCompressedProof(abProof, ledgerId, hintsVerificationKey)) {
            return "invalid compressed proof for ledger id " + Bytes.wrap(ledgerId);
        }
        final byte[] hintsSignature = Arrays.copyOfRange(
                tssSignature, HINTS_VERIFICATION_KEY_LENGTH, HINTS_VERIFICATION_KEY_LENGTH + HINTS_SIGNATURE_LENGTH);
        if (!HintsLibraryBridge.getInstance().verifyAggregate(hintsSignature, message, hintsVerificationKey)) {
            return "invalid hinTS signature";
        }
        return "<N/A>";
    }
}
