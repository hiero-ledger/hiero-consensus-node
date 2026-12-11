// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.clpr.impl.test;

import static com.hedera.node.app.service.clpr.impl.ClprChainIdValidator.MAX_CHAIN_NAMESPACE_LENGTH;
import static com.hedera.node.app.service.clpr.impl.ClprChainIdValidator.MAX_CHAIN_REFERENCE_LENGTH;
import static com.hedera.node.app.service.clpr.impl.ClprChainIdValidator.MIN_CHAIN_NAMESPACE_LENGTH;
import static com.hedera.node.app.service.clpr.impl.ClprChainIdValidator.isValidChainId;
import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ClprChainIdValidatorTest {
    @ParameterizedTest
    @ValueSource(
            strings = {
                "hedera:testnet",
                "eip155:295",
                "sei:atlantic-2",
                "canton:A-z_9",
                "cosmos:cosmoshub-3",
                "hiero:Local_Net-1"
            })
    void wellFormedChainIdsAreValid(final String chainId) {
        assertThat(isValidChainId(chainId)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "hedera",
                ":testnet",
                "hedera:",
                "besu:qbft:testnet",
                "hedera::testnet",
                "Hedera:testnet",
                "hed_era:testnet",
                "hedera:test.net",
                "hedera:test net",
                "hedera:tëstnet",
                "hedera:\u0000testnet",
                "hedera:testnet\n"
            })
    void malformedChainIdsAreInvalid(final String chainId) {
        assertThat(isValidChainId(chainId)).isFalse();
    }

    @Test
    void chainIdComponentLengthsAreBounded() {
        final var reference = "r";
        assertThat(isValidChainId("a".repeat(MIN_CHAIN_NAMESPACE_LENGTH) + ":" + reference))
                .isTrue();
        assertThat(isValidChainId("a".repeat(MIN_CHAIN_NAMESPACE_LENGTH - 1) + ":" + reference))
                .isFalse();
        assertThat(isValidChainId("a".repeat(MAX_CHAIN_NAMESPACE_LENGTH) + ":" + reference))
                .isTrue();
        assertThat(isValidChainId("a".repeat(MAX_CHAIN_NAMESPACE_LENGTH + 1) + ":" + reference))
                .isFalse();
        assertThat(isValidChainId("hedera:" + "r".repeat(MAX_CHAIN_REFERENCE_LENGTH)))
                .isTrue();
        assertThat(isValidChainId("hedera:" + "r".repeat(MAX_CHAIN_REFERENCE_LENGTH + 1)))
                .isFalse();
    }
}
