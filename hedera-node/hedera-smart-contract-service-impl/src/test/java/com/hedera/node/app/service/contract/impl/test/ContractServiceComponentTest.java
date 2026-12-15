// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.contract.impl.test;

import static com.hedera.node.app.service.contract.impl.test.TestHelpers.DEFAULT_CONFIG;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import com.hedera.node.app.service.contract.impl.DaggerContractServiceComponent;
import com.hedera.node.app.service.contract.impl.exec.metrics.ContractMetrics;
import com.hedera.node.app.service.contract.impl.exec.scope.DefaultVerificationStrategies;
import com.hedera.node.app.service.contract.impl.exec.utils.SystemContractMethodRegistry;
import com.hedera.node.app.service.contract.impl.hevm.HederaEvmVersion;
import com.hedera.node.app.service.contract.impl.nativelibverification.NativeLibVerifier;
import com.hedera.node.app.service.entityid.EntityIdFactory;
import com.hedera.node.app.spi.signatures.SignatureVerifier;
import com.hedera.node.config.data.ContractsConfig;
import java.time.InstantSource;
import java.util.EnumSet;
import java.util.Set;
import java.util.function.Supplier;
import org.hiero.consensus.fakes.noop.NoOpMetrics;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class ContractServiceComponentTest {
    @Mock
    private SignatureVerifier signatureVerifier;

    @Mock
    private EntityIdFactory entityIdFactory;

    @Test
    void transactionProcessorsAreBuiltOncePerEvmVersion() {
        final Supplier<ContractsConfig> config = () -> DEFAULT_CONFIG.getConfigData(ContractsConfig.class);
        final var methodRegistry = new SystemContractMethodRegistry();
        final var component = DaggerContractServiceComponent.factory()
                .create(
                        InstantSource.system(),
                        signatureVerifier,
                        new DefaultVerificationStrategies(),
                        null,
                        new ContractMetrics(new NoOpMetrics(), config, methodRegistry),
                        methodRegistry,
                        Set.of(),
                        config,
                        entityIdFactory,
                        new NativeLibVerifier(config));

        final var processors = component.transactionProcessors();

        assertEquals(EnumSet.allOf(HederaEvmVersion.class), processors.keySet());
        // Same instances on every request, so a startup build is the one transactions reuse
        processors.forEach((version, processor) ->
                assertSame(processor, component.transactionProcessors().get(version)));
    }
}
