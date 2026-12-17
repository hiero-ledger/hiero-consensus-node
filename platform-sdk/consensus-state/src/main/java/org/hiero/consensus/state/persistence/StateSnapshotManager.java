// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.state.persistence;

import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import org.hiero.consensus.state.saved.StateDumpRequest;
import org.hiero.consensus.state.saved.StateSavingResult;
import org.hiero.consensus.state.signed.ReservedSignedState;

/**
 * This class is responsible for managing the signed state writing pipeline.
 */
public interface StateSnapshotManager {

    /**
     * Method to be called when a state needs to be written to disk in-band. An "in-band" write is part of normal
     * platform operations, whereas an out-of-band write is triggered due to a fault, or for debug purposes.
     * <p>
     * This method shouldn't be called if the state was written out-of-band.
     * <p>
     * <b>Reservation contract:</b> The caller reserves the state and hands the reservation to this method, which owns
     * it from then on. This method is the only one that releases it, and it always does so before returning, whether
     * the state is saved, the write fails, or the state was already saved. The writer it calls never releases the
     * reservation. Callers must not use the reserved state after this call.
     * <p>
     * <b>Sync vs async snapshot:</b> Depending on configuration and the state's save reason, the snapshot is created
     * synchronously, while the state is reserved, or asynchronously by the virtual pipeline's flush. A copy is only
     * flushed once it is released, so for an asynchronous snapshot this method requests the snapshot, releases the
     * reservation, and then waits until the snapshot completes or a configurable timeout expires. In both cases, this
     * method doesn't return until the write has finished or failed.
     *
     * @param reservedSignedState the reserved state to be written to disk. This method takes ownership of the
     *                            reservation and releases it
     * @return the result of the state saving operation, or null if the state was not saved
     *         (e.g., it was already saved to disk, or the write failed)
     */
    @Nullable
    StateSavingResult saveStateToDisk(@NonNull ReservedSignedState reservedSignedState);

    /**
     * Method to be called when a state needs to be written to disk out-of-band. An "in-band" write is part of normal
     * platform operations, whereas an out-of-band write is triggered due to a fault, or for debug purposes.
     * <p>
     * <b>Reservation contract:</b> The same as {@link #saveStateToDisk(ReservedSignedState)}: this method takes
     * ownership of the reservation inside the request and always releases it before returning. Callers must not use
     * the reserved state after this call.
     * <p>
     * <b>Sync vs async snapshot:</b> See {@link #saveStateToDisk(ReservedSignedState)}.
     *
     * @param request a request to dump a state to disk. This method takes ownership of the reservation inside the
     *                request and releases it
     */
    void dumpStateToDisk(@NonNull StateDumpRequest request);
}
