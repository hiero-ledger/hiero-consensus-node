// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.grpc.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.inOrder;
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
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.hiero.consensus.fakes.noop.NoOpMetrics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Drives {@link ClprStreamingSyncMethod} with an executor and a timer the test runs by hand, so the order of gRPC
 * callbacks, lane work and deadlines is exact. Work the test does not run stands for workers that are all busy.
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
        given(session.onMessage(any())).willReturn(reply());
        withConfig("clpr.inboundSyncMaxStreams", "1");
    }

    @Test
    @DisplayName("a gRPC callback only queues the frame; the session handles it on a worker")
    void callbacksNeverRunSessionWork() {
        final var listener = subject.startCall(call, new Metadata());

        listener.onMessage(frame());
        verifyNoInteractions(session);

        runWorkers();
        verify(session).onMessage(FRAME);
        verify(call).sendMessage(any());
    }

    @Test
    @DisplayName("the next frame is requested once the transport can take more, without waiting for a worker")
    void nextFrameWaitsForTheTransport() {
        given(call.isReady()).willReturn(false);
        final var listener = subject.startCall(call, new Metadata());
        verify(call, times(1)).request(1);

        listener.onMessage(frame());
        runWorkers();
        verify(call, times(1)).request(1);

        given(call.isReady()).willReturn(true);
        listener.onReady();
        verify(call, times(2)).request(1);
    }

    @Test
    @DisplayName("a caller that sends nothing is closed at the idle deadline, and its slot returned, without a worker")
    void idleCallerIsClosed() {
        subject.startCall(call, new Metadata());

        fireIdleDeadline(0);

        verify(call)
                .close(
                        argThat(status -> status.getCode() == Status.Code.DEADLINE_EXCEEDED
                                && status.getDescription().contains("idle")),
                        any());
        assertThat(limits.tryAdmit(null)).isNotNull();
    }

    @Test
    @DisplayName("an idle deadline that fires while the caller's frame waits for a worker does not close the stream")
    void idleDeadlineSparesAFrameWaitingForAWorker() {
        final var listener = subject.startCall(call, new Metadata());

        // The frame arrives in time, but every worker is busy; the deadline fires before the frame is handled.
        listener.onMessage(frame());
        fireIdleDeadline(0);
        runWorkers();

        verify(session).onMessage(FRAME);
        verify(call, never()).close(any(), any());
    }

    @Test
    @DisplayName("an idle deadline replaced by a later one does nothing; the later one closes a caller that stays idle")
    void replacedIdleDeadlineDoesNothing() {
        final var listener = subject.startCall(call, new Metadata());
        listener.onMessage(frame());
        runWorkers();

        // Handling the frame cancelled the first deadline and answering it started a second, but the first may already
        // have been running.
        fireIdleDeadline(0);
        verify(call, never()).close(any(), any());

        fireIdleDeadline(1);
        verify(call).close(argThat(status -> status.getCode() == Status.Code.DEADLINE_EXCEEDED), any());
    }

    @Test
    @DisplayName("a stream open for clpr.syncTimeoutSeconds is closed, and its slot returned, without a worker")
    void lifetimeDeadlineCloses() {
        subject.startCall(call, new Metadata());

        fireLifetimeDeadline();

        verify(call)
                .close(
                        argThat(status -> status.getCode() == Status.Code.DEADLINE_EXCEEDED
                                && status.getDescription().contains("lifetime")),
                        any());
        assertThat(limits.tryAdmit(null)).isNotNull();
    }

    @Test
    @DisplayName("a frame still waiting for a worker at the lifetime deadline is dropped, and the slot held until then")
    void lifetimeDeadlineDropsAQueuedFrame() {
        final var listener = subject.startCall(call, new Metadata());
        listener.onMessage(frame());

        fireLifetimeDeadline();
        verify(call).close(argThat(status -> status.getCode() == Status.Code.DEADLINE_EXCEEDED), any());
        assertThat(limits.tryAdmit(null)).isNull();

        runWorkers();
        verifyNoInteractions(session);
        assertThat(limits.tryAdmit(null)).isNotNull();
    }

    @Test
    @DisplayName("a cancelled stream with no work in hand returns its slot at once")
    void cancelReleasesTheSlotAtOnce() {
        final var listener = subject.startCall(call, new Metadata());
        assertThat(limits.tryAdmit(null)).isNull();

        listener.onCancel();

        assertThat(limits.tryAdmit(null)).isNotNull();
    }

    @Test
    @DisplayName("a frame still waiting for a worker when the caller cancels is dropped, and the slot held until then")
    void cancelDropsAQueuedFrame() {
        final var listener = subject.startCall(call, new Metadata());
        listener.onMessage(frame());

        listener.onCancel();
        assertThat(limits.tryAdmit(null)).isNull();

        runWorkers();
        verifyNoInteractions(session);
        assertThat(limits.tryAdmit(null)).isNotNull();
    }

    @Test
    @DisplayName(
            "a stream cancelled while its frame is handled holds its slot until the session returns, then sends nothing")
    void cancelDuringSessionWorkHoldsTheSlot() {
        final var listener = subject.startCall(call, new Metadata());
        final var slotFreeWhileWorking = new AtomicBoolean(true);
        given(session.onMessage(any())).willAnswer(inv -> {
            listener.onCancel();
            slotFreeWhileWorking.set(limits.tryAdmit(null) != null);
            return reply();
        });
        listener.onMessage(frame());

        runWorkers();

        assertThat(slotFreeWhileWorking).isFalse();
        verify(call, never()).sendMessage(any());
        verify(call, never()).close(any(), any());
        assertThat(limits.tryAdmit(null)).isNotNull();
    }

    @Test
    @DisplayName("a frame delivered before the previous one is answered closes the stream; at most one is held")
    void holdsAtMostOneFrame() {
        final var listener = subject.startCall(call, new Metadata());
        listener.onMessage(frame());

        listener.onMessage(frame());

        verify(call).close(argThat(status -> status.getCode() == Status.Code.INTERNAL), any());
        runWorkers();
        verifyNoInteractions(session);
        assertThat(limits.tryAdmit(null)).isNotNull();
    }

    @Test
    @DisplayName("a half-close with nothing to answer closes the call at once, without a worker")
    void halfCloseWithNothingInHandClosesAtOnce() {
        final var listener = subject.startCall(call, new Metadata());

        listener.onHalfClose();

        verify(call).close(argThat(status -> status.getCode() == Status.Code.OK), any());
        assertThat(workerTasks).isEmpty();
        assertThat(limits.tryAdmit(null)).isNotNull();
    }

    @Test
    @DisplayName("a half-close after a frame closes the call once that frame is answered")
    void halfCloseAfterAFrameWaitsForTheAnswer() {
        final var listener = subject.startCall(call, new Metadata());
        listener.onMessage(frame());
        listener.onHalfClose();
        verify(call, never()).close(any(), any());

        runWorkers();

        final var order = inOrder(call);
        order.verify(call).sendMessage(any());
        order.verify(call).close(argThat(status -> status.getCode() == Status.Code.OK), any());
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

    @Test
    @DisplayName("the timer keeps its thread while a deadline is pending, then lets it go, and starts one for the next")
    void timerKeepsNoThreadWhileIdle() throws InterruptedException {
        final var keepAlive = Duration.ofMillis(10);
        final var timer = ClprStreamingSyncMethod.newTimer(keepAlive);
        try {
            final var deadline = timer.schedule(() -> {}, 1, TimeUnit.HOURS);
            Thread.sleep(keepAlive.multipliedBy(10));
            assertThat(timer.getPoolSize()).isEqualTo(1);

            deadline.cancel(false);
            awaitNoThreads(timer);

            final var nextDeadline = new CountDownLatch(1);
            timer.schedule(nextDeadline::countDown, 0, TimeUnit.MILLISECONDS);
            assertThat(nextDeadline.await(10, TimeUnit.SECONDS)).isTrue();
        } finally {
            timer.shutdownNow();
        }
    }

    private static void awaitNoThreads(final ScheduledThreadPoolExecutor timer) throws InterruptedException {
        final long giveUpAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (timer.getPoolSize() > 0 && System.nanoTime() < giveUpAt) {
            Thread.sleep(5);
        }
        assertThat(timer.getPoolSize()).isZero();
    }

    private void withConfig(final String key, final String value) {
        final var config = new VersionedConfigImpl(
                HederaTestConfigBuilder.create().withValue(key, value).getOrCreateConfig(), 1);
        final ConfigProvider configProvider = () -> config;
        limits = new ClprInboundSyncLimits(configProvider, new NoOpMetrics());
        final Executor workers = workerTasks::add;
        subject = new ClprStreamingSyncMethod(workflow, limits, configProvider, workers, timers);
    }

    private static BufferedData frame() {
        return BufferedData.wrap(FRAME.toByteArray());
    }

    private static ClprStreamingSyncPayload reply() {
        return ClprStreamingSyncPayload.newBuilder().channelId(CHANNEL_ID).build();
    }

    private void fireLifetimeDeadline() {
        timerTasks.getFirst().run();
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
