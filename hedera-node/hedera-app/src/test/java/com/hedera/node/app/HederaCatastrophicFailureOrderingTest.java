// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app;

import static org.hiero.consensus.model.status.PlatformStatus.CATASTROPHIC_FAILURE;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.withSettings;

import com.hedera.node.app.blocks.BlockStreamManager;
import com.hedera.node.app.blocks.failure.IssDetectionStagingCoordinator;
import com.hedera.node.app.blocks.failure.TriageBlockStagingCoordinator;
import com.hedera.node.app.blocks.impl.streaming.BlockNodeConnectionManager;
import com.hedera.node.app.config.ConfigProviderImpl;
import com.hedera.node.app.quiescence.QuiescenceController;
import com.hedera.node.app.spi.AppContext;
import com.hedera.node.app.workflows.clpr.ClprRuntime;
import com.hedera.node.config.VersionedConfigImpl;
import com.hedera.node.config.data.BlockStreamConfig;
import com.hedera.node.config.testfixtures.HederaTestConfigBuilder;
import com.swirlds.platform.system.Platform;
import java.lang.reflect.Field;
import java.time.InstantSource;
import org.hiero.consensus.adapter.common.transaction.TransactionPoolNexus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Pins the ordering inside {@link Hedera#newPlatformStatus} for {@code CATASTROPHIC_FAILURE}: the
 * block-stream triage flush ({@link BlockStreamManager#notifyFatalEvent()} then
 * {@link BlockStreamManager#awaitFatalShutdown}) must run BEFORE {@link BlockNodeConnectionManager#shutdown()}, whose
 * {@code BlockBufferService.shutdown()} clears the in-memory buffer the gRPC writer flushes the open block from. If
 * that shutdown ran first the open block would be silently lost in {@code writerMode=GRPC}.
 *
 * <p>{@code Hedera} has no test seam, so this uses a {@code CALLS_REAL_METHODS} partial mock with its
 * collaborators injected by reflection — just enough to drive {@code newPlatformStatus(CATASTROPHIC_FAILURE)} and
 * assert the call order with {@link InOrder}.
 */
@ExtendWith(MockitoExtension.class)
class HederaCatastrophicFailureOrderingTest {

    @Mock
    private HederaInjectionComponent daggerApp;

    @Mock
    private BlockStreamManager blockStreamManager;

    @Mock
    private BlockNodeConnectionManager blockNodeConnectionManager;

    @Mock
    private TriageBlockStagingCoordinator triageBlockStagingCoordinator;

    @Mock
    private IssDetectionStagingCoordinator issDetectionStagingCoordinator;

    @Mock
    private ClprRuntime clprRuntime;

    @Mock
    private QuiescenceController quiescenceController;

    @Mock
    private TransactionPoolNexus transactionPool;

    @Mock
    private Platform platform;

    @Mock
    private ConfigProviderImpl configProvider;

    @Mock
    private AppContext appContext;

    @Test
    void flushesOpenBlocksBeforeShuttingDownBlockNodeConnectionsOnCatastrophicFailure() throws Exception {
        final var hedera = mock(Hedera.class, withSettings().defaultAnswer(CALLS_REAL_METHODS));

        given(daggerApp.blockStreamManager()).willReturn(blockStreamManager);
        given(daggerApp.blockNodeConnectionManager()).willReturn(blockNodeConnectionManager);
        given(daggerApp.clprRuntime()).willReturn(clprRuntime);
        given(daggerApp.quiescenceController()).willReturn(quiescenceController);
        given(daggerApp.triageBlockStagingCoordinator()).willReturn(triageBlockStagingCoordinator);
        given(daggerApp.issDetectionStagingCoordinator()).willReturn(issDetectionStagingCoordinator);

        // The configuration in effect does not stream to block nodes. The connection shutdown does not depend on it
        // (so the stub is lenient): it can be a configuration that a transaction is still trying out.
        final var config = HederaTestConfigBuilder.create()
                .withConfigDataType(BlockStreamConfig.class)
                .withValue("blockStream.writerMode", "FILE")
                .getOrCreateConfig();
        lenient().when(configProvider.getConfiguration()).thenReturn(new VersionedConfigImpl(config, 1L));

        // isNotEmbedded() compares the app context's instant source by reference to InstantSource.system(); match it so
        // the embedded guard does not skip the connection shutdown whose order we are asserting.
        given(appContext.instantSource()).willReturn(InstantSource.system());

        // shutdownGrpcServer() is a real, unrelated method on this path; neutralize it (do*-form avoids invoking it).
        doNothing().when(hedera).shutdownGrpcServer();

        setField(hedera, "daggerApp", daggerApp);
        setField(hedera, "configProvider", configProvider);
        setField(hedera, "platform", platform);
        setField(hedera, "transactionPool", transactionPool);
        setField(hedera, "appContext", appContext);

        given(issDetectionStagingCoordinator.currentIncidentFolder()).willReturn("2026-06-16T14-32-05Z");

        hedera.newPlatformStatus(CATASTROPHIC_FAILURE);

        final InOrder inOrder = inOrder(
                blockStreamManager,
                issDetectionStagingCoordinator,
                blockNodeConnectionManager,
                triageBlockStagingCoordinator);
        inOrder.verify(blockStreamManager).notifyFatalEvent();
        inOrder.verify(blockStreamManager).awaitFatalShutdown(any());
        // The ISS-round block must be captured BEFORE the connection shutdown clears the in-memory buffer: in gRPC
        // mode a closed, proven ISS block lives only in that buffer, so capturing after shutdown would find nothing.
        inOrder.verify(issDetectionStagingCoordinator).stageDetectedIssOnFailure();
        inOrder.verify(blockNodeConnectionManager).shutdown();
        // The flushed triage set is staged AFTER shutdown, grouped under the ISS block's incident folder.
        inOrder.verify(triageBlockStagingCoordinator).stageFlushedTriageBlocks("2026-06-16T14-32-05Z");
    }

    private static void setField(final Object target, final String name, final Object value) throws Exception {
        final Field field = Hedera.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
