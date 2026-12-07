// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.grpc.impl;

import static java.util.Objects.requireNonNull;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.util.concurrent.MoreExecutors;
import com.hedera.hapi.node.state.clpr.ClprStreamingSyncPayload;
import com.hedera.node.app.workflows.clpr.ClprInboundSyncLimits;
import com.hedera.node.app.workflows.clpr.ClprStreamingSyncSession;
import com.hedera.node.app.workflows.clpr.ClprSyncWorkflow;
import com.hedera.node.config.ConfigProvider;
import com.hedera.node.config.data.ClprConfig;
import com.hedera.pbj.runtime.io.buffer.BufferedData;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.base.time.Time;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.Marker;
import org.apache.logging.log4j.MarkerManager;
import org.hiero.base.concurrent.throttle.RateLimitedLogger;

/**
 * gRPC handler for the bidirectional-streaming CLPR {@code sync}: admission, flow control, marshaling, and closing the
 * call at the right moment. All protocol decisions belong to the {@link ClprStreamingSyncSession} this opens per
 * stream.
 *
 * <p><b>Admission.</b> {@link ClprInboundSyncLimits} admits a stream before any session is opened or any state is
 * read; a refused stream is closed with {@code RESOURCE_EXHAUSTED}. An admitted stream holds its slot until the call
 * ends, and its session charges local verification and bundle builds to the same permit.
 *
 * <p><b>Threads.</b> The gRPC server runs every handler on its Netty event loops, which also serve HAPI. Session work
 * (parsing, local verification, building a bundle) must never run there, so the gRPC callbacks below only copy a frame
 * or note an event, and enqueue it. Each stream gets a sequential lane over a small worker pool shared by every stream,
 * so its events run one at a time and in order, on at most {@link #WORKER_THREADS} threads in total.
 *
 * <p><b>Flow control.</b> The caller's next frame is requested only after the previous one is answered and the
 * transport can take more, so each stream holds at most one inbound frame and one unread reply.
 *
 * <p><b>Deadlines.</b> A stream is closed with {@code DEADLINE_EXCEEDED} once the caller has been idle for
 * {@code clpr.inboundSyncIdleTimeout}, neither sending its next frame nor reading this node's reply; or once it has been
 * open for {@code clpr.syncTimeoutSeconds}, the deadline this node's own sync client uses.
 *
 * <p>A single instance serves every stream; the per-stream state lives in the session and its {@link InboundStream}.
 */
public final class ClprStreamingSyncMethod implements ServerCallHandler<BufferedData, BufferedData> {
    private static final Logger logger = LogManager.getLogger(ClprStreamingSyncMethod.class);
    private static final Marker CLPR = MarkerManager.getMarker("CLPR");
    private static final Duration SUMMARY_PERIOD = Duration.ofMinutes(1);

    /** Worker threads shared by every inbound stream; they bound the CPU that inbound sync work can use at once. */
    @VisibleForTesting
    static final int WORKER_THREADS = 2;

    /** Source of the process-local call id that separates successive streams, shared with the session it opens. */
    private static final AtomicLong CALL_COUNTER = new AtomicLong();

    /** The listener for a call closed in {@link #startCall}; gRPC may still deliver its final callbacks. */
    private static final ServerCall.Listener<BufferedData> CLOSED_CALL = new ServerCall.Listener<>() {};

    private final ClprSyncWorkflow workflow;
    private final ClprInboundSyncLimits limits;
    private final ConfigProvider configProvider;
    private final Executor workers;
    private final ScheduledExecutorService timers;

    private final RateLimitedLogger abortLog = summaryLog();
    private final RateLimitedLogger expiryLog = summaryLog();
    private final RateLimitedLogger failureLog = summaryLog();

    /**
     * Creates the handler with its own worker pool and timer, whose threads are daemons that exit when idle.
     *
     * @param workflow opens a session per admitted stream
     * @param limits admits streams and budgets their work
     * @param configProvider supplies the stream deadlines
     */
    public ClprStreamingSyncMethod(
            @NonNull final ClprSyncWorkflow workflow,
            @NonNull final ClprInboundSyncLimits limits,
            @NonNull final ConfigProvider configProvider) {
        this(workflow, limits, configProvider, newWorkerPool(), newTimer());
    }

    @VisibleForTesting
    ClprStreamingSyncMethod(
            @NonNull final ClprSyncWorkflow workflow,
            @NonNull final ClprInboundSyncLimits limits,
            @NonNull final ConfigProvider configProvider,
            @NonNull final Executor workers,
            @NonNull final ScheduledExecutorService timers) {
        this.workflow = requireNonNull(workflow);
        this.limits = requireNonNull(limits);
        this.configProvider = requireNonNull(configProvider);
        this.workers = requireNonNull(workers);
        this.timers = requireNonNull(timers);
    }

    @Override
    public ServerCall.Listener<BufferedData> startCall(
            @NonNull final ServerCall<BufferedData, BufferedData> call, @NonNull final Metadata headers) {
        // Runs on a Netty event loop: no state read and no session before the stream is admitted.
        final var permit = limits.tryAdmit(
                ClprInboundSyncLimits.sourceOf(call.getAttributes().get(Grpc.TRANSPORT_ATTR_REMOTE_ADDR)));
        if (permit == null) {
            call.close(Status.RESOURCE_EXHAUSTED.withDescription("CLPR inbound sync is busy"), new Metadata());
            return CLOSED_CALL;
        }
        final String correlationId = "clpr-sync[" + CALL_COUNTER.incrementAndGet() + "]";
        final ClprStreamingSyncSession session;
        try {
            session = workflow.openStreamingSync(correlationId, permit);
        } catch (final RuntimeException e) {
            permit.close();
            call.close(Status.fromThrowable(e), trailersOf(e));
            return CLOSED_CALL;
        }
        final var config = configProvider.getConfiguration().getConfigData(ClprConfig.class);
        final var stream = new InboundStream(correlationId, call, session, permit, config.inboundSyncIdleTimeout());
        stream.start(Duration.ofSeconds(config.syncTimeoutSeconds()));
        return stream;
    }

    @NonNull
    private static BufferedData toBuffer(@NonNull final ClprStreamingSyncPayload reply) throws IOException {
        final var buffer = BufferedData.allocate(ClprStreamingSyncPayload.PROTOBUF.measureRecord(reply));
        ClprStreamingSyncPayload.PROTOBUF.write(reply, buffer);
        buffer.flip();
        return buffer;
    }

    @NonNull
    private static Metadata trailersOf(@NonNull final Throwable t) {
        final var trailers = Status.trailersFromThrowable(t);
        return trailers == null ? new Metadata() : trailers;
    }

    /**
     * The worker pool behind every stream's lane. Its queue needs no bound of its own: a sequential lane hands the pool
     * at most one task at a time, and admission bounds the number of lanes.
     */
    @NonNull
    private static Executor newWorkerPool() {
        final var pool = new ThreadPoolExecutor(
                WORKER_THREADS,
                WORKER_THREADS,
                1,
                TimeUnit.MINUTES,
                new LinkedBlockingQueue<>(),
                Thread.ofPlatform().name("clpr-inbound-sync-", 0).daemon(true).factory());
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    @NonNull
    private static ScheduledExecutorService newTimer() {
        final var timer = new ScheduledThreadPoolExecutor(
                1,
                Thread.ofPlatform()
                        .name("clpr-inbound-sync-timer-", 0)
                        .daemon(true)
                        .factory());
        // Every answered frame cancels an idle deadline, which must not linger in the queue until it would have fired.
        timer.setRemoveOnCancelPolicy(true);
        return timer;
    }

    @NonNull
    private static RateLimitedLogger summaryLog() {
        return new RateLimitedLogger(logger, Time.getCurrent(), SUMMARY_PERIOD);
    }

    /**
     * One admitted stream. Its gRPC callbacks run on a Netty event loop and only enqueue work on the stream's lane.
     * Every other method runs on the lane, one at a time, so the fields only they use need no synchronization.
     */
    private final class InboundStream extends ServerCall.Listener<BufferedData> {
        /** Log prefix tying every line of this exchange together: the call id, shared with the session it drives. */
        private final String tag;

        private final ServerCall<BufferedData, BufferedData> call;
        private final ClprStreamingSyncSession session;
        private final ClprInboundSyncLimits.Permit permit;
        private final Duration idleTimeout;
        private final Executor lane = MoreExecutors.newSequentialExecutor(workers);

        /** Coalesces readiness signals, so at most one is queued on the lane at a time. */
        private final AtomicBoolean readinessQueued = new AtomicBoolean();

        /** Closes the stream once it has been open too long; cancelled from any thread when the call ends. */
        @Nullable
        private volatile ScheduledFuture<?> lifetimeTimer;

        // Used only on the lane, apart from start(), which runs before gRPC can deliver any callback.
        @Nullable
        private ScheduledFuture<?> idleTimer;

        /**
         * Identifies the current idle deadline. A deadline that fired while the caller's next frame was queued behind
         * busy workers is stale once that frame is handled, and must not close the stream.
         */
        private long idleDeadline;

        /** Whether this side closed the call, or the call ended; nothing more is done once set. */
        private boolean closed;

        private boolean headersSent;

        /** Whether the next frame is waiting for the transport to drain this side's last reply. */
        private boolean awaitingReadiness;

        /** Messages received from the peer so far. */
        private int readsCount;

        /** Messages written back to the peer so far. */
        private int writesCount;

        InboundStream(
                @NonNull final String correlationId,
                @NonNull final ServerCall<BufferedData, BufferedData> call,
                @NonNull final ClprStreamingSyncSession session,
                @NonNull final ClprInboundSyncLimits.Permit permit,
                @NonNull final Duration idleTimeout) {
            this.tag = correlationId;
            this.call = call;
            this.session = session;
            this.permit = permit;
            this.idleTimeout = idleTimeout;
        }

        /** Starts both deadlines and asks for the caller's first frame. */
        void start(@NonNull final Duration lifetime) {
            lifetimeTimer =
                    timers.schedule(() -> enqueue(() -> expire("lifetime")), lifetime.toNanos(), TimeUnit.NANOSECONDS);
            idleTimer = scheduleIdleDeadline();
            call.request(1);
        }

        @Override
        public void onMessage(@NonNull final BufferedData frame) {
            // Event loop: copy the frame and hand it off, nothing else.
            final var bytes = frame.getBytes(0, frame.length());
            enqueue(() -> handle(bytes));
        }

        @Override
        public void onHalfClose() {
            enqueue(this::halfClosed);
        }

        @Override
        public void onReady() {
            if (readinessQueued.compareAndSet(false, true)) {
                enqueue(this::ready);
            }
        }

        @Override
        public void onCancel() {
            release();
            enqueue(this::cancelled);
        }

        @Override
        public void onComplete() {
            release();
        }

        private void enqueue(@NonNull final Runnable task) {
            try {
                lane.execute(task);
            } catch (final RejectedExecutionException e) {
                // The pool's queue is unbounded, so only a shut-down pool rejects work.
                failureLog.error(CLPR, "{} could not schedule CLPR streaming sync work", tag, e);
            }
        }

        private void handle(@NonNull final Bytes frame) {
            if (closed) {
                return;
            }
            cancelIdleDeadline();
            final int readSeq = ++readsCount;
            logger.debug("{} readNumber={} new streaming message received", tag, readSeq);
            try {
                final var response = session.onMessage(frame);
                if (response != null) {
                    send(response, readSeq);
                } else {
                    logger.debug("{} readNumber={} no response to send", tag, readSeq);
                }
                // Close only once BOTH sides have gone terminal. Closing as soon as this side runs out would
                // drop whatever the peer was still about to write.
                if (session.isComplete()) {
                    close(Status.OK, new Metadata());
                } else {
                    awaitCaller();
                }
            } catch (final Exception e) {
                if (closed) {
                    return;
                }
                if (!(e instanceof StatusRuntimeException)) {
                    failureLog.error(
                            CLPR, "{} unexpected exception while handling a CLPR streaming sync message", tag, e);
                }
                close(Status.fromThrowable(e), trailersOf(e));
            }
        }

        private void send(@NonNull final ClprStreamingSyncPayload response, final int readSeq) throws IOException {
            if (!headersSent) {
                call.sendHeaders(new Metadata());
                headersSent = true;
            }
            final int writeSeq = ++writesCount;
            logger.debug(
                    "{} readNumber={} writeNumber={} sending response to CLPR streaming sync message",
                    tag,
                    readSeq,
                    writeSeq);
            call.sendMessage(toBuffer(response));
        }

        /** Waits for the caller: starts the idle deadline and asks for its next frame once the transport has room. */
        private void awaitCaller() {
            idleTimer = scheduleIdleDeadline();
            if (call.isReady()) {
                call.request(1);
            } else {
                awaitingReadiness = true;
            }
        }

        private void ready() {
            readinessQueued.set(false);
            if (!closed && awaitingReadiness && call.isReady()) {
                awaitingReadiness = false;
                call.request(1);
            }
        }

        private void halfClosed() {
            // The peer half-closed, so it will send nothing more; this side is free to close too.
            logger.debug(
                    "{} CLPR streaming sync message stream completed. {} read(s) {} write(s)",
                    tag,
                    readsCount,
                    writesCount);
            close(Status.OK, new Metadata());
        }

        private void cancelled() {
            if (closed) {
                return;
            }
            // The peer aborted or canceled. There is nothing else to release: the session holds no resources beyond
            // the partial exchange state, which is discarded with it.
            closed = true;
            cancelIdleDeadline();
            abortLog.info(
                    CLPR, "{} stream aborted by peer after {} read(s) and {} write(s)", tag, readsCount, writesCount);
        }

        private void expire(@NonNull final String deadline) {
            if (closed) {
                return;
            }
            expiryLog.info(
                    CLPR,
                    "{} closing an inbound CLPR sync stream at its {} deadline after {} read(s) and {} write(s)",
                    tag,
                    deadline,
                    readsCount,
                    writesCount);
            close(
                    Status.DEADLINE_EXCEEDED.withDescription("CLPR sync stream reached its " + deadline + " deadline"),
                    new Metadata());
        }

        private void close(@NonNull final Status status, @NonNull final Metadata trailers) {
            if (closed) {
                return;
            }
            closed = true;
            cancelIdleDeadline();
            // The stream does no more work, so its slot can go back now rather than when the transport finishes.
            release();
            logger.debug(
                    "{} closing with {} after {} read(s) and {} write(s)",
                    tag,
                    status.getCode(),
                    readsCount,
                    writesCount);
            call.close(status, trailers);
        }

        /** Returns the stream's slot and stops its lifetime deadline. Safe from any thread, and idempotent. */
        private void release() {
            permit.close();
            final var timer = lifetimeTimer;
            if (timer != null) {
                timer.cancel(false);
            }
        }

        @NonNull
        private ScheduledFuture<?> scheduleIdleDeadline() {
            final long deadline = ++idleDeadline;
            return timers.schedule(
                    () -> enqueue(() -> expireIdle(deadline)), idleTimeout.toNanos(), TimeUnit.NANOSECONDS);
        }

        private void expireIdle(final long deadline) {
            if (deadline == idleDeadline && idleTimer != null) {
                expire("idle");
            }
        }

        private void cancelIdleDeadline() {
            if (idleTimer != null) {
                idleTimer.cancel(false);
                idleTimer = null;
            }
        }
    }
}
