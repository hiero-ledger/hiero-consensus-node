// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus;

import static java.util.Objects.requireNonNull;

import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.List;
import org.hiero.consensus.main.ExecutionLayerCallbacks;
import org.hiero.consensus.main.model.ConsensusLayerStatus;
import org.hiero.consensus.main.model.Event;
import org.hiero.consensus.main.model.Round;
import org.hiero.consensus.main.model.TimestampedTransaction;
import org.hiero.consensus.transaction.handling.TransactionHandlingModule;

public class ExecutionLayerCallbacksImpl implements ExecutionLayerCallbacks {

    @NonNull
    private final TransactionHandlingModule transactionHandlingModule;

    ExecutionLayerCallbacksImpl(@NonNull final TransactionHandlingModule transactionHandlingModule) {
        this.transactionHandlingModule = requireNonNull(transactionHandlingModule);
    }

    @Override
    public void onBehind() {}

    @NonNull
    @Override
    public List<TimestampedTransaction> getTransactionsForNewEvent() {
        return List.of();
    }

    @Override
    public void onStaleEvent(@NonNull final Event event) {}

    @Override
    public void onPreHandle(@NonNull final Event event) {
        transactionHandlingModule.preHandleEventInputWire().put(event);
    }

    @Override
    public void onRound(@NonNull final Round round) {
        transactionHandlingModule.handleRoundInputWire().put(round);
    }

    @Override
    public void onConsensusLayerStatusChange(@NonNull final ConsensusLayerStatus status) {}
}
