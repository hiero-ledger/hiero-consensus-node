// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.clpr;

import static com.hedera.node.app.service.clpr.BuiltinVerifierIdentity.BESU_QBFT;
import static com.hedera.node.app.service.clpr.BuiltinVerifierIdentity.CANTON;
import static com.hedera.node.app.service.clpr.BuiltinVerifierIdentity.ETHEREUM_SYNC_COMMITTEE;
import static com.hedera.node.app.service.clpr.BuiltinVerifierIdentity.HIERO_TSS;
import static org.assertj.core.api.Assertions.assertThat;

import com.hedera.hapi.node.base.ContractID;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class BuiltinVerifierIdentityTest {

    @ParameterizedTest
    @MethodSource("builtIns")
    @DisplayName("given a built-in's number or EVM address, then find returns it with its pinned identity")
    void givenBuiltInNumberOrEvmAddress_thenFindReturnsItWithItsPinnedIdentity(
            final BuiltinVerifierIdentity builtIn,
            final String address,
            final String fingerprint,
            final String displayName) {
        final var byNumber =
                ContractID.newBuilder().contractNum(Long.parseLong(address, 16)).build();
        final var byEvmAddress =
                ContractID.newBuilder().evmAddress(Bytes.fromHex(address)).build();

        assertThat(BuiltinVerifierIdentity.find(byNumber)).containsSame(builtIn);
        assertThat(BuiltinVerifierIdentity.find(byEvmAddress)).containsSame(builtIn);
        assertThat(builtIn.evmAddress()).isEqualTo(Bytes.fromHex(address));
        assertThat(builtIn.fingerprint()).isEqualTo(Bytes.fromHex(fingerprint));
        assertThat(builtIn.displayName()).isEqualTo(displayName);
    }

    private static Stream<Arguments> builtIns() {
        // Pin the fingerprints, so changing a permanent label cannot silently change the ones Channels record
        return Stream.of(
                Arguments.of(
                        HIERO_TSS,
                        "000000000000000000000000000000000000016e",
                        "9a0239cbc7be7e16347b8bfe6ab37f7a55d4eb688a0c8b6b141cc5035acac51e",
                        "Hiero TSS (0x16e)"),
                Arguments.of(
                        BESU_QBFT,
                        "000000000000000000000000000000000000016f",
                        "9bb5a67f672529e6928db26e11d0a93f56f2f3581fda619f737e3e1615c3e909",
                        "Besu QBFT (0x16f)"),
                Arguments.of(
                        ETHEREUM_SYNC_COMMITTEE,
                        "0000000000000000000000000000000000000171",
                        "962abc985d9e3cd97cc8598b2399f85e948187d8e56cbb988b4dad04e60c398c",
                        "Ethereum sync committee (0x171)"),
                Arguments.of(
                        CANTON,
                        "0000000000000000000000000000000000000173",
                        "8779a561b39aa363dda50c36f7df7e7e11262d62a1c3114752f5691271d984a9",
                        "Canton (0x173)"));
    }

    @ParameterizedTest
    @MethodSource("otherContracts")
    @DisplayName("given a contract id that names no built-in, then find returns empty")
    void givenContractIdNamingNoBuiltIn_thenFindReturnsEmpty(final ContractID contractId) {
        assertThat(BuiltinVerifierIdentity.find(contractId)).isEmpty();
    }

    private static Stream<ContractID> otherContracts() {
        return Stream.of(
                // The unsupported Sei verifier system contract, by number and by EVM address
                ContractID.newBuilder().contractNum(0x170L).build(),
                ContractID.newBuilder()
                        .evmAddress(Bytes.fromHex("0000000000000000000000000000000000000170"))
                        .build(),
                // A deployed contract
                ContractID.newBuilder().contractNum(5001L).build(),
                // An EVM alias whose low bytes are those of the Hiero TSS address
                ContractID.newBuilder()
                        .evmAddress(Bytes.fromHex("ff0000000000000000000000000000000000016e"))
                        .build(),
                // Neither a number nor an EVM address
                ContractID.newBuilder().shardNum(0L).realmNum(0L).build());
    }

    @Test
    @DisplayName("given a built-in's number in another shard and realm, then find still returns the built-in")
    void givenBuiltInNumberInOtherShardAndRealm_thenFindStillReturnsTheBuiltIn() {
        final var otherShardAndRealm = ContractID.newBuilder()
                .shardNum(5L)
                .realmNum(5L)
                .contractNum(0x16eL)
                .build();

        assertThat(BuiltinVerifierIdentity.find(otherShardAndRealm)).containsSame(HIERO_TSS);
    }
}
