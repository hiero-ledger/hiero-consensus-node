// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.clpr.impl.test.verifier;

import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_INVALID_VERIFIER_CONTRACT;
import static com.hedera.node.app.spi.fixtures.workflows.ExceptionConditions.responseCode;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import com.hedera.hapi.node.base.AccountID;
import com.hedera.hapi.node.base.ContractID;
import com.hedera.hapi.node.state.token.Account;
import com.hedera.node.app.service.clpr.BuiltinVerifierIdentity;
import com.hedera.node.app.service.clpr.impl.verifier.ClprVerifiers;
import com.hedera.node.app.service.clpr.impl.verifier.EvmClprVerifier;
import com.hedera.node.app.service.contract.api.SmartContractServiceApi;
import com.hedera.node.app.service.token.ReadableAccountStore;
import com.hedera.node.app.spi.workflows.HandleException;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class ClprVerifiersTest {
    // A deployed contract outside shard and realm 0, so the bytecode key must carry the account's shard and realm
    private static final AccountID DEPLOYED_ACCOUNT_ID =
            AccountID.newBuilder().shardNum(1L).realmNum(2L).accountNum(5001L).build();
    private static final ContractID DEPLOYED_NUMERIC_ID =
            ContractID.newBuilder().shardNum(1L).realmNum(2L).contractNum(5001L).build();
    private static final Bytes DEPLOYED_LONG_ZERO_ADDRESS = Bytes.fromHex("0000000000000000000000000000000000001389");
    private static final Bytes DEPLOYED_ALIAS = Bytes.fromHex("1234567890abcdef1234567890abcdef12345678");
    private static final Bytes BYTECODE = Bytes.fromHex("60006000f3");
    // keccak256(BYTECODE)
    private static final Bytes BYTECODE_HASH =
            Bytes.fromHex("d003426e799329b8dca093f3bbab55a5e4e9f3c40160fc942068eef712ae88ad");
    private static final Bytes ZERO_HASH = Bytes.wrap(new byte[32]);
    private static final ContractID NEITHER_NUMBER_NOR_ADDRESS =
            ContractID.newBuilder().shardNum(0L).realmNum(0L).build();

    @Mock
    private ReadableAccountStore accountStore;

    @Mock
    private SmartContractServiceApi contractService;

    private final ClprVerifiers subject = new ClprVerifiers();

    @ParameterizedTest
    @MethodSource("verifierContracts")
    @DisplayName("given any verifier contract, when creating a verifier, then returns an EVM verifier")
    void givenAnyVerifierContract_whenCreatingVerifier_thenReturnsEvmVerifier(final ContractID verifierContract) {
        // There are no native verifiers: built-ins and deployed contracts all verify through an EVM call
        assertThat(subject.createVerifier(verifierContract)).isInstanceOf(EvmClprVerifier.class);
    }

    private static Stream<ContractID> verifierContracts() {
        return Stream.concat(
                Stream.of(0x16eL, 0x16fL, 0x171L, 0x173L, 5001L)
                        .map(number ->
                                ContractID.newBuilder().contractNum(number).build()),
                Stream.of(BuiltinVerifierIdentity.CANTON.evmAddress(), DEPLOYED_LONG_ZERO_ADDRESS, DEPLOYED_ALIAS)
                        .map(address ->
                                ContractID.newBuilder().evmAddress(address).build()));
    }

    @Test
    @DisplayName("given a contract id with neither a number nor an EVM address, when creating a verifier, then throws")
    void givenContractIdWithoutNumberOrAddress_whenCreatingVerifier_thenThrowsInvalidVerifierContract() {
        assertThatThrownBy(() -> subject.createVerifier(NEITHER_NUMBER_NOR_ADDRESS))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_INVALID_VERIFIER_CONTRACT));
    }

    @Test
    @DisplayName("given a contract id with neither a number nor an EVM address, when resolving, then throws")
    void givenContractIdWithoutNumberOrAddress_whenResolvingIdentity_thenThrowsWithoutReadingState() {
        assertThatThrownBy(() -> subject.resolveIdentity(NEITHER_NUMBER_NOR_ADDRESS, accountStore, contractService))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_INVALID_VERIFIER_CONTRACT));
        verifyNoInteractions(accountStore, contractService);
    }

    @ParameterizedTest
    @MethodSource("builtInContracts")
    @DisplayName("given a built-in, when resolving, then returns its shared identity without reading state")
    void givenBuiltIn_whenResolvingIdentity_thenReturnsItsSharedIdentityWithoutReadingState(
            final ContractID builtInContract, final BuiltinVerifierIdentity builtIn) {
        assertThat(subject.resolveIdentity(builtInContract, accountStore, contractService))
                .isSameAs(builtIn);
        verifyNoInteractions(accountStore, contractService);
    }

    private static Stream<Arguments> builtInContracts() {
        return Stream.of(BuiltinVerifierIdentity.values())
                .flatMap(builtIn -> Stream.of(
                        Arguments.of(
                                ContractID.newBuilder()
                                        .contractNum(Long.parseLong(
                                                builtIn.evmAddress().toHex(), 16))
                                        .build(),
                                builtIn),
                        Arguments.of(
                                ContractID.newBuilder()
                                        .evmAddress(builtIn.evmAddress())
                                        .build(),
                                builtIn)));
    }

    @ParameterizedTest
    @MethodSource("deployedContractsAsChannelsNameThem")
    @DisplayName("given a deployed contract, when resolving, then hashes the bytecode stored under its numeric id")
    void givenDeployedContract_whenResolvingIdentity_thenHashesBytecodeStoredUnderItsNumericId(
            final ContractID verifierContract, final Bytes alias, final Bytes expectedAddress) {
        given(accountStore.getContractById(verifierContract)).willReturn(contractAccount(alias));
        // The contract service stores bytecode under the numeric id only, so no other id may find it
        given(contractService.getContractBytecode(DEPLOYED_NUMERIC_ID)).willReturn(BYTECODE);

        final var identity = subject.resolveIdentity(verifierContract, accountStore, contractService);

        assertThat(identity.evmAddress()).isEqualTo(expectedAddress);
        assertThat(identity.fingerprint()).isEqualTo(BYTECODE_HASH);
        assertThat(identity.displayName()).isEqualTo("Deployed contract");
        verify(accountStore).getContractById(verifierContract);
        verify(contractService).getContractBytecode(DEPLOYED_NUMERIC_ID);
        verifyNoMoreInteractions(accountStore, contractService);
    }

    private static Stream<Arguments> deployedContractsAsChannelsNameThem() {
        final var byLongZeroAddress =
                ContractID.newBuilder().evmAddress(DEPLOYED_LONG_ZERO_ADDRESS).build();
        final var byAlias = ContractID.newBuilder().evmAddress(DEPLOYED_ALIAS).build();
        return Stream.of(
                Arguments.of(DEPLOYED_NUMERIC_ID, Bytes.EMPTY, DEPLOYED_LONG_ZERO_ADDRESS),
                Arguments.of(byLongZeroAddress, Bytes.EMPTY, DEPLOYED_LONG_ZERO_ADDRESS),
                Arguments.of(DEPLOYED_NUMERIC_ID, DEPLOYED_ALIAS, DEPLOYED_ALIAS),
                Arguments.of(byLongZeroAddress, DEPLOYED_ALIAS, DEPLOYED_ALIAS),
                Arguments.of(byAlias, DEPLOYED_ALIAS, DEPLOYED_ALIAS));
    }

    @ParameterizedTest
    @MethodSource("missingBytecode")
    @DisplayName("given a deployed contract without bytecode, when resolving, then the fingerprint is 32 zero bytes")
    void givenDeployedContractWithoutBytecode_whenResolvingIdentity_thenFingerprintIsZeroHash(final Bytes bytecode) {
        given(accountStore.getContractById(DEPLOYED_NUMERIC_ID)).willReturn(contractAccount(Bytes.EMPTY));
        given(contractService.getContractBytecode(DEPLOYED_NUMERIC_ID)).willReturn(bytecode);

        final var identity = subject.resolveIdentity(DEPLOYED_NUMERIC_ID, accountStore, contractService);

        assertThat(identity.fingerprint()).isEqualTo(ZERO_HASH);
    }

    private static Stream<Bytes> missingBytecode() {
        return Stream.of(null, Bytes.EMPTY);
    }

    @ParameterizedTest
    @MethodSource("notSmartContracts")
    @DisplayName("given a contract id without a smart-contract account, when resolving, then throws")
    void givenContractIdWithoutSmartContractAccount_whenResolvingIdentity_thenThrowsInvalidVerifierContract(
            final ContractID verifierContract, final Account account) {
        given(accountStore.getContractById(verifierContract)).willReturn(account);

        assertThatThrownBy(() -> subject.resolveIdentity(verifierContract, accountStore, contractService))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_INVALID_VERIFIER_CONTRACT));
        verify(contractService, never()).getContractBytecode(any());
    }

    private static Stream<Arguments> notSmartContracts() {
        final var delegatedAccount = Account.newBuilder()
                .accountId(DEPLOYED_ACCOUNT_ID)
                .smartContract(false)
                .build();
        return Stream.of(
                // No account at all, as for the unsupported Sei verifier system contract
                Arguments.of(ContractID.newBuilder().contractNum(0x170L).build(), null),
                Arguments.of(DEPLOYED_NUMERIC_ID, null),
                // An externally owned account with a delegation, which the account store also returns
                Arguments.of(DEPLOYED_NUMERIC_ID, delegatedAccount));
    }

    private static Account contractAccount(final Bytes alias) {
        return Account.newBuilder()
                .accountId(DEPLOYED_ACCOUNT_ID)
                .alias(alias)
                .smartContract(true)
                .build();
    }
}
