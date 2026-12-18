// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.config.data;

import com.hedera.hapi.streams.SidecarType;
import com.hedera.node.config.NetworkProperty;
import com.swirlds.config.api.ConfigData;
import com.swirlds.config.api.ConfigProperty;
import com.swirlds.config.api.validation.annotation.Min;
import java.util.Set;

@ConfigData("contracts")
public record ContractsConfig(
        @ConfigProperty(defaultValue = "1062787,1461860") Set<Long> permittedDelegateCallers,

        @ConfigProperty(value = "keys.legacyActivations", defaultValue = "1058134by[1062784]")
        String keysLegacyActivations,

        @ConfigProperty(value = "localCall.estRetBytes", defaultValue = "4096") @NetworkProperty
        int localCallEstRetBytes,

        @ConfigProperty(defaultValue = "true") @NetworkProperty
        boolean allowCreate2,

        @ConfigProperty(value = "nonces.externalization.enabled", defaultValue = "true") @NetworkProperty
        boolean noncesExternalizationEnabled,

        @ConfigProperty(value = "selfDestructs.externalization.enabled", defaultValue = "true") @NetworkProperty
        boolean selfDestructsExternalizationEnabled,

        @ConfigProperty(defaultValue = "false") @NetworkProperty
        boolean enforceCreationThrottle,

        @ConfigProperty(defaultValue = "15000000") @NetworkProperty
        long maxGasPerTransaction,

        @ConfigProperty(defaultValue = "150000000") @NetworkProperty
        long blockGasLimit,

        @ConfigProperty(defaultValue = "15000000") @NetworkProperty
        long maxGasPerSec,

        @ConfigProperty(defaultValue = "15000000") @NetworkProperty
        long maxGasPerSecBackend,

        @ConfigProperty(defaultValue = "500000000") @NetworkProperty
        long opsDurationThrottleCapacity,

        @ConfigProperty(defaultValue = "500000000") @NetworkProperty
        long opsDurationThrottleUnitsFreedPerSecond,

        @ConfigProperty(value = "maxKvPairs.aggregate", defaultValue = "500000000") @NetworkProperty
        long maxKvPairsAggregate,

        @ConfigProperty(value = "maxKvPairs.individual", defaultValue = "16384000") @NetworkProperty
        int maxKvPairsIndividual,

        @ConfigProperty(defaultValue = "5000000") @NetworkProperty
        long maxNumber,
        // CHAINID returns 295 (0x0127) for mainnet, 296 (0x0128) for testnet, and 297 (0x0129) for previewnet.
        // c.f. https://hips.hedera.com/hip/hip-26 for reference
        @ConfigProperty(defaultValue = "295") @NetworkProperty
        int chainId,

        @ConfigProperty(defaultValue = "262144") @Min(0) @NetworkProperty
        int maxSerializedTraceDataBytes,

        @ConfigProperty(defaultValue = "CONTRACT_STATE_CHANGE,CONTRACT_BYTECODE,CONTRACT_ACTION") @NetworkProperty
        Set<SidecarType> sidecars,

        @ConfigProperty(defaultValue = "false") @NetworkProperty
        boolean sidecarValidationEnabled,

        @ConfigProperty(value = "throttle.throttleByGas", defaultValue = "false") @NetworkProperty
        boolean throttleThrottleByGas,

        @ConfigProperty(value = "throttle.throttleByOpsDuration", defaultValue = "true") @NetworkProperty
        boolean throttleThrottleByOpsDuration,

        @ConfigProperty(defaultValue = "100") @NetworkProperty
        int maxRefundPercentOfGasLimit,

        @ConfigProperty(value = "precompile.exchangeRateGasCost", defaultValue = "100") @NetworkProperty
        long precompileExchangeRateGasCost,

        @ConfigProperty(value = "precompile.htsDefaultGasCost", defaultValue = "10000") @NetworkProperty
        long precompileHtsDefaultGasCost,

        @ConfigProperty(value = "precompile.atomicCryptoTransfer.enabled", defaultValue = "true") @NetworkProperty
        boolean precompileAtomicCryptoTransferEnabled,

        @ConfigProperty(value = "precompile.disabled", defaultValue = "") @NetworkProperty
        Set<Integer> disabledPrecompiles,

        @ConfigProperty(value = "systemContract.accountService.enabled", defaultValue = "true") @NetworkProperty
        boolean systemContractAccountServiceEnabled,

        @ConfigProperty(value = "systemContract.scheduleService.enabled", defaultValue = "true") @NetworkProperty
        boolean systemContractScheduleServiceEnabled,

        @ConfigProperty(value = "systemContract.scheduleService.signSchedule.enabled", defaultValue = "true")
        @NetworkProperty
        boolean systemContractSignScheduleEnabled,

        @ConfigProperty(
                value = "systemContract.scheduleService.signSchedule.from.contract.enabled",
                defaultValue = "true")
        @NetworkProperty
        boolean systemContractSignScheduleFromContractEnabled,

        @ConfigProperty(value = "systemContract.scheduleService.authorizeSchedule.enabled", defaultValue = "true")
        @NetworkProperty
        boolean systemContractAuthorizeScheduleEnabled,

        @ConfigProperty(value = "systemContract.scheduleService.scheduleNative.enabled", defaultValue = "true")
        @NetworkProperty
        boolean systemContractScheduleNativeEnabled,

        @ConfigProperty(value = "systemContract.scheduleService.scheduleCall.enabled", defaultValue = "true")
        @NetworkProperty
        boolean systemContractScheduleCallEnabled,

        @ConfigProperty(value = "systemContract.accountService.isAuthorizedRawEnabled", defaultValue = "true")
        @NetworkProperty
        boolean systemContractAccountServiceIsAuthorizedRawEnabled,

        @ConfigProperty(value = "systemContract.accountService.isAuthorizedEnabled", defaultValue = "true")
        @NetworkProperty
        boolean systemContractAccountServiceIsAuthorizedEnabled,

        @ConfigProperty(value = "systemContract.accountService.stakingEnabled", defaultValue = "false") @NetworkProperty
        boolean systemContractAccountServiceStakingEnabled,

        @ConfigProperty(value = "systemContract.updateCustomFees.enabled", defaultValue = "true") @NetworkProperty
        boolean systemContractUpdateCustomFeesEnabled,

        @ConfigProperty(value = "systemContract.airdropTokens.enabled", defaultValue = "true") @NetworkProperty
        boolean systemContractAirdropTokensEnabled,

        @ConfigProperty(value = "systemContract.cancelAirdrops.enabled", defaultValue = "true") @NetworkProperty
        boolean systemContractCancelAirdropsEnabled,

        @ConfigProperty(value = "systemContract.claimAirdrops.enabled", defaultValue = "true") @NetworkProperty
        boolean systemContractClaimAirdropsEnabled,

        @ConfigProperty(value = "systemContract.rejectTokens.enabled", defaultValue = "true") @NetworkProperty
        boolean systemContractRejectTokensEnabled,

        @ConfigProperty(value = "systemContract.setUnlimitedAutoAssociations.enabled", defaultValue = "true")
        @NetworkProperty
        boolean systemContractSetUnlimitedAutoAssociationsEnabled,

        @ConfigProperty(value = "systemContract.hts.addresses", defaultValue = "359") // 359 = 0x167, 364 = 0x16C
        Set<Long> callableHTSAddresses,

        @ConfigProperty(value = "evm.ethTransaction.zeroHapiFees.enabled", defaultValue = "true") @NetworkProperty
        boolean evmEthTransactionZeroHapiFeesEnabled,

        @ConfigProperty(value = "evm.allowCallsToNonContractAccounts", defaultValue = "true") @NetworkProperty
        boolean evmAllowCallsToNonContractAccounts,

        @ConfigProperty(value = "evm.chargeGasOnEvmHandleException", defaultValue = "true") @NetworkProperty
        boolean chargeGasOnEvmHandleException,

        @ConfigProperty(value = "evm.nonExtantContractsFail", defaultValue = "0") @NetworkProperty
        Set<Long> evmNonExtantContractsFail,

        @ConfigProperty(value = "evm.version", defaultValue = "v0.70") @NetworkProperty
        String evmVersion,

        @ConfigProperty(value = "evm.nativeLibVerification.halt.enabled", defaultValue = "false") @NetworkProperty
        boolean nativeLibVerificationHaltEnabled,

        @ConfigProperty(value = "codeDelegations.enabled", defaultValue = "false") @NetworkProperty
        boolean codeDelegationsEnabled,

        @ConfigProperty(value = "metrics.smartContract.primary.enabled", defaultValue = "true") @NetworkProperty
        boolean metricsSmartContractPrimaryEnabled,

        @ConfigProperty(value = "metrics.smartContract.secondary.enabled", defaultValue = "true") @NetworkProperty
        boolean metricsSmartContractSecondaryEnabled,

        @ConfigProperty(value = "evm.UseBonnevilleEVM", defaultValue = "false") @NetworkProperty
        boolean useBonnevilleEVM,

        @ConfigProperty(value = "maxInitcodeSize", defaultValue = "49152") @NetworkProperty
        int maxInitcodeSize) {

    /**
     * Returns the most gas a single contract call can request, the limit the EVM enforces with
     * {@code MAX_GAS_LIMIT_EXCEEDED}. This is {@link #maxGasPerTransaction()}, lowered to {@link #maxGasPerSec()}
     * when the gas throttle is on ({@link #throttleThrottleByGas()}): the ingest gas throttle reserves a call's
     * whole gas limit from a bucket that holds {@code maxGasPerSec} gas, so a larger call could never be admitted.
     *
     * @return the effective per-transaction gas limit
     */
    public long effectiveMaxGasPerTransaction() {
        return throttleThrottleByGas() ? Math.min(maxGasPerTransaction, maxGasPerSec) : maxGasPerTransaction;
    }
}
