// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.clpr.impl.verifier;

import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_INVALID_VERIFIER_CONTRACT;
import static com.hedera.node.app.hapi.utils.CommonUtils.asEvmAddress;
import static com.hedera.node.app.service.token.AliasUtils.extractEvmAddress;
import static com.hedera.node.app.spi.workflows.HandleException.validateTrue;
import static java.util.Objects.requireNonNull;

import com.hedera.hapi.node.base.ContractID;
import com.hedera.hapi.node.state.token.Account;
import com.hedera.node.app.hapi.utils.MiscCryptoUtils;
import com.hedera.node.app.service.clpr.BuiltinVerifierIdentity;
import com.hedera.node.app.service.clpr.VerifierIdentity;
import com.hedera.node.app.service.contract.api.SmartContractServiceApi;
import com.hedera.node.app.service.token.ReadableAccountStore;
import com.hedera.node.app.spi.workflows.HandleException;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import javax.inject.Inject;
import javax.inject.Singleton;

/**
 * Gives access to a Channel's verifier contract: the {@link ClprVerifier} that verifies the Channel's proofs, and the
 * contract's {@link VerifierIdentity}, which the Channel binds to when it is created.
 *
 * <p>Every verifier is an {@link EvmClprVerifier} that dispatches verification calls to the contract the Channel
 * names: a built-in system contract ({@link BuiltinVerifierIdentity}) or a smart contract deployed on this ledger.
 * There are no native verifiers, so consensus verification and local prevalidation always share one code path. The
 * contract must implement the config ABI with seed endpoints, or the manifest-aware config ABI when endpoint manifests
 * are enabled, and the three-argument bundle ABI described by {@link EvmClprVerifier}.
 *
 * <p>Heavy lifting (TSS signature verification, Merkle path walking) is available to EVM
 * verifier contracts through the CLPR system contract precompiles ({@code verifyConfig}/{@code verifyBundle} on the
 * precompile at {@code 0x16e}) — see
 * {@code com.hedera.node.app.service.contract.impl.exec.systemcontracts.clpr.verify}.
 */
@Singleton
public final class ClprVerifiers {

    private static final Bytes ZERO_HASH = Bytes.wrap(new byte[32]);

    /**
     * Creates the entry point; Dagger injects it as a singleton.
     */
    @Inject
    public ClprVerifiers() {
        // Stateless, so there is nothing to set up
    }

    /**
     * Returns a new verifier that dispatches verification calls to the given contract, exactly as the Channel names it,
     * so the child {@code ContractCall} targets the same {@code ContractID} the Channel was created with. Reads no
     * state.
     *
     * @param verifierContract the Channel's verifier contract
     * @return the verifier, bound to {@code verifierContract}
     * @throws HandleException with {@code CLPR_INVALID_VERIFIER_CONTRACT} if the contract has neither a number nor an
     *                         EVM address
     */
    @NonNull
    public ClprVerifier createVerifier(@NonNull final ContractID verifierContract) {
        validateVerifierContract(verifierContract);
        return new EvmClprVerifier(verifierContract);
    }

    /**
     * Resolves the identity of a new Channel's verifier contract. A built-in is found by its contract number or EVM
     * address without reading state. Any other contract must be a smart contract on this ledger; its identity comes
     * from one account lookup and one bytecode read.
     *
     * @param verifierContract the verifier contract the new Channel names
     * @param accountStore     the store to look up a deployed contract's account in
     * @param contractService  the service to read a deployed contract's bytecode from
     * @return the verifier's identity
     * @throws HandleException with {@code CLPR_INVALID_VERIFIER_CONTRACT} if the contract has neither a number nor an
     *                         EVM address, or is neither a built-in nor a smart contract
     */
    @NonNull
    public VerifierIdentity resolveIdentity(
            @NonNull final ContractID verifierContract,
            @NonNull final ReadableAccountStore accountStore,
            @NonNull final SmartContractServiceApi contractService) {
        validateVerifierContract(verifierContract);
        requireNonNull(accountStore);
        requireNonNull(contractService);
        final var builtIn = BuiltinVerifierIdentity.find(verifierContract);
        if (builtIn.isPresent()) {
            return builtIn.get();
        }
        return getDeployedVerifierIdentity(verifierContract, accountStore, contractService);
    }

    private static void validateVerifierContract(@NonNull final ContractID verifierContract) {
        requireNonNull(verifierContract);
        validateTrue(
                verifierContract.hasContractNum() || verifierContract.hasEvmAddress(), CLPR_INVALID_VERIFIER_CONTRACT);
    }

    @NonNull
    private static DeployedVerifierIdentity getDeployedVerifierIdentity(
            @NonNull final ContractID verifierContract,
            @NonNull final ReadableAccountStore accountStore,
            @NonNull final SmartContractServiceApi contractService) {
        // An account store can also return an externally owned account with a delegation, so check it is a contract
        final var account = accountStore.getContractById(verifierContract);
        validateTrue(account != null && account.smartContract(), CLPR_INVALID_VERIFIER_CONTRACT);
        return new DeployedVerifierIdentity(evmAddressOf(account), fingerprintOf(account, contractService));
    }

    /**
     * Returns a deployed contract's EVM address. A deployed contract can have two addresses: the long-zero form of its
     * number (12 zero bytes followed by the number as 8 bytes) and an EVM alias, such as a CREATE2 address. When it has
     * an alias, the contract service treats the alias as its address (see {@code ConversionUtils.asPriorityId}). The
     * alias is in the account record, not in the {@code ContractID} the Channel names, so the address comes from the
     * account: its alias, or else the long-zero form of its number. For example, contract {@code 0.0.5001}
     * ({@code 0x1389}) with the CREATE2 alias {@code 0x1234567890abcdef1234567890abcdef12345678} can be named as any
     * of
     * <ul>
     *   <li>{@code ContractID{contractNum = 5001}}</li>
     *   <li>{@code ContractID{evmAddress = 0x0000000000000000000000000000000000001389}}</li>
     *   <li>{@code ContractID{evmAddress = 0x1234567890abcdef1234567890abcdef12345678}}</li>
     * </ul>
     * and all three resolve to its account, so its address is the alias,
     * {@code 0x1234567890abcdef1234567890abcdef12345678}. Without an alias, its address is
     * {@code 0x0000000000000000000000000000000000001389}.
     */
    @NonNull
    private static Bytes evmAddressOf(@NonNull final Account account) {
        final var alias = extractEvmAddress(account.alias());
        return alias != null
                ? alias
                : Bytes.wrap(asEvmAddress(account.accountIdOrThrow().accountNumOrThrow()));
    }

    /**
     * Returns keccak256 of a deployed contract's bytecode, or 32 zero bytes if it has none. The contract service stores
     * bytecode under the contract's numeric id only, so the bytecode is read with the numeric id built from the
     * account. The {@code ContractID} the Channel names may be an EVM address, even of the same contract, and finds no
     * bytecode.
     */
    @NonNull
    private static Bytes fingerprintOf(
            @NonNull final Account account, @NonNull final SmartContractServiceApi contractService) {
        final var accountId = account.accountIdOrThrow();
        final var contractId = ContractID.newBuilder()
                .shardNum(accountId.shardNum())
                .realmNum(accountId.realmNum())
                .contractNum(accountId.accountNumOrThrow())
                .build();
        final var bytecode = contractService.getContractBytecode(contractId);
        return bytecode == null || bytecode.length() == 0 ? ZERO_HASH : MiscCryptoUtils.keccak256DigestOf(bytecode);
    }

    /**
     * The identity of a smart contract deployed on this ledger.
     *
     * @param evmAddress  the contract's EVM address
     * @param fingerprint keccak256 of the contract's bytecode, or 32 zero bytes if it has none
     */
    private record DeployedVerifierIdentity(
            @NonNull Bytes evmAddress, @NonNull Bytes fingerprint) implements VerifierIdentity {

        private static final String DISPLAY_NAME = "Deployed contract";

        @Override
        @NonNull
        public String displayName() {
            return DISPLAY_NAME;
        }
    }
}
