// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.transaction.handling.internal;

import com.hedera.hapi.platform.event.StateSignatureTransaction;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.Queue;
import org.hiero.consensus.adapter.transaction.ScopedSystemTransaction;
import org.hiero.consensus.main.model.Event;
import org.hiero.consensus.model.event.PlatformEvent;
import org.hiero.consensus.wiring.framework.component.InputWireLabel;

/**
 * Performs the prehandling of transactions
 */
public interface TransactionPrehandler {
    /**
     * Prehandles application transactions
     *
     * @param event the event to prehandle
     */
    @InputWireLabel("preconsensus event")
    Queue<ScopedSystemTransaction<StateSignatureTransaction>> prehandleApplicationTransactions(
            @NonNull Event event);
}
