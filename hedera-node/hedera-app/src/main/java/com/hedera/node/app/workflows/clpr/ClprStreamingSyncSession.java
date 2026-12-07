// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows.clpr;

import static com.hedera.node.app.service.clpr.ClprEndpointServiceDefinition.parseSyncPayload;
import static java.util.Objects.requireNonNull;

import com.google.common.annotations.VisibleForTesting;
import com.hedera.hapi.node.state.clpr.ClprBundleRequest;
import com.hedera.hapi.node.state.clpr.ClprBundleResponse;
import com.hedera.hapi.node.state.clpr.ClprChannel;
import com.hedera.hapi.node.state.clpr.ClprChannelStatus;
import com.hedera.hapi.node.state.clpr.ClprStreamingSyncPayload;
import com.hedera.hapi.node.state.clpr.ClprSyncPayload;
import com.hedera.node.app.service.clpr.ClprService;
import com.hedera.node.app.service.clpr.ReadableChannelStore;
import com.hedera.node.app.service.clpr.impl.ClprStateProofManager;
import com.hedera.node.app.service.clpr.impl.ReadableEndpointManifestStoreImpl;
import com.hedera.node.app.store.ReadableStoreFactoryImpl;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.base.time.Time;
import com.swirlds.common.utility.AutoCloseableWrapper;
import com.swirlds.state.State;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.time.Duration;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.Marker;
import org.apache.logging.log4j.MarkerManager;
import org.hiero.base.concurrent.throttle.RateLimitedLogger;

/**
 * Controls the server-side of one sync cycle between two CLPR endpoints.
 * Each sync request to a server creates exactly one session instance.
 * A channel may have multiple periodic sync requests, leading to multiple sessions.
 *
 * <h2>State machine</h2>
 *
 * <p>{@link SessionState} is where the exchange rests <em>between</em> inbound messages; the arrows below are the
 * transitions, taken within a single {@link #onMessage} call. {@link #processBundleRequest} and
 * {@link #processBundle} decide which arrow is followed; the labels name what gets written back.
 *
 * <p>Mermaid source — paste into any renderer for the drawn version:
 *
 * <pre>
 * stateDiagram-v2
 *     [*] --> AWAITING_INITIAL_BUNDLE_REQUEST
 *
 *     AWAITING_INITIAL_BUNDLE_REQUEST --> WAITING_PEER : replyWithRequestAndBundle
 *     AWAITING_INITIAL_BUNDLE_REQUEST --> CLOSED : peer terminal / inbound limit
 *
 *     WAITING_PEER --> WAITING_PEER : replyWithBundle
 *     WAITING_PEER --> CLOSED : peer terminal / inbound limit
 *
 *     CLOSED --> [*]
 * </pre>
 *
 * <p><b>Terminal message.</b> A message carrying neither a {@code bundle_request} nor a {@code bundle_response} is
 * that side's terminal message — the peer telling us it has nothing progress-bearing left this cycle. The guard is on
 * <em>both</em> fields, not on {@code bundle_request} alone: a peer may legitimately open with a bundle and no request
 * ("nothing to ask for, but here is my data"), and treating that as terminal would swallow its bundle without ever
 * returning the acknowledgement that lets its {@code acked_message_id} advance.
 *
 * <p><b>Every non-terminal message gets a reply.</b> A peer that just wrote a bundle is blocked reading for our
 * answer, so {@code WAITING_PEER} state always writes back — even when it has nothing left to say, in which case the
 * reply is this side's own terminal message and is what lets the peer stop. Returning to {@code WAITING_PEER} silently
 * would leave both sides blocked in {@code read()} until the deadline expires.
 *
 * <p><b>The loop carries as many bundles as this side has.</b> {@code WAITING_PEER} asks its
 * {@link ClprBundleProducer} on every turn, and each bundle continues where the previous one stopped, so the
 * machine needs no changes to drain a backlog across one stream. What it will actually send today is pinned to
 * {@link ClprBundleProducer#MAX_BUNDLE_EXCHANGES} = 1 by a receiver-side limitation, not by anything structural
 * here. It is possible to fine-tune this for performance reasons, in case we want to send more bundles in one cycle.
 *
 * <p><b>Limits.</b> A stream may carry only what the protocol needs: {@link #MAX_INBOUND_MESSAGES} messages, of which
 * {@link #MAX_INBOUND_BUNDLES} may carry a bundle. Both are counted before a message is acted on, so the message that
 * exceeds a limit closes the session without its bundle being verified or submitted. A session opened for an admitted
 * network stream also charges each bundle it builds to the stream's {@link ClprInboundSyncLimits.Permit}, and the
 * submitter charges each verification of the peer's bundles to it.
 *
 * <p>Not thread-safe. The transport runs one callback of a stream at a time, so the state below needs no
 * synchronization.
 */
public class ClprStreamingSyncSession {
    private static final Logger logger = LogManager.getLogger(ClprStreamingSyncSession.class);
    private static final Marker CLPR = MarkerManager.getMarker("CLPR");
    private static final Duration SUMMARY_PERIOD = Duration.ofMinutes(1);

    // Warnings a peer can cause, at most one a minute each across all sessions; per-stream detail is at DEBUG.
    private static final RateLimitedLogger LIMIT_LOG = summaryLog();
    private static final RateLimitedLogger OVER_CLAIM_LOG = summaryLog();
    private static final RateLimitedLogger PARSE_LOG = summaryLog();
    private static final RateLimitedLogger SUBMIT_FAILURE_LOG = summaryLog();

    /**
     * Most bundles a peer may deliver on one stream: one with its opening message, plus one per bundle exchange.
     */
    static final int MAX_INBOUND_BUNDLES = ClprBundleProducer.MAX_BUNDLE_EXCHANGES + 1;

    /**
     * Most messages a peer may send on one stream: its opening message, one per bundle exchange, and its terminal
     * message.
     *
     * <p>Both sides answer every non-terminal message, so without a cap the peer would choose how long this side stays
     * engaged, and how much work each stream costs. A conforming peer never reaches either limit.
     */
    static final int MAX_INBOUND_MESSAGES = ClprBundleProducer.MAX_BUNDLE_EXCHANGES + 2;

    /** States of the session state machine. */
    enum SessionState {
        /** Nothing received yet. The peer's opening message is where its one-shot {@code bundle_request} arrives. */
        AWAITING_INITIAL_BUNDLE_REQUEST,
        /** Our request is on the wire; whatever the peer sends next is a bundle or its terminal message. */
        WAITING_PEER,
        /** The peer went terminal, so neither side has anything further to write. */
        CLOSED
    }

    private final Supplier<AutoCloseableWrapper<State>> stateAccessor;
    private final ClprBundleSubmitter bundleSubmitter;
    private final ClprStateProofManager stateProofManager;

    /**
     * The peer's last-reported view of <em>our</em> endpoint-manifest version, by channel id — the node-local signal
     * recorded from the peer's bundles ({@code ClprChannelManager.peerObservedManifestVersion}).
     */
    private final ToLongFunction<Bytes> peerObservedManifestVersion;

    /** The admitted network stream's budget for builds and verification; {@code null} for in-process sessions. */
    @Nullable
    private final ClprInboundSyncLimits.Permit permit;

    private SessionState sessionState = SessionState.AWAITING_INITIAL_BUNDLE_REQUEST;

    /** The Channel this stream is scoped to, fixed by the first message. */
    @Nullable
    private Bytes channelId;

    /** The peer's one-shot request, taken from its opening message. Null when it never sent one. */
    @Nullable
    private ClprBundleRequest peerRequest;

    /**
     * Yields this side's bundles for the cycle; created once the peer's opening message fixes its request.
     */
    @Nullable
    private ClprBundleProducer producer;

    /** Inbound messages received so far, against {@link #MAX_INBOUND_MESSAGES}. */
    private int inboundMessageCount;

    /** Inbound messages carrying a bundle so far, against {@link #MAX_INBOUND_BUNDLES}. */
    private int inboundBundleCount;

    /**
     * Log prefix tying every line of this session back to the transport-level call that owns it; empty when no
     * correlation id was supplied.
     */
    private final String tag;

    ClprStreamingSyncSession(
            @NonNull final Supplier<AutoCloseableWrapper<State>> stateAccessor,
            @NonNull final ClprBundleSubmitter bundleSubmitter,
            @NonNull final ClprStateProofManager stateProofManager,
            @NonNull final ToLongFunction<Bytes> peerObservedManifestVersion) {
        this(stateAccessor, bundleSubmitter, stateProofManager, peerObservedManifestVersion, null);
    }

    ClprStreamingSyncSession(
            @NonNull final Supplier<AutoCloseableWrapper<State>> stateAccessor,
            @NonNull final ClprBundleSubmitter bundleSubmitter,
            @NonNull final ClprStateProofManager stateProofManager,
            @NonNull final ToLongFunction<Bytes> peerObservedManifestVersion,
            @Nullable final String correlationId) {
        this(stateAccessor, bundleSubmitter, stateProofManager, peerObservedManifestVersion, correlationId, null);
    }

    /**
     * @param stateAccessor supplies the latest immutable state each reply is drawn from
     * @param bundleSubmitter verifies and submits the peer's bundles
     * @param stateProofManager builds this side's bundles
     * @param peerObservedManifestVersion the peer's last proven view of this ledger's endpoint-manifest version
     * @param correlationId the owning call's id, for logs; or {@code null}
     * @param permit the admitted network stream's budget, or {@code null} for an in-process session, which is not
     *     charged
     */
    ClprStreamingSyncSession(
            @NonNull final Supplier<AutoCloseableWrapper<State>> stateAccessor,
            @NonNull final ClprBundleSubmitter bundleSubmitter,
            @NonNull final ClprStateProofManager stateProofManager,
            @NonNull final ToLongFunction<Bytes> peerObservedManifestVersion,
            @Nullable final String correlationId,
            @Nullable final ClprInboundSyncLimits.Permit permit) {
        this.stateAccessor = requireNonNull(stateAccessor);
        this.bundleSubmitter = requireNonNull(bundleSubmitter);
        this.stateProofManager = requireNonNull(stateProofManager);
        this.peerObservedManifestVersion = requireNonNull(peerObservedManifestVersion);
        this.tag = correlationId == null ? "" : correlationId + " ";
        this.permit = permit;
    }

    /**
     * Handles one inbound message and returns the reply to write back, or {@code null} when the exchange is over and
     * there is nothing left to say.
     *
     * @param requestBytes the raw protobuf bytes of the inbound {@code ClprStreamingSyncPayload}
     * @return the reply to send, or {@code null} to send nothing
     * @throws StatusRuntimeException if the message is malformed, or the Channel is unknown or ineligible for
     *     sync. Whether CLPR is enabled at all is settled once when the session is opened, not per message.
     */
    @Nullable
    public ClprStreamingSyncPayload onMessage(@NonNull final Bytes requestBytes) {
        requireNonNull(requestBytes);
        if (sessionState == SessionState.CLOSED) {
            // Nothing a peer sends after the exchange is over is acted on.
            logger.debug("{} session closed", tag);
            return null;
        }
        // Limits are checked before a message is parsed or its bundle submitted, so exceeding one costs nothing.
        if (++inboundMessageCount > MAX_INBOUND_MESSAGES) {
            return closeAtLimit("message", MAX_INBOUND_MESSAGES);
        }

        logger.debug("{} new streaming message received with message len={}", this.tag, requestBytes.length());
        final ClprStreamingSyncPayload message = parseAndValidate(requestBytes);
        if (carriesBundle(message) && ++inboundBundleCount > MAX_INBOUND_BUNDLES) {
            return closeAtLimit("bundle", MAX_INBOUND_BUNDLES);
        }

        // The submitter validates the bundle locally before gossiping a fee-bearing transaction.
        submitInboundBundle(message);

        return switch (sessionState) {
            case AWAITING_INITIAL_BUNDLE_REQUEST -> processBundleRequest(message);
            case WAITING_PEER -> processBundle(message);
            case CLOSED -> null;
        };
    }

    /** Ends the exchange because the peer sent more than the protocol allows; the transport then closes the stream. */
    @Nullable
    private ClprStreamingSyncPayload closeAtLimit(@NonNull final String what, final int limit) {
        logger.debug(
                "{}[CLPR-STREAM-INBOUND] inbound {} limit reached channel={} limit={}; closing the stream ({} -> CLOSED)",
                tag,
                what,
                channelId,
                limit,
                sessionState);
        LIMIT_LOG.warn(CLPR, "Closed inbound CLPR sync streams that exceeded the inbound {} limit of {}", what, limit);
        sessionState = SessionState.CLOSED;
        return null;
    }

    /**
     * Where the next bundle in this cycle would start; exposed so tests can assert it advances past each bundle.
     */
    @VisibleForTesting
    long nextRangeStart() {
        return producer == null ? -1 : producer.nextStartingMessageId();
    }

    /** Whether the exchange is over, so the transport may close the stream. */
    public boolean isComplete() {
        return sessionState == SessionState.CLOSED;
    }

    /**
     * Transition out of {@link SessionState#AWAITING_INITIAL_BUNDLE_REQUEST}: captures the peer's one-shot request — the whole
     * reason this protocol is two-phase — and answers with our own request plus a bundle shaped by theirs.
     */
    @Nullable
    private ClprStreamingSyncPayload processBundleRequest(@NonNull final ClprStreamingSyncPayload message) {
        this.peerRequest = message.bundleRequest();
        if (isTerminal(message)) {
            // The peer opened with nothing to send and nothing to ask for. There is no cycle to run.
            logTransition(SessionState.AWAITING_INITIAL_BUNDLE_REQUEST, SessionState.CLOSED, "peer terminal");
            sessionState = SessionState.CLOSED;
            return null;
        }
        logTransition(
                SessionState.AWAITING_INITIAL_BUNDLE_REQUEST, SessionState.WAITING_PEER, "replyWithRequestAndBundle");
        sessionState = SessionState.WAITING_PEER;
        return replyWithRequestAndBundle();
    }

    /**
     * Transition out of {@link SessionState#WAITING_PEER}: the peer either delivered a bundle (already submitted
     * above) or declared itself finished.
     */
    @Nullable
    private ClprStreamingSyncPayload processBundle(@NonNull final ClprStreamingSyncPayload message) {
        if (isTerminal(message)) {
            // The peer will not read another reply, so closing the stream says everything a terminal message would.
            logTransition(SessionState.WAITING_PEER, SessionState.CLOSED, "peer terminal");
            sessionState = SessionState.CLOSED;
            return null;
        }
        logTransition(SessionState.WAITING_PEER, SessionState.WAITING_PEER, "replyWithBundle");
        return replyWithBundle();
    }

    /** Logs one edge of the state machine described in the class-level Mermaid diagram. */
    private void logTransition(
            @NonNull final SessionState from, @NonNull final SessionState to, @NonNull final String reason) {
        logger.debug("{}[CLPR-STREAM-STATE] channel={} {} -> {} ({})", tag, channelId, from, to, reason);
    }

    /** This side's opening reply: its one-shot request, plus its bundle for the cycle when one can be built. */
    @NonNull
    private ClprStreamingSyncPayload replyWithRequestAndBundle() {
        return reply(true);
    }

    /**
     * A reply once this side's request is spent: the next progress-bearing bundle if there is one, otherwise this
     * side's terminal message (both fields absent), which is what tells the peer it can stop.
     */
    @NonNull
    private ClprStreamingSyncPayload replyWithBundle() {
        return reply(false);
    }

    /**
     * Shared body of the two reply transitions. The Channel is read once per reply, so the request fields and the
     * bundle are drawn from the same immutable state.
     */
    @NonNull
    private ClprStreamingSyncPayload reply(final boolean includeOwnRequest) {
        final var channelId = requireNonNull(this.channelId);
        final var builder = ClprStreamingSyncPayload.newBuilder().channelId(channelId);
        // replies with an empty bundle if there is nothing to offer or max bundle limit reached.
        if (!includeOwnRequest && producer != null && !producer.hasBundleToOffer()) {
            return builder.build();
        }

        try (final var wrappedState = stateAccessor.get()) {
            final var localState = wrappedState.get();
            final var channel = getEligibleChannel(localState, channelId);
            if (includeOwnRequest) {
                builder.bundleRequest(ClprBundleRequest.newBuilder()
                        .currentReceivedMessageId(channel.receivedMessageId())
                        .currentStatus(channel.status())
                        .currentTrustAnchorId(channel.trustAnchorId())
                        .currentEndpointManifestVersion(channel.endpointManifestVersion())
                        .build());
                this.producer = openProducer(channel);
            }
            final var producer = requireNonNull(this.producer);
            final var bundlePayload = producer.hasBundleToOffer() && mayBuildBundle(channelId)
                    ? producer.next(isPeerManifestStale(localState, channel))
                    : null;
            if (bundlePayload != null) {
                builder.bundleResponse(ClprBundleResponse.newBuilder()
                        .bundlePayload(bundlePayload)
                        .build());
            }
        }
        return builder.build();
    }

    /**
     * Whether this side may build a bundle now. A network stream's permit charges the build; when its budget is
     * exhausted, the reply goes without a bundle, as when there is nothing to offer, and a later reply may try again.
     */
    private boolean mayBuildBundle(@NonNull final Bytes channelId) {
        if (permit == null || permit.tryStartBundleBuild(channelId)) {
            return true;
        }
        logger.debug(
                "{}[CLPR-STREAM-INBOUND] bundle build budget exhausted; replying without a bundle channel={}",
                tag,
                channelId);
        return false;
    }

    /**
     * Opens this side's bundle producer for the cycle, logging the range decisions it reports.
     */
    @NonNull
    private ClprBundleProducer openProducer(@NonNull final ClprChannel channel) {
        final var producer = new ClprBundleProducer(stateProofManager, channel, peerRequest, true);
        if (producer.peerClosed()) {
            logger.debug("{}[CLPR-STREAM-INBOUND] peer reports CLOSED; skipping bundle channel={}", tag, channelId);
        } else if (producer.overClaimFallback()) {
            logger.debug(
                    "{}[CLPR-STREAM-INBOUND] peer received_message_id higher than local next_message_id channel={} "
                            + "requestedMessageId={} nextMsgId={}; falling back to ackedMessageId+1={}",
                    tag,
                    channelId,
                    requireNonNull(peerRequest).currentReceivedMessageId(),
                    channel.nextMessageId(),
                    producer.nextStartingMessageId());
            OVER_CLAIM_LOG.warn(
                    CLPR,
                    "Inbound CLPR sync peers requested messages beyond next_message_id (latest channel {}); "
                            + "falling back to ackedMessageId+1",
                    channelId);
        }
        return producer;
    }

    private static boolean isTerminal(@NonNull final ClprStreamingSyncPayload message) {
        return message.bundleRequest() == null && message.bundleResponse() == null;
    }

    private static boolean carriesBundle(@NonNull final ClprStreamingSyncPayload message) {
        final var bundleResponse = message.bundleResponse();
        return bundleResponse != null && bundleResponse.bundlePayload().length() > 0;
    }

    /**
     * Rejects the call unless the message is a well-formed payload for this stream's Channel, then returns the
     * parsed message. The internal channel id is also extracted from the first BundleRequest.
     */
    @NonNull
    private ClprStreamingSyncPayload parseAndValidate(@NonNull final Bytes requestBytes) {
        final ClprStreamingSyncPayload message;
        try {
            message = parseSyncPayload(requestBytes);
        } catch (final Exception e) {
            logger.debug("{}Failed to parse ClprStreamingSyncPayload", tag, e);
            PARSE_LOG.warn(CLPR, "Rejected inbound CLPR sync messages that failed to parse");
            // The parser's message stays in this node's log; the caller learns only that the payload is invalid
            throw new StatusRuntimeException(
                    Status.INVALID_ARGUMENT.withDescription("Invalid ClprStreamingSyncPayload"));
        }

        final var messageChannelId = message.channelId();
        if (messageChannelId.length() != 32) {
            throw new StatusRuntimeException(
                    Status.INVALID_ARGUMENT.withDescription("channel_id must be exactly 32 bytes"));
        }
        if (channelId == null) {
            channelId = messageChannelId;
        } else if (!channelId.equals(messageChannelId)) {
            throw new StatusRuntimeException(
                    Status.INVALID_ARGUMENT.withDescription("channel_id changed mid-stream: expected "
                            + channelId.toHex() + " but got " + messageChannelId.toHex()));
        }

        logger.debug(
                "{}[CLPR-STREAM-INBOUND] message received channel={} state={} hasRequest={} bundleBytes={}",
                tag,
                channelId,
                sessionState,
                message.bundleRequest() != null,
                message.bundleResponse() == null
                        ? 0
                        : message.bundleResponse().bundlePayload().length());
        return message;
    }

    /**
     * Submits an inbound bundle as a {@code ClprSubmitBundle} transaction for consensus processing.
     * This call is fire-and-forget. Failures are logged and swallowed: the peer's bundle reaching
     * consensus is independent of this stream making progress.
     */
    private void submitInboundBundle(@NonNull final ClprStreamingSyncPayload message) {
        if (!carriesBundle(message)) {
            return;
        }
        final Bytes channelId = requireNonNull(this.channelId);
        final var payload = ClprSyncPayload.newBuilder()
                .channelId(channelId)
                .bundlePayload(requireNonNull(message.bundleResponse()).bundlePayload())
                .build();
        try {
            // A network stream's verification is charged to its permit; an in-process session's is not.
            final var submitted = permit == null
                    ? bundleSubmitter.submitBundle(payload)
                    : bundleSubmitter.submitInboundBundle(payload, permit);
            // The submitter reports why a bundle was not submitted; a peer can cause that, so it is not a warning here.
            logger.debug(
                    "{}[CLPR-STREAM-INBOUND] inbound bundle submit attempted channel={} bundleBytes={} success={}",
                    tag,
                    this.channelId,
                    payload.bundlePayload().length(),
                    submitted);
        } catch (final RuntimeException e) {
            // Not reported to the peer: failing the call would also discard this side's own bundle and its ACK of
            // what the peer sent. The peer learns of the failure anyway — our current_received_message_id does not
            // advance, so its next cycle resends the same range.
            SUBMIT_FAILURE_LOG.error(
                    CLPR, "{}Failed to submit inbound bundle for channel {}", tag, channelId.toHex(), e);
        }
    }

    /**
     * Reads the Channel and rejects the stream if it is unknown or in a state that cannot sync — the same guard
     * the unary responder applies.
     */
    @NonNull
    private ClprChannel getEligibleChannel(@NonNull final State localState, @NonNull final Bytes channelId) {
        final var channelStore = new ReadableStoreFactoryImpl(localState).readableStore(ReadableChannelStore.class);
        final var channel = channelStore.getChannel(channelId);
        if (channel == null) {
            throw new StatusRuntimeException(Status.NOT_FOUND.withDescription("Channel not found: " + channelId));
        }
        if (channel.status() == ClprChannelStatus.CLOSED || channel.status() == ClprChannelStatus.PENDING) {
            throw new StatusRuntimeException(Status.FAILED_PRECONDITION.withDescription(
                    "Channel is not eligible for sync, status=" + channel.status()));
        }
        return channel;
    }

    private boolean isPeerManifestStale(State localState, ClprChannel channel) {
        final long localManifestVersion = new ReadableEndpointManifestStoreImpl(
                        localState.getReadableStates(ClprService.NAME))
                .get()
                .version();
        // The peer's view of OUR manifest: its request states it directly; without one, fall back to the version it
        // last reported in a bundle, as the unary responder does. channel.endpointManifestVersion() is the other axis
        // (our cached version of the PEER's manifest) and must not stand in for it.
        final long peerManifestVersion = peerRequest != null
                ? peerRequest.currentEndpointManifestVersion()
                : peerObservedManifestVersion.applyAsLong(channel.channelId());
        return peerManifestVersion < localManifestVersion;
    }

    @NonNull
    private static RateLimitedLogger summaryLog() {
        return new RateLimitedLogger(logger, Time.getCurrent(), SUMMARY_PERIOD);
    }
}
