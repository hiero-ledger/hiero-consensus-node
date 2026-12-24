// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.contract.impl.exec.processors;

import static com.hedera.node.app.service.clpr.BuiltinVerifierIdentity.BESU_QBFT;
import static com.hedera.node.app.service.clpr.BuiltinVerifierIdentity.CANTON;
import static com.hedera.node.app.service.clpr.BuiltinVerifierIdentity.ETHEREUM_SYNC_COMMITTEE;
import static com.hedera.node.app.service.clpr.BuiltinVerifierIdentity.HIERO_TSS;
import static com.hedera.node.app.service.contract.impl.exec.systemcontracts.ExchangeRateSystemContract.EXCHANGE_RATE_SYSTEM_CONTRACT_ADDRESS;
import static com.hedera.node.app.service.contract.impl.exec.systemcontracts.HasSystemContract.HAS_EVM_ADDRESS;
import static com.hedera.node.app.service.contract.impl.exec.systemcontracts.HssSystemContract.HSS_EVM_ADDRESS;
import static com.hedera.node.app.service.contract.impl.exec.systemcontracts.HtsSystemContract.HTS_167_EVM_ADDRESS;
import static com.hedera.node.app.service.contract.impl.exec.systemcontracts.HtsSystemContract.HTS_16C_EVM_ADDRESS;
import static com.hedera.node.app.service.contract.impl.exec.systemcontracts.PrngSystemContract.PRNG_PRECOMPILE_ADDRESS;
import static com.hedera.node.app.service.contract.impl.exec.systemcontracts.SeiVerifierSystemContract.SEI_VERIFIER_EVM_ADDRESS;
import static com.hedera.node.app.service.contract.impl.utils.ConversionUtils.pbjToBesuAddress;
import static java.util.Map.entry;
import static java.util.Objects.requireNonNull;

import com.hedera.node.app.service.clpr.BuiltinVerifierIdentity;
import com.hedera.node.app.service.contract.impl.exec.systemcontracts.BesuQBFTVerifierSystemContract;
import com.hedera.node.app.service.contract.impl.exec.systemcontracts.CantonVerifierSystemContract;
import com.hedera.node.app.service.contract.impl.exec.systemcontracts.ClprSystemContract;
import com.hedera.node.app.service.contract.impl.exec.systemcontracts.EthereumVerifierSystemContract;
import com.hedera.node.app.service.contract.impl.exec.systemcontracts.ExchangeRateSystemContract;
import com.hedera.node.app.service.contract.impl.exec.systemcontracts.HasSystemContract;
import com.hedera.node.app.service.contract.impl.exec.systemcontracts.HederaSystemContract;
import com.hedera.node.app.service.contract.impl.exec.systemcontracts.HssSystemContract;
import com.hedera.node.app.service.contract.impl.exec.systemcontracts.HtsSystemContract;
import com.hedera.node.app.service.contract.impl.exec.systemcontracts.PrngSystemContract;
import com.hedera.node.app.service.contract.impl.exec.systemcontracts.SeiVerifierSystemContract;
import dagger.Module;
import dagger.Provides;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.List;
import java.util.Map;
import javax.inject.Singleton;
import org.hyperledger.besu.datatypes.Address;
import org.hyperledger.besu.evm.EvmSpecVersion;
import org.hyperledger.besu.evm.contractvalidation.ContractValidationRule;
import org.hyperledger.besu.evm.contractvalidation.MaxCodeSizeRule;
import org.hyperledger.besu.evm.contractvalidation.PrefixCodeRule;
import org.hyperledger.besu.evm.internal.EvmConfiguration;

@Module(
        includes = {
            HtsTranslatorsModule.class,
            HasTranslatorsModule.class,
            HssTranslatorsModule.class,
            ClprTranslatorsModule.class,
            BesuQBFTTranslatorsModule.class,
            SeiVerifierTranslatorsModule.class,
            EthereumVerifierTranslatorsModule.class,
            CantonVerifierTranslatorsModule.class
        })
public interface ProcessorModule {
    long INITIAL_CONTRACT_NONCE = 1L;
    boolean REQUIRE_CODE_DEPOSIT_TO_SUCCEED = true;
    int NUM_SYSTEM_ACCOUNTS = 750;

    /**
     * WARNING: The order of these rules is important and must not change without careful
     * review. {@code ContractCreationProcessor} reports only the FIRST rule that fails as the
     * deployment's {@code errorMessage}. If a deploy violates multiple rules, every node must
     * pick the same one, or their committed records (and state roots) diverge, causing an ISS.
     * Do not replace this {@link List} with a {@link java.util.Set}, and do not reorder without
     * confirming all consensus nodes will observe the change simultaneously
     *
     * @param evmConfiguration the EVM configuration
     * @return the ordered list of contract validation rules
     */
    @Provides
    @Singleton
    static List<ContractValidationRule> provideContractValidationRules(
            @NonNull final EvmConfiguration evmConfiguration) {
        return List.of(MaxCodeSizeRule.from(EvmSpecVersion.defaultVersion(), evmConfiguration), PrefixCodeRule.of());
    }

    /**
     * Maps each system contract to its address. Each CLPR built-in verifier's system contract is registered at the
     * address of its {@link BuiltinVerifierIdentity}.
     *
     * @param htsSystemContract              the HTS system contract
     * @param exchangeRateSystemContract     the exchange rate system contract
     * @param prngSystemContract             the PRNG system contract
     * @param hasSystemContract              the HAS system contract
     * @param hssSystemContract              the HSS system contract
     * @param clprSystemContract             the CLPR router, which is also the Hiero TSS built-in verifier
     * @param besuQBFTVerifierSystemContract the Besu QBFT built-in verifier
     * @param seiVerifierSystemContract      the Sei verifier, which is not a CLPR built-in verifier
     * @param ethereumVerifierSystemContract the Ethereum sync committee built-in verifier
     * @param cantonVerifierSystemContract   the Canton built-in verifier
     * @return the system contracts by address
     * @throws IllegalArgumentException if two system contracts would share an address
     */
    @Provides
    @Singleton
    static Map<Address, HederaSystemContract> provideHederaSystemContracts(
            @NonNull final HtsSystemContract htsSystemContract,
            @NonNull final ExchangeRateSystemContract exchangeRateSystemContract,
            @NonNull final PrngSystemContract prngSystemContract,
            @NonNull final HasSystemContract hasSystemContract,
            @NonNull final HssSystemContract hssSystemContract,
            @NonNull final ClprSystemContract clprSystemContract,
            @NonNull final BesuQBFTVerifierSystemContract besuQBFTVerifierSystemContract,
            @NonNull final SeiVerifierSystemContract seiVerifierSystemContract,
            @NonNull final EthereumVerifierSystemContract ethereumVerifierSystemContract,
            @NonNull final CantonVerifierSystemContract cantonVerifierSystemContract) {
        return Map.ofEntries(
                entry(Address.fromHexString(HTS_167_EVM_ADDRESS), requireNonNull(htsSystemContract)),
                entry(Address.fromHexString(HTS_16C_EVM_ADDRESS), requireNonNull(htsSystemContract)),
                entry(
                        Address.fromHexString(EXCHANGE_RATE_SYSTEM_CONTRACT_ADDRESS),
                        requireNonNull(exchangeRateSystemContract)),
                entry(Address.fromHexString(PRNG_PRECOMPILE_ADDRESS), requireNonNull(prngSystemContract)),
                entry(Address.fromHexString(HAS_EVM_ADDRESS), requireNonNull(hasSystemContract)),
                entry(Address.fromHexString(HSS_EVM_ADDRESS), requireNonNull(hssSystemContract)),

                // add here new builtin verifiers system contracts
                builtInVerifierEntry(HIERO_TSS, clprSystemContract),
                builtInVerifierEntry(BESU_QBFT, besuQBFTVerifierSystemContract),
                builtInVerifierEntry(ETHEREUM_SYNC_COMMITTEE, ethereumVerifierSystemContract),
                builtInVerifierEntry(CANTON, cantonVerifierSystemContract),
                // Registered, but not a CLPR built-in verifier: it halts every call with NOT_SUPPORTED
                entry(Address.fromHexString(SEI_VERIFIER_EVM_ADDRESS), requireNonNull(seiVerifierSystemContract)));
    }

    private static Map.Entry<Address, HederaSystemContract> builtInVerifierEntry(
            @NonNull final BuiltinVerifierIdentity builtInVerifier,
            @NonNull final HederaSystemContract verifierContract) {
        return entry(pbjToBesuAddress(builtInVerifier.evmAddress()), requireNonNull(verifierContract));
    }
}
