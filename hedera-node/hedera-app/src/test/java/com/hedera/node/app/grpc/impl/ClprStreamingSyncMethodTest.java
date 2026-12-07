// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.grpc.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.hedera.hapi.node.state.clpr.ClprStreamingSyncPayload;
import com.hedera.node.app.workflows.clpr.ClprInboundSyncLimits;
import com.hedera.node.app.workflows.clpr.ClprStreamingSyncSession;
import com.hedera.node.app.workflows.clpr.ClprSyncWorkflow;
import com.hedera.node.config.ConfigProvider;
import com.hedera.node.config.VersionedConfigImpl;
import com.hedera.node.config.testfixtures.HederaTestConfigBuilder;
import com.hedera.pbj.runtime.io.buffer.BufferedData;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import io.grpc.Attributes;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.Status;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.hiero.consensus.fakes.noop.NoOpMetrics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Drives {@link ClprStreamingSyncMethod} with an executor and a timer the test runs by hand, so the order of gRPC
 * callbacks, lane work and deadlines is exact.
 */
class ClprStreamingSyncMethodTest {
    private static final Bytes CHANNEL_ID = Bytes.fromHex("0a".repeat(32));
    private static final Bytes FRAME = Bytes.wrap("frame");

    /** Work handed to the worker pool, run only when the test says so. */
    private final Deque<Runnable> workerTasks = new ArrayDeque<>();

    /** Timer tasks in the order they were scheduled: the lifetime deadline first, then each idle deadline. */
    private final List<Runnable> timerTasks = new ArrayList<>();

    private final ScheduledExecutorService timers = mock(ScheduledExecutorService.class);
    private final ClprSyncWorkflow workflow = mock(ClprSyncWorkflow.class);
    private final ClprStreamingSyncSession session = mock(ClprStreamingSyncSession.class);

    @SuppressWarnings("unchecked")
    private final ServerCall<BufferedData, BufferedData> call = mock(ServerCall.class);

    private ClprInboundSyncLimits limits;
    private ClprStreamingSyncMethod subject;

    @BeforeEach
    void setUp() {
        given(timers.schedule(any(Runnable.class), anyLong(), any(TimeUnit.class)))
                .willAnswer(inv -> {
                    timerTasks.add(inv.getArgument(0));
                    return mock(ScheduledFuture.class);
                });
        given(call.getAttributes()).willReturn(Attributes.EMPTY);
        given(call.isReady()).willReturn(true);
        given(workflow.openStreamingSync(any(), any())).willReturn(session);
        given(session.onMessage(any()))
                .willReturn(ClprStreamingSyncPayload.newBuilder()
                        .channelId(CHANNEL_ID)
                        .build());
        withConfig("clpr.inboundSyncMaxStreams", "1");
    }

    @Test
    @DisplayName("a gRPC callback only queues the frame; the session handles it on a worker")
    void callbacksNeverRunSessionWork() {
        final var listener = subject.startCall(call, new Metadata());

        listener.onMessage(BufferedData.wrap(FRAME.toByteArray()));
        verifyNoInteractions(session);

        runWorkers();
        verify(session).onMessage(FRAME);
        verify(call).sendMessage(any());
    }

    @Test
    @DisplayName("the next frame is requested only once the transport can take more")
    void nextFrameWaitsForTheTransport() {
        given(call.isReady()).willReturn(false);
        final var listener = subject.startCall(call, new Metadata());
        verify(call, times(1)).request(1);

        listener.onMessage(BufferedData.wrap(FRAME.toByteArray()));
        runWorkers();
        verify(call, times(1)).request(1);

        given(call.isReady()).willReturn(true);
        listener.onReady();
        runWorkers();
        verify(call, times(2)).request(1);
    }

    @Test
    @DisplayName("a caller that sends nothing before the idle deadline is closed with DEADLINE_EXCEEDED")
    void idleCallerIsClosed() {
        subject.startCall(call, new Metadata());

        fireIdleDeadline(0);
        runWorkers();

        verify(call)
                .close(
                        argThat(status -> status.getCode() == Status.Code.DEADLINE_EXCEEDED
                                && status.getDescription().contains("idle")),
                        any());
    }

    @Test
    @DisplayName("an idle deadline that fired while the caller's frame waited for a worker does not close the stream")
    void staleIdleDeadlineIsIgnored() {
        final var listener = subject.startCall(call, new Metadata());

        // The frame arrives in time, but every worker is busy; the deadline fires before the frame is handled.
        listener.onMessage(BufferedData.wrap(FRAME.toByteArray()));
        fireIdleDeadline(0);
        runWorkers();

        verify(session).onMessage(FRAME);
        verify(call, never()).close(any(), any());
    }

    @Test
    @DisplayName("a stream open for clpr.syncTimeoutSeconds is closed with DEADLINE_EXCEEDED")
    void lifetimeDeadlineCloses() {
        subject.startCall(call, new Metadata());

        timerTasks.getFirst().run();
        runWorkers();

        verify(call)
                .close(
                        argThat(status -> status.getCode() == Status.Code.DEADLINE_EXCEEDED
                                && status.getDescription().contains("lifetime")),
                        any());
    }

    @Test
    @DisplayName("a cancelled stream returns its slot at once, before any queued work runs")
    void cancelReleasesTheSlotAtOnce() {
        final var listener = subject.startCall(call, new Metadata());
        assertThat(limits.tryAdmit(null)).isNull();

        listener.onCancel();

        assertThat(limits.tryAdmit(null)).isNotNull();
    }

    @Test
    @DisplayName("a stream over the limit is closed with RESOURCE_EXHAUSTED before any session is opened")
    void refusedStreamOpensNoSession() {
        withConfig("clpr.inboundSyncMaxStreams", "0");

        subject.startCall(call, new Metadata());

        verify(call).close(argThat(status -> status.getCode() == Status.Code.RESOURCE_EXHAUSTED), any());
        verifyNoInteractions(workflow);
        verify(call, never()).request(1);
    }

    private void withConfig(final String key, final String value) {
        final var config = new VersionedConfigImpl(
                HederaTestConfigBuilder.create().withValue(key, value).getOrCreateConfig(), 1);
        final ConfigProvider configProvider = () -> config;
        limits = new ClprInboundSyncLimits(configProvider, new NoOpMetrics());
        final Executor workers = workerTasks::add;
        subject = new ClprStreamingSyncMethod(workflow, limits, configProvider, workers, timers);
    }

    /** Runs the {@code n}th idle deadline scheduled so far; the first timer task is the lifetime deadline. */
    private void fireIdleDeadline(final int n) {
        timerTasks.get(1 + n).run();
    }

    private void runWorkers() {
        for (Runnable task = workerTasks.poll(); task != null; task = workerTasks.poll()) {
            task.run();
        }
    }
}
