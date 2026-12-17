// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.file.impl.calculator;

import static org.hiero.hapi.fees.FeeScheduleUtils.lookupServiceFee;

import com.hedera.hapi.node.base.HederaFunctionality;
import com.hedera.hapi.node.transaction.Query;
import com.hedera.node.app.service.file.ReadableFileStore;
import com.hedera.node.app.spi.fees.QueryFeeCalculator;
import com.hedera.node.app.spi.fees.SimpleFeeContext;
import edu.umd.cs.findbugs.annotations.NonNull;
import org.hiero.hapi.fees.FeeResult;
import org.hiero.hapi.support.fees.Extra;
import org.hiero.hapi.support.fees.FeeSchedule;
import org.hiero.hapi.support.fees.ServiceFeeDefinition;

public class FileGetContentsFeeCalculator implements QueryFeeCalculator {
    @Override
    public void accumulateNodePayment(
            @NonNull Query query,
            @NonNull SimpleFeeContext simpleFeeContext,
            @NonNull FeeResult feeResult,
            @NonNull FeeSchedule feeSchedule) {
        final ServiceFeeDefinition serviceDef = lookupServiceFee(feeSchedule, HederaFunctionality.FILE_GET_CONTENTS);
        feeResult.setServiceBaseFeeTinycents(serviceDef.baseFee());
        final var op = query.fileGetContentsOrThrow();
        // Without a file ID there is nothing to price beyond the base fee; the handler's validate() rejects the query
        if (simpleFeeContext.queryContext() != null && op.hasFileID()) {
            final var fileStore = simpleFeeContext.queryContext().createStore(ReadableFileStore.class);
            final var file = fileStore.getFileLeaf(op.fileIDOrThrow());
            if (file != null) {
                final var fileContents = file.contents();
                addExtraFee(feeResult, serviceDef, Extra.PROCESSING_BYTES, feeSchedule, fileContents.length());
            }
        }
    }

    @Override
    public Query.QueryOneOfType getQueryType() {
        return Query.QueryOneOfType.FILE_GET_CONTENTS;
    }
}
