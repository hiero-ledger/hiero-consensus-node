// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.contract.impl.calculator;

import static com.hedera.node.app.service.contract.impl.utils.ConversionUtils.contractIDToNum;
import static java.util.Objects.requireNonNull;
import static org.hiero.hapi.fees.FeeScheduleUtils.lookupServiceFee;

import com.hedera.hapi.node.base.AccountID;
import com.hedera.hapi.node.base.ContractID;
import com.hedera.hapi.node.base.HederaFunctionality;
import com.hedera.hapi.node.transaction.Query;
import com.hedera.node.app.service.contract.impl.state.ContractStateStore;
import com.hedera.node.app.service.token.ReadableAccountStore;
import com.hedera.node.app.spi.fees.QueryFeeCalculator;
import com.hedera.node.app.spi.fees.SimpleFeeContext;
import com.hedera.node.app.spi.workflows.QueryContext;
import com.hedera.node.config.data.HederaConfig;
import edu.umd.cs.findbugs.annotations.NonNull;
import org.hiero.hapi.fees.FeeResult;
import org.hiero.hapi.support.fees.Extra;
import org.hiero.hapi.support.fees.FeeSchedule;

public class ContractGetByteCodeFeeCalculator implements QueryFeeCalculator {
    @Override
    public void accumulateNodePayment(
            @NonNull Query query,
            @NonNull SimpleFeeContext simpleFeeContext,
            @NonNull FeeResult feeResult,
            @NonNull FeeSchedule feeSchedule) {
        final var serviceDef = requireNonNull(lookupServiceFee(feeSchedule, HederaFunctionality.CONTRACT_GET_BYTECODE));
        feeResult.setServiceBaseFeeTinycents(serviceDef.baseFee());
        final var op = query.contractGetBytecodeOrThrow();
        // Without a contract ID there is nothing to price beyond the base fee; the handler's validate() rejects the
        // query
        if (simpleFeeContext.queryContext() != null && op.hasContractID()) {
            final var queryContext = simpleFeeContext.queryContext();
            final var contractStore = queryContext.createStore(ContractStateStore.class);
            final var bytecode = contractStore.getBytecode(numericIdOf(queryContext, op.contractIDOrThrow()));
            if (bytecode != null) {
                addExtraFee(
                        feeResult,
                        serviceDef,
                        Extra.PROCESSING_BYTES,
                        feeSchedule,
                        bytecode.code().length());
            }
        }
    }

    /**
     * Bytecode is stored under the numeric id of a contract, so a query that names the contract by its EVM address
     * must be resolved to that id before the lookup, as the query handler does when it serves the bytecode.
     *
     * @param queryContext the context of the query
     * @param contractId the contract id as given in the query
     * @return the numeric id of the contract if it exists, otherwise the given id
     */
    private static ContractID numericIdOf(
            @NonNull final QueryContext queryContext, @NonNull final ContractID contractId) {
        final var accountStore = queryContext.createStore(ReadableAccountStore.class);
        var contract = accountStore.getContractById(contractId);
        if (contract == null && contractId.hasEvmAddress()) {
            // Like the query handler, also look up the number of a long-zero address in this network's shard and
            // realm, since such an address does not carry them
            final var hederaConfig = queryContext.configuration().getConfigData(HederaConfig.class);
            contract = accountStore.getAccountById(AccountID.newBuilder()
                    .shardNum(hederaConfig.shard())
                    .realmNum(hederaConfig.realm())
                    .accountNum(contractIDToNum(contractId))
                    .build());
        }
        if (contract == null) {
            return contractId;
        }
        final var accountId = contract.accountIdOrThrow();
        return ContractID.newBuilder()
                .shardNum(accountId.shardNum())
                .realmNum(accountId.realmNum())
                .contractNum(accountId.accountNumOrThrow())
                .build();
    }

    @Override
    public Query.QueryOneOfType getQueryType() {
        return Query.QueryOneOfType.CONTRACT_GET_BYTECODE;
    }
}
