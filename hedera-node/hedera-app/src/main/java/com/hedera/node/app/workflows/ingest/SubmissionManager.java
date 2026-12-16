// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows.ingest;

import static com.hedera.hapi.node.base.ResponseCodeEnum.DUPLICATE_TRANSACTION;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INVALID_TRANSACTION;
import static com.hedera.hapi.node.base.ResponseCodeEnum.PLATFORM_TRANSACTION_NOT_CREATED;
import static java.util.Objects.requireNonNull;

import com.hedera.hapi.node.transaction.SignedTransaction;
import com.hedera.hapi.node.transaction.TransactionBody;
import com.hedera.node.app.quiescence.TxPipelineTracker;
import com.hedera.node.app.spi.workflows.PreCheckException;
import com.hedera.node.app.state.DeduplicationCache;
import com.hedera.node.config.ConfigProvider;
import com.hedera.node.config.data.HederaConfig;
import com.hedera.node.config.data.QuiescenceConfig;
import com.hedera.node.config.data.StatsConfig;
import com.hedera.pbj.runtime.ParseException;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.metrics.api.Metrics;
import com.swirlds.platform.system.Platform;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import javax.inject.Inject;
import javax.inject.Singleton;
import org.hiero.consensus.adapter.common.transaction.TransactionPoolNexus;
import org.hiero.consensus.metrics.SpeedometerMetric;

/**
 * The {@code SubmissionManager} submits transactions to the platform. As this is an honest node, it makes a strong
 * attempt to <strong>avoid</strong> submitting duplicate transactions to the platform.
 *
 * <p>An honest node does not want to submit duplicate transactions (since it will be charged for it). We use an
 * in-memory cache to keep track of transactions that have been submitted, sorted by transaction start time. This cache
 * is not part of state, because it will be different for different nodes.
 *
 * <p>Because this cache is not in state, if this node is restarted, it will forget about transactions it has already
 * submitted and could end up sending a <strong>single</strong> duplicate transaction per transaction. If there is a
 * poorly behaving client and this node reboots, it will no longer know the transaction is a duplicate and will submit
 * it, with the node ending up having to pay for it. If we had a shutdown hook we could save this information off during
 * graceful shutdown and reload it on startup, but we don't have that hook yet, and anyway hard crashes would still
 * impact the node.
 *
 * <p>In addition to tracking transaction IDs submitted <strong>by this node</strong>, the submitted transaction cache
 * will also contain entries for transactions submitted to other nodes, once this node sees those transactions in
 * pre-handle. If a user submits a transaction to 10 nodes, it is possible that none of the 10 nodes will recognize the
 * transaction as a duplicate and will submit all 10 to consensus, causing the user to pay for 1 full transaction and
 * 9 node+network fees. It is also possible that some of those nodes will learn by gossip about a transaction before
 * the user transaction hits the {@link SubmissionManager}, in which case those transactions will fail with
 * {@link com.hedera.hapi.node.base.ResponseCodeEnum#DUPLICATE_TRANSACTION} and the user will only pay for those
 * transactions which were not detected as duplicates during submission.
 *
 * <p>This cache is <strong>NOT</strong> impacted by falling behind or reconnecting, so the only time we will submit
 * duplicate transactions is if the node is restarted. We hope to improve this in the future.
 */
@Singleton
public class SubmissionManager {
    /** Metric settings for keeping track of rejected transactions */
    private static final String PLATFORM_TXN_REJECTIONS_NAME = "platformTxnNotCreated_per_sec";

    private static final String PLATFORM_TXN_REJECTIONS_DESC = "number of platform transactions not created per second";
    private static final String SPEEDOMETER_FORMAT = "%,13.2f";

    // FUTURE Consider adding a metric to keep track of the number of duplicate transactions submitted by users.

    /** The transaction pool to which transactions will be submitted */
    private final TransactionPoolNexus transactionPool;

    /** Metrics related to submissions */
    private final SpeedometerMetric platformTxnRejections;
    /** The {@link DeduplicationCache} that keeps track of transactions that have been submitted */
    private final DeduplicationCache submittedTxns;

    private final ConfigProvider configProvider;

    /** Counts the user transactions submitted here until they land in an event, for quiescence */
    private final TxPipelineTracker txPipelineTracker;

    private final boolean quiescenceEnabled;

    /**
     * Create a new {@code SubmissionManager} instance.
     *
     * @param transactionPool transaction pool which transactions will be submitted
     * @param deduplicationCache used to prevent submission of duplicate transactions
     * @param configProvider the {@link ConfigProvider}
     * @param metrics             metrics related to submissions
     * @param txPipelineTracker counts the user transactions submitted here until they land in an event
     */
    @Inject
    public SubmissionManager(
            @NonNull final TransactionPoolNexus transactionPool,
            @NonNull final DeduplicationCache deduplicationCache,
            @NonNull final ConfigProvider configProvider,
            @NonNull final Metrics metrics,
            @NonNull final TxPipelineTracker txPipelineTracker) {
        this.transactionPool = requireNonNull(transactionPool);
        this.submittedTxns = requireNonNull(deduplicationCache);
        this.configProvider = requireNonNull(configProvider);
        this.txPipelineTracker = requireNonNull(txPipelineTracker);
        this.quiescenceEnabled = configProvider
                .getConfiguration()
                .getConfigData(QuiescenceConfig.class)
                .enabled();

        final var statsConfig = configProvider.getConfiguration().getConfigData(StatsConfig.class);
        this.platformTxnRejections =
                metrics.getOrCreate(new SpeedometerMetric.Config("app", PLATFORM_TXN_REJECTIONS_NAME)
                        .withDescription(PLATFORM_TXN_REJECTIONS_DESC)
                        .withFormat(SPEEDOMETER_FORMAT)
                        .withHalfLife(statsConfig.speedometerHalfLifeSecs()));
    }

    /**
     * Submit a transaction to the {@link Platform}. A user transaction, that is one submitted without priority, also
     * counts toward quiescence if the transaction pool accepts it.
     *
     * @param txBody the {@link TransactionBody} that should be submitted to the platform
     * @param serializedSignedTx the bytes of the data that should be submitted
     * @param priority whether to submit this transaction with priority or not
     * @throws NullPointerException if one of the arguments is {@code null}
     * @throws PreCheckException if the transaction could not be submitted
     */
    public void submit(
            @NonNull final TransactionBody txBody, @NonNull final Bytes serializedSignedTx, final boolean priority)
            throws PreCheckException {
        requireNonNull(txBody);
        requireNonNull(serializedSignedTx);

        // This method is not called at a super high rate, so synchronizing here is perfectly fine. We need to check
        // for containment and then do a bunch of logic that might throw an exception before doing the `add` and we
        // want to be REALLY SURE that we're not submitting duplicate transactions to the network.
        synchronized (submittedTxns) {
            // If we have already submitted this transaction, then fail. Note that both of these calls will throw if
            // the transaction is malformed. This should NEVER happen, because the transaction was already checked
            // before we got here. But if it ever does happen, for any reason, we want it to happen BEFORE we submit,
            // and BEFORE we record the transaction as a duplicate.
            final var txId = txBody.transactionIDOrThrow();
            if (submittedTxns.contains(txId)) {
                throw new PreCheckException(DUPLICATE_TRANSACTION);
            }
            // Parsed before submitting, since an expired inner transaction makes the whole batch fail at consensus
            final var innerBodies = innerBodiesOf(txBody);

            // This call to submit to the platform should almost always work. Maybe under extreme load it will fail,
            // or while the system is being shut down. In any event, the user will receive an error code indicating
            // that the transaction was not submitted and they can retry.

            final boolean success;
            if (priority) {
                transactionPool.submitPriorityTransaction(serializedSignedTx);
                success = true;
            } else {
                success = submitUserTransaction(serializedSignedTx, dropAfter(txBody, innerBodies));
            }
            if (success) {
                submittedTxns.add(txId);
                for (final var innerBody : innerBodies) {
                    submittedTxns.add(innerBody.transactionIDOrThrow());
                }
            } else {
                platformTxnRejections.cycle();
                throw new PreCheckException(PLATFORM_TRANSACTION_NOT_CREATED);
            }
        }
    }

    /**
     * Submits a user transaction to the transaction pool and, if the pool accepts it, leaves it counted toward
     * quiescence, whoever submitted it. It is counted before the pool has it: from then on an event can take it at any
     * moment, and if it were counted out (it landed, went stale or was dropped) before being counted in, that
     * count-out would be lost and this count never undone.
     *
     * @param serializedSignedTx the bytes of the transaction
     * @param dropAfter the time after which the pool drops the transaction, or null if it is never to be dropped
     * @return whether the pool accepted the transaction
     */
    private boolean submitUserTransaction(@NonNull final Bytes serializedSignedTx, @Nullable final Instant dropAfter) {
        if (!quiescenceEnabled) {
            return transactionPool.submitApplicationTransaction(serializedSignedTx, dropAfter);
        }
        txPipelineTracker.incrementInFlight();
        boolean accepted = false;
        try {
            accepted = transactionPool.submitApplicationTransaction(serializedSignedTx, dropAfter);
        } finally {
            if (!accepted) {
                txPipelineTracker.decrementInFlight();
            }
        }
        return accepted;
    }

    /**
     * Parses the inner transaction bodies of an atomic batch.
     *
     * @param txBody the transaction body
     * @return the inner transaction bodies, or an empty list if the transaction is not an atomic batch
     * @throws PreCheckException if an inner transaction cannot be parsed
     */
    private static List<TransactionBody> innerBodiesOf(@NonNull final TransactionBody txBody) throws PreCheckException {
        if (!txBody.hasAtomicBatch()) {
            return List.of();
        }
        final var transactions = txBody.atomicBatchOrThrow().transactions();
        final List<TransactionBody> innerBodies = new ArrayList<>(transactions.size());
        for (final Bytes buffer : transactions) {
            try {
                final var signedTransaction = SignedTransaction.PROTOBUF.parseStrict(buffer.toReadableSequentialData());
                innerBodies.add(TransactionBody.PROTOBUF.parseStrict(
                        signedTransaction.bodyBytes().toReadableSequentialData()));
            } catch (ParseException e) {
                // This should never happen. All inner batch transactions should be validated by the
                // IngestChecker before they get submitted here.
                throw new PreCheckException(INVALID_TRANSACTION);
            }
        }
        return innerBodies;
    }

    /**
     * Returns the time after which the transaction pool drops this transaction instead of putting it in an event: the
     * earliest expiry of the transaction and its inner transactions, plus the configured margin. Past that time it
     * could only fail at consensus, charging this node.
     *
     * @param txBody the transaction body
     * @param innerBodies the inner transaction bodies, if the transaction is an atomic batch
     * @return the drop time, or null if the transaction is never to be dropped
     */
    @Nullable
    private Instant dropAfter(@NonNull final TransactionBody txBody, @NonNull final List<TransactionBody> innerBodies) {
        final var hederaConfig = configProvider.getConfiguration().getConfigData(HederaConfig.class);
        if (!hederaConfig.transactionDropExpiredFromPool()) {
            return null;
        }
        Instant earliestExpiry = expiryOf(txBody);
        for (final var innerBody : innerBodies) {
            final var innerExpiry = expiryOf(innerBody);
            if (innerExpiry != null && (earliestExpiry == null || innerExpiry.isBefore(earliestExpiry))) {
                earliestExpiry = innerExpiry;
            }
        }
        return earliestExpiry == null
                ? null
                : earliestExpiry.plusSeconds(hederaConfig.transactionExpiredPoolDropMarginSecs());
    }

    /**
     * Returns the time after which consensus rejects the transaction as expired, or null if its body does not say.
     *
     * @param body the transaction body
     * @return the expiry, or null if the body has no valid start or valid duration
     */
    @Nullable
    private static Instant expiryOf(@NonNull final TransactionBody body) {
        final var txnId = body.transactionID();
        if (txnId == null || !txnId.hasTransactionValidStart() || !body.hasTransactionValidDuration()) {
            return null;
        }
        final var validStart = txnId.transactionValidStartOrThrow();
        // Nanos are clamped as TransactionChecker#checkTimeBox clamps them, so this is the expiry consensus enforces
        return Instant.ofEpochSecond(validStart.seconds(), Math.clamp(validStart.nanos(), 0, 999_999_999))
                .plusSeconds(body.transactionValidDurationOrThrow().seconds());
    }
}
