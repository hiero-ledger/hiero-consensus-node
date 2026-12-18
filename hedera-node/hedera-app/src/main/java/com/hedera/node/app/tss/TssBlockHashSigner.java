// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.tss;

import static com.hedera.node.app.blocks.BlockHashSigner.Request.SUCCINCT_SIGNATURE;
import static com.hedera.node.config.types.StreamMode.RECORDS;
import static java.util.Objects.requireNonNull;

import com.hedera.hapi.node.state.history.HintsKeyWitness;
import com.hedera.node.app.blocks.BlockHashSigner;
import com.hedera.node.app.hapi.utils.CommonUtils;
import com.hedera.node.app.hints.HintsService;
import com.hedera.node.app.hints.impl.HintsContext;
import com.hedera.node.app.history.HistoryService;
import com.hedera.node.config.ConfigProvider;
import com.hedera.node.config.data.BlockStreamConfig;
import com.hedera.node.config.data.TssConfig;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.util.concurrent.CompletableFuture;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * A {@link BlockHashSigner} that uses whatever parts of the TSS protocol are enabled to sign blocks.
 * That is,
 * <ol>
 *     <li><b>If neither hinTS nor history proofs are enabled:</b>
 *     <ul>
 *         <li>Is always ready to sign.</li>
 *         <li>To sign, schedules async delivery of the hash (SHA-384 or SHA-256, per
 *         {@code BlockStreamConfig.digestType}) of the block hash as its "signature".</li>
 *     </ul>
 *     <li><b>If only hinTS is enabled:</b>
 *     <ul>
 *         <li>Is not ready to sign during bootstrap phase until the genesis hinTS construction has completed
 *         preprocessing and reached a consensus verification key.</li>
 *         <li>To sign, initiates async aggregation of partial hinTS signatures from the active construction.</li>
 *     </ul>
 *     </li>
 *     <li><b>If both hinTS and history proofs are enabled:</b>
 *     <ul>
 *         <li>Is not ready to sign during bootstrap phase until the genesis hinTS construction has completed
 *         preprocessing and reached a consensus verification key; and until the history service has a genesis
 *         WRAPS proof grounding the network's chain of trust (and so its ledger id) in the genesis TSS address
 *         book and that hinTS verification key.</li>
 *         <li>To sign, initiates async aggregation of partial hinTS signatures from the active construction,
 *         packaging this async delivery into a full TSS signature with chain-of-trust proof of the hinTS
 *         verification key used for signing.</li>
 *     </ul>
 *     </li>
 * </ol>
 * Note that it doesn't make sense to enable history proofs without hinTS, because there are no verification keys
 * to prove chain of trust over.
 */
public class TssBlockHashSigner implements BlockHashSigner {
    private static final Logger log = LogManager.getLogger(TssBlockHashSigner.class);

    public static final String SIGNER_READY_MSG = "TSS protocol ready to sign blocks";

    private final ConfigProvider configProvider;

    @Nullable
    private final HintsService hintsService;

    @Nullable
    private final HistoryService historyService;

    private boolean loggedReady = false;

    public TssBlockHashSigner(
            @NonNull final HintsService hintsService,
            @NonNull final HistoryService historyService,
            @NonNull final ConfigProvider configProvider) {
        this.configProvider = requireNonNull(configProvider);
        final var tssConfig = configProvider.getConfiguration().getConfigData(TssConfig.class);
        final var streamMode = configProvider
                .getConfiguration()
                .getConfigData(BlockStreamConfig.class)
                .streamMode();
        this.hintsService = (tssConfig.hintsEnabled() && streamMode != RECORDS) ? hintsService : null;
        this.historyService = (tssConfig.historyEnabled() && streamMode != RECORDS) ? historyService : null;
    }

    /**
     * Returns whether block proofs carry a chain-of-trust proof from the history service, rather than a mock
     * signature; that is, whether the network's ledger id is what verifiers anchor block proofs on.
     * <p>
     * Mirrors the branching in {@link #sign(Bytes, Request)}, but reads configuration live rather than the
     * snapshot taken at construction, so a network configured to cut over answers true from that point on.
     *
     * @param tssConfig the TSS configuration
     * @param blockStreamConfig the block stream configuration
     * @return whether block proofs currently carry a chain-of-trust proof
     */
    public static boolean usesChainOfTrustProof(
            @NonNull final TssConfig tssConfig, @NonNull final BlockStreamConfig blockStreamConfig) {
        requireNonNull(tssConfig);
        requireNonNull(blockStreamConfig);
        return !tssConfig.forceMockSignatures()
                && blockStreamConfig.streamMode() != RECORDS
                && tssConfig.hintsEnabled()
                && tssConfig.historyEnabled();
    }

    @Override
    public boolean isReady() {
        final var tssConfig = configProvider.getConfiguration().getConfigData(TssConfig.class);
        final boolean answer = tssConfig.forceMockSignatures()
                || ((hintsService == null || hintsService.isReady())
                        && (historyService == null || historyService.isReady()));
        if (answer && !loggedReady) {
            log.info(SIGNER_READY_MSG);
            loggedReady = true;
        }
        return answer;
    }

    @Override
    public void onBlockStarted(final long blockNumber) {
        if (hintsService != null) {
            hintsService.onBlockStarted(blockNumber);
        }
    }

    @Override
    public void releaseHeldSignatures(@NonNull final HoldRelease reason) {
        requireNonNull(reason);
        if (hintsService != null) {
            hintsService.releaseHeldSignatures(reason);
        }
    }

    @Override
    public void publishKeyWitness(@NonNull final Bytes verificationKey, @NonNull final HintsKeyWitness witness) {
        requireNonNull(verificationKey);
        requireNonNull(witness);
        if (historyService != null
                && !configProvider
                        .getConfiguration()
                        .getConfigData(TssConfig.class)
                        .forceMockSignatures()) {
            historyService.publishKeyWitness(verificationKey, witness);
        }
    }

    @Override
    public Attempt sign(@NonNull final Bytes blockHash, @NonNull final Request request) {
        requireNonNull(blockHash);
        requireNonNull(request);
        if (request != SUCCINCT_SIGNATURE) {
            throw new IllegalArgumentException("TSS signer only supports succinct block hash signatures");
        }
        if (!isReady()) {
            throw new IllegalStateException("TSS protocol not ready to sign block hash " + blockHash);
        }
        final var tssConfig = configProvider.getConfiguration().getConfigData(TssConfig.class);
        if (tssConfig.forceMockSignatures() || hintsService == null) {
            final var digestType = configProvider
                    .getConfiguration()
                    .getConfigData(BlockStreamConfig.class)
                    .digestType();
            return new Attempt(
                    null,
                    null,
                    CompletableFuture.supplyAsync(
                            () -> Bytes.wrap(CommonUtils.noThrowHashOf(blockHash.toByteArray(), digestType))));
        } else {
            final var signingResult = hintsService.sign(blockHash);
            if (!(signingResult.signing() instanceof HintsContext.Signing signing)) {
                throw new IllegalStateException("hinTS signing required for TSS block hash " + blockHash);
            }
            if (historyService == null) {
                return new Attempt(
                        signing.verificationKey(),
                        null,
                        signing.future(),
                        signingResult.submissionFuture(),
                        signing.constructionId());
            } else {
                final var chainOfTrustProof = historyService.getCurrentChainOfTrustProof(signing.verificationKey());
                return new Attempt(
                        signing.verificationKey(),
                        chainOfTrustProof,
                        signing.future(),
                        signingResult.submissionFuture(),
                        signing.constructionId());
            }
        }
    }
}
