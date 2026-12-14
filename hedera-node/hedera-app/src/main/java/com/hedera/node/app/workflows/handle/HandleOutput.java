// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows.handle;

import static com.hedera.hapi.node.base.ResponseCodeEnum.FAIL_INVALID;
import static com.hedera.node.app.spi.workflows.HandleContext.TransactionCategory.USER;
import static com.hedera.node.app.spi.workflows.record.StreamBuilder.ReversingBehavior.REVERSIBLE;
import static com.hedera.node.app.spi.workflows.record.StreamBuilder.SignedTxCustomizer.NOOP_SIGNED_TX_CUSTOMIZER;
import static com.hedera.node.config.types.StreamMode.BLOCKS;
import static com.hedera.node.config.types.StreamMode.RECORDS;
import static java.util.Objects.requireNonNull;

import com.hedera.hapi.node.base.ResponseCodeEnum;
import com.hedera.hapi.node.transaction.ExchangeRateSet;
import com.hedera.node.app.blocks.impl.BlockStreamBuilder;
import com.hedera.node.app.spi.records.RecordSource;
import com.hedera.node.app.state.HederaRecordCache;
import com.hedera.node.app.state.SingleTransactionRecord;
import com.hedera.node.app.state.recordcache.BlockRecordSource;
import com.hedera.node.app.state.recordcache.LegacyListRecordSource;
import com.hedera.node.app.workflows.handle.record.RecordStreamBuilder;
import com.hedera.node.app.workflows.handle.steps.ParentTxn;
import com.hedera.node.config.types.StreamMode;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.time.Instant;
import java.util.LinkedList;
import java.util.List;

/**
 * A temporary wrapper class as we transition from the V6 record stream to the block stream;
 * includes at least one of the V6 record stream and/or the block stream output from a user transaction.
 *
 * @param blockRecordSource maybe the block stream output items
 * @param recordSource maybe record source derived from the V6 record stream items
 * @param lastAssignedConsensusTime the last consensus time assigned to a transaction in the output
 */
public record HandleOutput(
        @Nullable BlockRecordSource blockRecordSource,
        @Nullable LegacyListRecordSource recordSource,
        @NonNull Instant lastAssignedConsensusTime) {
    public HandleOutput {
        if (blockRecordSource == null) {
            requireNonNull(recordSource);
        }
        requireNonNull(lastAssignedConsensusTime);
    }

    /**
     * Returns a stream of a single {@link ResponseCodeEnum#FAIL_INVALID} record
     * for the given user transaction. Its block stream output still includes any state changes the
     * transaction's stack committed before the failure, since rolling back cannot undo them.
     *
     * @param parentTxn the user transaction to fail
     * @param exchangeRates the active exchange rate set
     * @param streamMode the stream mode
     * @param recordCache the cache to track the generated records in
     * @return the failure record
     */
    public static HandleOutput failInvalidStreamItems(
            @NonNull final ParentTxn parentTxn,
            @NonNull final ExchangeRateSet exchangeRates,
            @NonNull final StreamMode streamMode,
            @NonNull final HederaRecordCache recordCache) {
        requireNonNull(parentTxn);
        requireNonNull(exchangeRates);
        requireNonNull(streamMode);

        // The stack for the user txn should never be committed
        parentTxn.stack().rollbackFullStack();
        // But a failure can come after a commit (or after stake period updates were committed), and rolling back
        // cannot undo that; so the stream must still carry those changes, or partial updates can no longer be replayed
        final var committedStateChanges = parentTxn.stack().committedStateChanges();

        final LegacyListRecordSource recordSource;
        if (streamMode != BLOCKS) {
            final var failInvalidBuilder = new RecordStreamBuilder(REVERSIBLE, NOOP_SIGNED_TX_CUSTOMIZER, USER);
            HandleWorkflow.initializeBuilderInfo(failInvalidBuilder, parentTxn.txnInfo(), exchangeRates)
                    .status(FAIL_INVALID)
                    .consensusTimestamp(parentTxn.consensusNow());
            final var failInvalidRecord = failInvalidBuilder.build();
            recordSource = new LegacyListRecordSource(
                    List.of(failInvalidRecord),
                    List.of(new RecordSource.IdentifiedReceipt(
                            failInvalidRecord.transactionRecord().transactionIDOrThrow(),
                            failInvalidRecord.transactionRecord().receiptOrThrow())));
        } else {
            recordSource = null;
        }
        final BlockRecordSource blockRecordSource;
        if (streamMode != RECORDS) {
            final List<BlockStreamBuilder.Output> outputs = new LinkedList<>();
            final var failInvalidBuilder = new BlockStreamBuilder(REVERSIBLE, NOOP_SIGNED_TX_CUSTOMIZER, USER);
            HandleWorkflow.initializeBuilderInfo(failInvalidBuilder, parentTxn.txnInfo(), exchangeRates)
                    .status(FAIL_INVALID)
                    .consensusTimestamp(parentTxn.consensusNow());
            failInvalidBuilder.stateChanges(committedStateChanges);
            outputs.add(failInvalidBuilder.build(true, null));
            blockRecordSource = new BlockRecordSource(outputs);
        } else {
            blockRecordSource = null;
        }

        final var handleOutput = new HandleOutput(blockRecordSource, recordSource, parentTxn.consensusNow());
        recordCache.addRecordSource(
                parentTxn.creatorInfo().nodeId(),
                requireNonNull(parentTxn.txnInfo().transactionID()),
                HederaRecordCache.DueDiligenceFailure.NO,
                handleOutput.preferredRecordSource());
        return handleOutput;
    }

    public @NonNull LegacyListRecordSource recordSourceOrThrow() {
        return requireNonNull(recordSource);
    }

    public @NonNull BlockRecordSource blockRecordSourceOrThrow() {
        return requireNonNull(blockRecordSource);
    }

    /**
     * Returns the only available source. When both are available, returns the block-stream source if it has outputs,
     * otherwise the record-stream source. This preserves normal block-derived query behavior while allowing
     * record-derived queries after preview block output is suppressed.
     *
     * @return the source to use for receipt and record queries
     */
    public @NonNull RecordSource preferredRecordSource() {
        if (blockRecordSource != null && (recordSource == null || blockRecordSource.hasOutputs())) {
            return blockRecordSource;
        }
        return requireNonNull(recordSource);
    }

    /**
     * Returns a list of {@link SingleTransactionRecord}s from this output, regardless of stream mode.
     * In RECORDS/BOTH mode, returns the precomputed records from the legacy record source.
     * In BLOCKS mode, translates block outputs into {@link SingleTransactionRecord}s.
     */
    public @NonNull List<SingleTransactionRecord> singleTransactionRecords() {
        if (recordSource != null) {
            return recordSource.precomputedRecords();
        }
        return requireNonNull(blockRecordSource).precomputedRecords();
    }
}
