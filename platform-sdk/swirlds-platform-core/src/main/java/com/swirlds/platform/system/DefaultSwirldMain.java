// SPDX-License-Identifier: Apache-2.0
package com.swirlds.platform.system;

import com.hedera.hapi.platform.event.StateSignatureTransaction;
import com.swirlds.base.time.Time;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.time.Duration;
import java.util.List;
import org.hiero.consensus.adapter.common.transaction.TransactionPoolNexus;
import org.hiero.consensus.fakes.noop.NoOpMetrics;
import org.hiero.consensus.main.model.TimestampedTransaction;
import org.hiero.consensus.model.status.PlatformStatus;

/**
 * A default implementation of the {@link SwirldMain} interface for applications that do not require a custom
 * transaction pool or transaction limits.
 */
public abstract class DefaultSwirldMain implements SwirldMain {
    /** The maximum number of transaction to store in the transaction pool */
    private static final int TX_QUEUE_SIZE = 100_000;

    /** the transaction pool, stores transactions that should be sumbitted to the network */
    private final TransactionPoolNexus transactionPool;

    public DefaultSwirldMain() {
        this.transactionPool = new TransactionPoolNexus(
                getTransactionLimits(),
                TX_QUEUE_SIZE,
                TransactionPoolNexus.DEFAULT_MAXIMUM_PERMISSIBLE_UNHEALTHY_DURATION,
                new NoOpMetrics(),
                Time.getCurrent());
    }

    @Override
    public void submitStateSignature(@NonNull final StateSignatureTransaction transaction) {
        transactionPool.submitPriorityTransaction(StateSignatureTransaction.PROTOBUF.toBytes(transaction));
    }

    @NonNull
    @Override
    public List<TimestampedTransaction> getTransactionsForEvent() {
        return transactionPool.getTransactionsForEvent();
    }

    @Override
    public boolean hasBufferedSignatureTransactions() {
        return transactionPool.hasBufferedSignatureTransactions();
    }

    @Override
    public void newPlatformStatus(@NonNull final PlatformStatus platformStatus) {
        transactionPool.updatePlatformStatus(platformStatus);
    }

    /**
     * Returns the transaction pool used by this application.
     *
     * @return the transaction pool nexus
     */
    @NonNull
    public TransactionPoolNexus getTransactionPool() {
        return transactionPool;
    }

    @Override
    public void reportUnhealthyDuration(@NonNull final Duration duration) {
        transactionPool.reportUnhealthyDuration(duration);
    }
}
