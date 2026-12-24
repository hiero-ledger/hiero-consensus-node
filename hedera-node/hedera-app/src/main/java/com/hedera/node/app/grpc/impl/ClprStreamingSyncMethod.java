// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.grpc.impl;

import static java.util.Objects.requireNonNull;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.util.concurrent.MoreExecutors;
import com.hedera.hapi.node.state.clpr.ClprStreamingSyncPayload;
import com.hedera.node.app.workflows.clpr.ClprInboundSyncLimits;
import com.hedera.node.app.workflows.clpr.ClprInboundSyncLimits.Admitted;
import com.hedera.node.app.workflows.clpr.ClprInboundSyncLimits.Refused;
import com.hedera.node.app.workflows.clpr.ClprStreamingSyncSession;
import com.hedera.node.app.workflows.clpr.ClprSyncCloseReason;
import com.hedera.node.app.workflows.clpr.ClprSyncWorkflow;
import com.hedera.node.config.ConfigProvider;
import com.hedera.node.config.data.ClprConfig;
import com.hedera.pbj.runtime.io.buffer.BufferedData;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.base.time.Time;
import com.swirlds.metrics.api.Counter;
import com.swirlds.metrics.api.IntegerGauge;
import com.swirlds.metrics.api.Metrics;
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
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.Marker;
import org.apache.logging.log4j.MarkerManager;
import org.hiero.base.concurrent.throttle.RateLimitedLogger;
import org.hiero.consensus.metrics.RunningAverageMetric;

/**
 * gRPC handler for the bidirectional-streaming CLPR {@code sync}: admission, flow control, marshaling, and closing the
 * call at the right moment. All protocol decisions belong to the {@link ClprStreamingSyncSession} this opens per
 * stream.
 *
 * <p><b>Admission.</b> {@link ClprInboundSyncLimits} admits a stream before any session is opened or any state is
 * read, by the node-wide limit and the limit for the caller's source address, the transport's view of its address; a
 * refused stream is closed with {@code RESOURCE_EXHAUSTED}. An admitted stream holds its slot until the call has ended
 * and none of its work is running or queued, and its session charges local verification and bundle builds to the same
 * permit. A frame not yet handled when the call ends is dropped unread.
 *
 * <p><b>Threads.</b> The gRPC server runs every handler on its Netty event loops, which also serve HAPI. Session work
 * (parsing, local verification, building a bundle) must never run there, so a gRPC callback below only copies a frame
 * and queues it, or takes a short step such as asking for the next frame or closing the call. Each stream gets a
 * sequential lane over a small worker pool shared by every stream, so its frames are handled one at a time and in
 * order, on at most {@link #WORKER_THREADS} threads in total. Only session work needs a worker.
 *
 * <p><b>Flow control.</b> The caller's next frame is requested only after the previous one is answered and the
 * transport can take more, so each stream holds at most one inbound frame and one unread reply.
 *
 * <p><b>Deadlines.</b> A stream is closed with {@code DEADLINE_EXCEEDED} if the caller sends no first frame within
 * {@code clpr.inboundSyncFirstFrameTimeout} of admission; once it has been idle for {@code clpr.inboundSyncIdleTimeout},
 * neither sending its next frame nor reading this node's reply; or once it has been open for
 * {@code clpr.syncTimeoutSeconds}, the deadline this node's own sync client uses. A frame that arrives in time counts
 * as arrived even while it waits for a worker. The timer closes the call itself, so a deadline holds even while every
 * worker is busy.
 *
 * <p><b>Close reasons.</b> A refusal, a deadline close, and a close because the caller went over its session's
 * receiver limits name their {@link ClprSyncCloseReason} in a trailer, so a Hiero sync client can tell them from a
 * failing endpoint. The session reports going over a limit as a {@link StatusRuntimeException} with that status and
 * trailer, which closes the stream as it is.
 *
 * <p><b>Failures.</b> If opening a session, starting a stream or the session itself throws, the call is closed and the
 * stream's slot goes back; an {@link Error} is then rethrown. A stream that cannot start, for example because a
 * deadline cannot be scheduled, is closed with {@code UNAVAILABLE}. An {@link Error} while answering a frame, such as
 * from the transport, also ends the stream and returns its slot before it propagates.
 *
 * <p><b>Metrics.</b> Besides the admission metrics of {@link ClprInboundSyncLimits}, this reports in the {@code clpr}
 * category the streams closed at each deadline ({@code inboundSyncFirstFrameDeadlineCloses},
 * {@code inboundSyncIdleDeadlineCloses} and {@code inboundSyncLifetimeDeadlineCloses}), the streams with a frame
 * waiting for a worker ({@code inboundSyncFramesWaiting}), and the average time a frame waits for a worker
 * ({@code inboundSyncFrameWaitMsAvg}).
 *
 * <p>A single instance serves every stream; the per-stream state lives in the session and its {@link InboundStream}.
 */
public final class ClprStreamingSyncMethod implements ServerCallHandler<BufferedData, BufferedData> {
    private static final Logger logger = LogManager.getLogger(ClprStreamingSyncMethod.class);
    private static final Marker CLPR = MarkerManager.getMarker("CLPR");
    private static final Duration SUMMARY_PERIOD = Duration.ofMinutes(1);

    /** How long a worker or timer thread with nothing to do waits for work before it exits. */
    private static final Duration IDLE_THREAD_KEEP_ALIVE = Duration.ofMinutes(1);

    /** Worker threads shared by every inbound stream; they bound the CPU that inbound sync work can use at once. */
    @VisibleForTesting
    static final int WORKER_THREADS = 2;

    /** Source of the process-local call id that separates successive streams, shared with the session it opens. */
    private static final AtomicLong CALL_COUNTER = new AtomicLong();

    /** The listener for a call closed in {@link #startCall}; gRPC may still deliver its final callbacks. */
    private static final ServerCall.Listener<BufferedData> CLOSED_CALL = new ServerCall.Listener<>() {};

    private static final String METRIC_CATEGORY = "clpr";
    private static final double NANOS_PER_MILLI = 1_000_000.0;

    private final ClprSyncWorkflow workflow;
    private final ClprInboundSyncLimits limits;
    private final ConfigProvider configProvider;
    private final Executor workers;
    private final ScheduledExecutorService timers;

    /** Monotonic clock, in nanoseconds, that times how long a frame waits for a worker. */
    private final LongSupplier nanoClock;

    private final RateLimitedLogger abortLog = summaryLog();
    private final RateLimitedLogger expiryLog = summaryLog();
    private final RateLimitedLogger failureLog = summaryLog();

    /** Streams closed at each deadline, keyed by the deadline's close reason. */
    private final Map<ClprSyncCloseReason, Counter> deadlineCloses = new EnumMap<>(ClprSyncCloseReason.class);

    private final IntegerGauge framesWaiting;
    private final RunningAverageMetric frameWaitMs;

    /** Frames waiting for a worker, at most one per stream; guarded by this handler, as {@link #frameWaitMs} is. */
    private int framesWaitingCount;

    /**
     * Creates the handler with its own worker pool and timer, whose threads are daemons that exit when idle.
     *
     * @param workflow opens a session per admitted stream
     * @param limits admits streams and budgets their work
     * @param configProvider supplies the stream deadlines
     * @param metrics where the handler reports deadline closes and frames waiting for a worker
     */
    public ClprStreamingSyncMethod(
            @NonNull final ClprSyncWorkflow workflow,
            @NonNull final ClprInboundSyncLimits limits,
            @NonNull final ConfigProvider configProvider,
            @NonNull final Metrics metrics) {
        this(
                workflow,
                limits,
                configProvider,
                metrics,
                newWorkerPool(),
                newTimer(IDLE_THREAD_KEEP_ALIVE),
                System::nanoTime);
    }

    @VisibleForTesting
    ClprStreamingSyncMethod(
            @NonNull final ClprSyncWorkflow workflow,
            @NonNull final ClprInboundSyncLimits limits,
            @NonNull final ConfigProvider configProvider,
            @NonNull final Metrics metrics,
            @NonNull final Executor workers,
            @NonNull final ScheduledExecutorService timers,
            @NonNull final LongSupplier nanoClock) {
        this.workflow = requireNonNull(workflow);
        this.limits = requireNonNull(limits);
        this.configProvider = requireNonNull(configProvider);
        this.workers = requireNonNull(workers);
        this.timers = requireNonNull(timers);
        this.nanoClock = requireNonNull(nanoClock);
        requireNonNull(metrics);
        deadlineCloses.put(
                ClprSyncCloseReason.FIRST_FRAME_DEADLINE,
                counter(
                        metrics,
                        "inboundSyncFirstFrameDeadlineCloses",
                        "Inbound CLPR sync streams closed because the caller sent no first frame in time"));
        deadlineCloses.put(
                ClprSyncCloseReason.IDLE_DEADLINE,
                counter(
                        metrics,
                        "inboundSyncIdleDeadlineCloses",
                        "Inbound CLPR sync streams closed because the caller stayed idle too long"));
        deadlineCloses.put(
                ClprSyncCloseReason.LIFETIME_DEADLINE,
                counter(
                        metrics,
                        "inboundSyncLifetimeDeadlineCloses",
                        "Inbound CLPR sync streams closed because they stayed open too long"));
        framesWaiting = metrics.getOrCreate(new IntegerGauge.Config(METRIC_CATEGORY, "inboundSyncFramesWaiting")
                .withDescription("Inbound CLPR sync streams with a frame waiting for a worker"));
        frameWaitMs = metrics.getOrCreate(new RunningAverageMetric.Config(METRIC_CATEGORY, "inboundSyncFrameWaitMsAvg")
                .withDescription("Average milliseconds an inbound CLPR sync frame waited for a worker")
                .withUnit("ms")
                .withFormat("%,13.3f"));
    }

    @Override
    public ServerCall.Listener<BufferedData> startCall(
            @NonNull final ServerCall<BufferedData, BufferedData> call, @NonNull final Metadata headers) {
        // Runs on a Netty event loop: no state read and no session before the stream is admitted.
        final var sourceAddress =
                ClprInboundSyncLimits.sourceAddressOf(call.getAttributes().get(Grpc.TRANSPORT_ATTR_REMOTE_ADDR));
        final ClprInboundSyncLimits.Permit permit;
        switch (limits.tryAdmit(sourceAddress)) {
            case Admitted admitted -> permit = admitted.permit();
            case Refused refused -> {
                final ClprSyncCloseReason reason = refused.reason();
                call.close(reason.status(), reason.trailers());
                return CLOSED_CALL;
            }
        }
        final String correlationId = "clpr-sync[" + CALL_COUNTER.incrementAndGet() + "]";
        final ClprStreamingSyncSession session;
        try {
            session = workflow.openStreamingSync(correlationId, permit);
        } catch (final RuntimeException | Error e) {
            // An expected refusal, such as UNAVAILABLE while CLPR is disabled, carries its own status; anything else
            // is this node's fault and is logged here, since the caller learns only its status.
            if (!(e instanceof StatusRuntimeException)) {
                failureLog.error(CLPR, "{} could not open a CLPR streaming sync session", correlationId, e);
            }
            permit.close();
            call.close(Status.fromThrowable(e), trailersOf(e));
            if (e instanceof Error error) {
                throw error;
            }
            return CLOSED_CALL;
        }
        final var config = configProvider.getConfiguration().getConfigData(ClprConfig.class);
        final var stream = new InboundStream(
                correlationId,
                call,
                session,
                permit,
                config.inboundSyncFirstFrameTimeout(),
                config.inboundSyncIdleTimeout());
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
     * The worker pool behind every stream's lane: {@link #WORKER_THREADS} threads shared by all admitted streams, so a
     * slow frame on one stream holds one worker while other streams use the rest, and one stream's frames still run in
     * order. Its queue needs no bound of its own: a sequential lane hands the pool at most one task at a time, and a
     * stream holds its slot until its lane is empty, so admission bounds the lanes with work.
     */
    @NonNull
    private static Executor newWorkerPool() {
        final var pool = new ThreadPoolExecutor(
                WORKER_THREADS,
                WORKER_THREADS,
                IDLE_THREAD_KEEP_ALIVE.toNanos(),
                TimeUnit.NANOSECONDS,
                new LinkedBlockingQueue<>(),
                Thread.ofPlatform().name("clpr-inbound-sync-", 0).daemon(true).factory());
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    /**
     * The timer behind every stream's deadlines. Like the worker pool, it keeps no thread once no deadline has been
     * pending for {@code keepAlive}, so a handler whose server has stopped, as after a reconnect, holds no thread.
     */
    @VisibleForTesting
    @NonNull
    static ScheduledThreadPoolExecutor newTimer(@NonNull final Duration keepAlive) {
        final var timer = new ScheduledThreadPoolExecutor(
                1,
                Thread.ofPlatform()
                        .name("clpr-inbound-sync-timer-", 0)
                        .daemon(true)
                        .factory());
        // Every answered frame cancels an idle deadline, which must not linger in the queue until it would have fired.
        timer.setRemoveOnCancelPolicy(true);
        // A pending deadline keeps the thread, and the first deadline after an idle spell starts a new one.
        timer.setKeepAliveTime(keepAlive.toNanos(), TimeUnit.NANOSECONDS);
        timer.allowCoreThreadTimeOut(true);
        return timer;
    }

    @NonNull
    private static RateLimitedLogger summaryLog() {
        return new RateLimitedLogger(logger, Time.getCurrent(), SUMMARY_PERIOD);
    }

    @NonNull
    private static Counter counter(
            @NonNull final Metrics metrics, @NonNull final String name, @NonNull final String description) {
        return metrics.getOrCreate(new Counter.Config(METRIC_CATEGORY, name).withDescription(description));
    }

    /** Counts a frame that now waits for a worker. */
    private synchronized void frameWaiting() {
        framesWaiting.set(++framesWaitingCount);
    }

    /** Counts a frame that a worker took after it waited {@code waitNanos}, and averages its wait. */
    private synchronized void frameTaken(final long waitNanos) {
        framesWaiting.set(--framesWaitingCount);
        frameWaitMs.update(waitNanos / NANOS_PER_MILLI);
    }

    /** Counts a frame dropped unread while it waited for a worker. */
    private synchronized void frameDropped() {
        framesWaiting.set(--framesWaitingCount);
    }

    /**
     * One admitted stream. Its gRPC callbacks run on a Netty event loop, its deadlines on the timer thread, and its
     * session work on its lane. They share the fields below under this stream's monitor, which none of them holds for
     * long: the session works without it, and the call, which is not thread-safe, is only used with it held.
     */
    private final class InboundStream extends ServerCall.Listener<BufferedData> {
        /** Log prefix tying every line of this exchange together: the call id, shared with the session it drives. */
        private final String tag;

        private final ServerCall<BufferedData, BufferedData> call;
        private final ClprStreamingSyncSession session;
        private final ClprInboundSyncLimits.Permit permit;
        private final Duration firstFrameTimeout;
        private final Duration idleTimeout;
        private final Executor lane = MoreExecutors.newSequentialExecutor(workers);

        /** The caller's frame waiting for the lane. Flow control lets at most one arrive before it is answered. */
        @Nullable
        private Bytes pendingFrame;

        /** When {@link #pendingFrame} arrived, by the handler's monotonic clock. */
        private long pendingSince;

        /** Tasks queued on the lane that have not started yet; the stream holds its slot until they have run. */
        private int queuedTasks;

        /** Whether the session is handling a frame, without the monitor; the stream holds its slot until it returns. */
        private boolean working;

        /** Whether this side closed the call, or the call ended; nothing more is done once set. */
        private boolean closed;

        /** Closes the stream once it has been open too long. */
        @Nullable
        private ScheduledFuture<?> lifetimeTimer;

        /**
         * Closes the stream if the caller stays idle: the first-frame deadline until the first frame arrives, then the
         * idle deadline; {@code null} from a frame's arrival until it has been answered.
         */
        @Nullable
        private ScheduledFuture<?> idleTimer;

        /** Identifies the current idle deadline, so a deadline that was replaced before it ran does nothing. */
        private long idleDeadline;

        /** The reason the current idle deadline closes the stream with. */
        private ClprSyncCloseReason idleReason = ClprSyncCloseReason.FIRST_FRAME_DEADLINE;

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
                @NonNull final Duration firstFrameTimeout,
                @NonNull final Duration idleTimeout) {
            this.tag = correlationId;
            this.call = call;
            this.session = session;
            this.permit = permit;
            this.firstFrameTimeout = firstFrameTimeout;
            this.idleTimeout = idleTimeout;
        }

        /**
         * Starts the lifetime and first-frame deadlines and asks for the caller's first frame. A stream that cannot
         * start is closed with {@code UNAVAILABLE}, which gives its slot back; an {@link Error} is then rethrown.
         */
        synchronized void start(@NonNull final Duration lifetime) {
            try {
                lifetimeTimer = timers.schedule(this::expireLifetime, lifetime.toNanos(), TimeUnit.NANOSECONDS);
                idleTimer = scheduleIdleDeadline(firstFrameTimeout, ClprSyncCloseReason.FIRST_FRAME_DEADLINE);
                call.request(1);
            } catch (final RuntimeException | Error e) {
                failureLog.error(CLPR, "{} could not start an inbound CLPR sync stream", tag, e);
                close(Status.UNAVAILABLE.withDescription("CLPR inbound sync is unavailable"), new Metadata());
                if (e instanceof Error error) {
                    throw error;
                }
            }
        }

        @Override
        public void onMessage(@NonNull final BufferedData frame) {
            // Event loop: copy the frame and queue it, nothing else.
            final var bytes = frame.getBytes(0, frame.length());
            synchronized (this) {
                if (closed) {
                    return;
                }
                if (pendingFrame != null || working) {
                    // Each frame is requested only after the previous one is answered, so the transport cannot deliver
                    // another before then; never hold more than one.
                    failureLog.error(CLPR, "{} received a CLPR sync frame before answering the previous one", tag);
                    close(
                            Status.INTERNAL.withDescription(
                                    "CLPR sync frame arrived before the previous one was answered"),
                            new Metadata());
                    return;
                }
                pendingFrame = bytes;
                pendingSince = nanoClock.getAsLong();
                frameWaiting();
                queuedTasks++;
                // The frame arrived in time, even if it now waits for a worker.
                cancelIdleDeadline();
            }
            enqueue(this::handleFrame);
        }

        @Override
        public void onHalfClose() {
            synchronized (this) {
                if (closed) {
                    return;
                }
                if (pendingFrame == null && !working) {
                    // Nothing is left to answer, so close now rather than wait for a worker.
                    halfClosed();
                    return;
                }
                // Close once the frame in hand is answered.
                queuedTasks++;
            }
            enqueue(this::halfClosedAfterFrame);
        }

        @Override
        public synchronized void onReady() {
            // Asking for the next frame takes no worker.
            if (!closed && awaitingReadiness && call.isReady()) {
                awaitingReadiness = false;
                call.request(1);
            }
        }

        @Override
        public synchronized void onCancel() {
            if (closed) {
                return;
            }
            // The peer aborted or canceled. A frame not yet handled is dropped; one being handled finishes first, and
            // the slot goes back once it has.
            end();
            abortLog.info(
                    CLPR, "{} stream aborted by peer after {} read(s) and {} write(s)", tag, readsCount, writesCount);
            releaseIfDone();
        }

        @Override
        public synchronized void onComplete() {
            end();
            releaseIfDone();
        }

        /** Queues {@code task} on the lane; the caller has already counted it in {@link #queuedTasks}. */
        private void enqueue(@NonNull final Runnable task) {
            try {
                lane.execute(task);
            } catch (final RejectedExecutionException e) {
                // The pool's queue is unbounded, so only a shut-down pool rejects work.
                failureLog.error(CLPR, "{} could not schedule CLPR streaming sync work", tag, e);
                synchronized (this) {
                    queuedTasks--;
                    close(Status.UNAVAILABLE.withDescription("CLPR inbound sync is unavailable"), new Metadata());
                    releaseIfDone();
                }
            }
        }

        /** Lane: hands the caller's frame to the session, without the monitor, and answers it. */
        private void handleFrame() {
            final Bytes frame;
            final int readSeq;
            synchronized (this) {
                queuedTasks--;
                if (closed || pendingFrame == null) {
                    // The stream ended before this frame was handled, and the frame was dropped with it.
                    releaseIfDone();
                    return;
                }
                frame = pendingFrame;
                pendingFrame = null;
                frameTaken(nanoClock.getAsLong() - pendingSince);
                working = true;
                cancelIdleDeadline();
                readSeq = ++readsCount;
            }
            logger.debug("{} readNumber={} new streaming message received", tag, readSeq);
            BufferedData reply = null;
            boolean complete = false;
            Throwable failure = null;
            try {
                final var response = session.onMessage(frame);
                complete = session.isComplete();
                if (response != null) {
                    reply = toBuffer(response);
                }
            } catch (final Throwable t) {
                // Whatever the session throws, the call is closed and the slot goes back below.
                failure = t;
            }
            synchronized (this) {
                working = false;
                try {
                    if (closed) {
                        // The stream ended while the session worked, so its answer is dropped.
                        releaseIfDone();
                    } else if (failure != null) {
                        fail(failure);
                    } else {
                        answer(reply, complete, readSeq);
                    }
                } catch (final Error e) {
                    // Such as from the transport while sending the answer; gRPC closes a call whose send fails so.
                    failureLog.error(CLPR, "{} unexpected error while answering a CLPR streaming sync message", tag, e);
                    failure = e;
                }
                if (failure instanceof Error) {
                    // Rethrowing the Error stops this stream's lane, which then runs nothing more for it, not even a
                    // half-close queued behind this frame, so the stream ends and its slot goes back now.
                    end();
                    permit.close();
                }
            }
            if (failure instanceof Error error) {
                throw error;
            }
        }

        /** Sends the session's reply, if any, then closes the call if the exchange is complete or awaits the caller. */
        private void answer(@Nullable final BufferedData reply, final boolean complete, final int readSeq) {
            try {
                if (reply != null) {
                    send(reply, readSeq);
                } else {
                    logger.debug("{} readNumber={} no response to send", tag, readSeq);
                }
                // Close only once BOTH sides have gone terminal. Closing as soon as this side runs out would drop
                // whatever the peer was still about to write.
                if (complete) {
                    close(Status.OK, new Metadata());
                } else {
                    awaitCaller();
                }
            } catch (final RuntimeException e) {
                fail(e);
            }
        }

        /** Closes the call after {@code failure}, logging any failure that no status explains. */
        private void fail(@NonNull final Throwable failure) {
            if (!(failure instanceof StatusRuntimeException)) {
                failureLog.error(
                        CLPR, "{} unexpected exception while handling a CLPR streaming sync message", tag, failure);
            }
            close(Status.fromThrowable(failure), trailersOf(failure));
        }

        private void send(@NonNull final BufferedData reply, final int readSeq) {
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
            call.sendMessage(reply);
        }

        /** Waits for the caller: starts the idle deadline and asks for its next frame once the transport has room. */
        private void awaitCaller() {
            idleTimer = scheduleIdleDeadline(idleTimeout, ClprSyncCloseReason.IDLE_DEADLINE);
            if (call.isReady()) {
                call.request(1);
            } else {
                awaitingReadiness = true;
            }
        }

        /** Lane: closes the call once the frame the caller sent before half-closing has been answered. */
        private synchronized void halfClosedAfterFrame() {
            queuedTasks--;
            if (closed) {
                releaseIfDone();
                return;
            }
            halfClosed();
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

        /** Timer: closes the stream at the end of its lifetime. */
        private synchronized void expireLifetime() {
            expire(ClprSyncCloseReason.LIFETIME_DEADLINE);
        }

        /** Timer: closes the stream if the caller is still idle at {@code deadline}. */
        private synchronized void expireIdle(final long deadline) {
            // The caller is not idle if a later deadline replaced this one, or if its frame arrived in time and is
            // waiting for a worker or being handled.
            if (deadline == idleDeadline && idleTimer != null && pendingFrame == null && !working) {
                expire(idleReason);
            }
        }

        private void expire(@NonNull final ClprSyncCloseReason reason) {
            if (closed) {
                return;
            }
            requireNonNull(deadlineCloses.get(reason)).increment();
            expiryLog.info(
                    CLPR,
                    "{} closing an inbound CLPR sync stream ({}) after {} read(s) and {} write(s)",
                    tag,
                    reason.wireName(),
                    readsCount,
                    writesCount);
            close(reason.status(), reason.trailers());
        }

        private void close(@NonNull final Status status, @NonNull final Metadata trailers) {
            if (closed) {
                return;
            }
            end();
            // The stream does no more work, so its slot can go back now rather than when the transport finishes,
            // unless a frame is still being handled.
            releaseIfDone();
            logger.debug(
                    "{} closing with {} after {} read(s) and {} write(s)",
                    tag,
                    status.getCode(),
                    readsCount,
                    writesCount);
            call.close(status, trailers);
        }

        /** Marks the stream ended: drops a frame not yet handled and stops both deadlines. */
        private void end() {
            closed = true;
            if (pendingFrame != null) {
                pendingFrame = null;
                frameDropped();
            }
            cancelIdleDeadline();
            if (lifetimeTimer != null) {
                lifetimeTimer.cancel(false);
                lifetimeTimer = null;
            }
        }

        /** Returns the slot once the stream has ended and none of its work is running or queued. Idempotent. */
        private void releaseIfDone() {
            if (closed && !working && queuedTasks == 0) {
                permit.close();
            }
        }

        @NonNull
        private ScheduledFuture<?> scheduleIdleDeadline(
                @NonNull final Duration timeout, @NonNull final ClprSyncCloseReason reason) {
            final long deadline = ++idleDeadline;
            idleReason = reason;
            return timers.schedule(() -> expireIdle(deadline), timeout.toNanos(), TimeUnit.NANOSECONDS);
        }

        private void cancelIdleDeadline() {
            if (idleTimer != null) {
                idleTimer.cancel(false);
                idleTimer = null;
            }
        }
    }
}
