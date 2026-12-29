// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows.clpr;

import static java.util.Objects.requireNonNull;

import com.google.common.annotations.VisibleForTesting;
import com.hedera.hapi.node.state.clpr.ClprBundleRequest;
import com.hedera.hapi.node.state.clpr.ClprBundleResponse;
import com.hedera.hapi.node.state.clpr.ClprChannel;
import com.hedera.hapi.node.state.clpr.ClprChannelStatus;
import com.hedera.hapi.node.state.clpr.ClprEndpoint;
import com.hedera.hapi.node.state.clpr.ClprStreamingSyncPayload;
import com.hedera.hapi.node.state.clpr.ClprSyncPayload;
import com.hedera.node.app.service.clpr.impl.ClprStateProofManager;
import com.hedera.node.app.workflows.clpr.ClprEndpointClient.ClprSyncException;
import com.hedera.node.app.workflows.clpr.ClprEndpointClientImpl.ClientException;
import com.hedera.node.config.ConfigProvider;
import com.hedera.node.config.data.ClprConfig;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.base.time.Time;
import com.swirlds.metrics.api.Counter;
import com.swirlds.metrics.api.Metrics;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import io.grpc.Deadline;
import io.grpc.Status;
import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import javax.inject.Inject;
import javax.inject.Singleton;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.Marker;
import org.apache.logging.log4j.MarkerManager;
import org.hiero.base.concurrent.throttle.RateLimitedLogger;

/**
 * Client side of the streaming sync protocol: one streaming {@code sync} call per call to {@link #synchronize}.
 *
 * <p>Example of an exchange:
 *
 * <ol>
 *   <li>Write our one-shot {@link ClprBundleRequest} and no bundle — ours can only be shaped once the peer's request
 *       is known.
 *   <li>Read the peer's request plus its bundle and submit that bundle.
 *   <li>While the producer yields a bundle shaped by the peer's request, write it, read the peer's reply, and submit to consensus any
 *       bundle the reply carries.
 *   <li>Once this side has nothing left, half-close and read until the peer closes the stream.
 * </ol>
 *
 * <p><b>The stream ends as soon as this side (the client) has no more bundles to send.</b> The peer's session (server)
 * closes the stream as soon as we half-close, even if it still had bundles queued; they wait for the next cycle.
 *
 * <p><b>Channel-only bundles are sent during shutdown.</b> CLOSING and DRAINED channels allow a proof even
 * when the outbound queue is empty and the peer's manifest is current, so the peer learns the proven closing status.
 * Other eligible channels suppress pure-ACK bundles from this side: our acknowledgement of the peer's messages
 * reaches it whenever it opens its own cycle against us, where our session replies with a pure-ACK. Sending one here
 * as well would add a fee-bearing submission on the peer each cycle that is usually rejected as no-progress.
 *
 * <p><b>Failures.</b> A sync that fails counts against the peer's circuit breaker and reputation, except when the
 * peer does not have the channel yet ({@code NOT_FOUND}) or closed the stream for a {@link ClprSyncCloseReason}: it
 * was busy, or this node kept it waiting past one of its deadlines. Those syncs are retried on a later tick as usual.
 * The peer names a close reason and this node cannot check it, so once a peer has closed more than
 * {@code clpr.syncMaxDeferralsWithoutSuccess} syncs this way since its last successful one, each further one counts as
 * a failure. A deadline this node reaches on its own still counts, since it also covers DNS lookup and connection
 * setup.
 *
 * <p><b>TLS.</b> A peer whose manifest endpoint carries a TLS certificate is dialed over TLS, and the connection is
 * accepted only if the peer presents exactly that certificate. The manifest is proven, so this authenticates the peer.
 *
 * <p><b>Metrics.</b> Every sync is counted in the {@code clpr} category by how it ended,
 * {@code outboundSyncs_<result>} for each {@link Result}, and the syncs a peer closed for a close reason also by that
 * reason, {@code outboundSyncsDeferred_<reason>}.
 *
 * <p>Holds no mutable state of its own besides its metrics; the per-peer circuit breakers, reputations and counts of
 * closed syncs live in the thread-safe {@link ClprPeerSelector}.
 */
@Singleton
public final class ClprStreamingSynchronizer implements ClprSynchronizer {

    private static final Logger logger = LogManager.getLogger(ClprStreamingSynchronizer.class);
    private static final Marker CLPR = MarkerManager.getMarker("CLPR");

    /** Syncs a peer closed for a close reason, summarized at most once a minute; each one is logged at DEBUG. */
    private static final RateLimitedLogger DEFERRAL_LOG =
            new RateLimitedLogger(logger, Time.getCurrent(), Duration.ofMinutes(1));

    private final ConfigProvider configProvider;
    private final ClprBundleSubmitter bundleSubmitter;
    private final ClprStateProofManager stateProofManager;
    private final ClprEndpointClientCache clientCache;
    private final ClprPeerSelector peerSelector;
    private final int maxBundlesPerCycle;

    /**
     * Most messages read from the peer in one cycle: its answer to our request, one answer per bundle we send, and a
     * terminal message. Every bundle the peer sends is verified locally, so this also bounds that work per stream.
     */
    private final int maxPeerMessages;

    /** Syncs peers closed for each close reason. */
    private final Map<ClprSyncCloseReason, Counter> deferrals = new EnumMap<>(ClprSyncCloseReason.class);

    /** Syncs peers closed for a close reason after their allowance since their last successful sync. */
    private final Counter deferralsCountedAsFailures;

    /** How an outbound sync ended. */
    @VisibleForTesting
    enum Result {
        /** No peer endpoint was ready to dial. */
        NO_PEER,
        /** The exchange ran to a clean close and every bundle the peer sent was accepted for submission. */
        SUCCEEDED,
        /** The peer closed the stream early, broke the protocol, or sent a bundle that was not accepted. */
        INCOMPLETE,
        /** The peer does not have the channel yet. */
        CHANNEL_NOT_FOUND,
        /** The peer closed the stream for a {@link ClprSyncCloseReason}. */
        DEFERRED_BY_PEER,
        /** This node had no capacity to start the sync, such as a DNS lookup thread. */
        DEFERRED_LOCALLY,
        /** The destination was refused or the stream failed. */
        FAILED
    }

    /** Syncs counted by how they ended. */
    private final Map<Result, Counter> results = new EnumMap<>(Result.class);

    /**
     * Creates the synchronizer with the production per-cycle bundle limit, {@link ClprBundleProducer#MAX_BUNDLE_EXCHANGES}.
     *
     * @param configProvider    source of the live {@link ClprConfig}
     * @param bundleSubmitter   submits the peer's bundles for consensus
     * @param stateProofManager builds this side's bundles
     * @param clientCache       vends the per-peer endpoint clients
     * @param peerSelector      picks the peer to dial and tracks its failures
     * @param metrics           where the synchronizer counts the syncs peers close for a close reason
     */
    @Inject
    public ClprStreamingSynchronizer(
            @NonNull final ConfigProvider configProvider,
            @NonNull final ClprBundleSubmitter bundleSubmitter,
            @NonNull final ClprStateProofManager stateProofManager,
            @NonNull final ClprEndpointClientCache clientCache,
            @NonNull final ClprPeerSelector peerSelector,
            @NonNull final Metrics metrics) {
        this(
                configProvider,
                bundleSubmitter,
                stateProofManager,
                clientCache,
                peerSelector,
                metrics,
                ClprBundleProducer.MAX_BUNDLE_EXCHANGES);
    }

    /**
     * Lets tests lift the per-cycle bundle limit to exercise the multi-bundle loop.
     */
    @VisibleForTesting
    ClprStreamingSynchronizer(
            @NonNull final ConfigProvider configProvider,
            @NonNull final ClprBundleSubmitter bundleSubmitter,
            @NonNull final ClprStateProofManager stateProofManager,
            @NonNull final ClprEndpointClientCache clientCache,
            @NonNull final ClprPeerSelector peerSelector,
            @NonNull final Metrics metrics,
            final int maxBundlesPerCycle) {
        this.configProvider = requireNonNull(configProvider);
        this.bundleSubmitter = requireNonNull(bundleSubmitter);
        this.stateProofManager = requireNonNull(stateProofManager);
        this.clientCache = requireNonNull(clientCache);
        this.peerSelector = requireNonNull(peerSelector);
        this.maxBundlesPerCycle = maxBundlesPerCycle;
        this.maxPeerMessages = maxBundlesPerCycle > Integer.MAX_VALUE - 2 ? Integer.MAX_VALUE : maxBundlesPerCycle + 2;
        requireNonNull(metrics);
        for (final var reason : ClprSyncCloseReason.values()) {
            deferrals.put(
                    reason,
                    metrics.getOrCreate(new Counter.Config(
                                    "clpr",
                                    "outboundSyncsDeferred_" + reason.name().toLowerCase(Locale.ROOT))
                            .withDescription("Outbound CLPR syncs the peer closed for this close reason")));
        }
        deferralsCountedAsFailures = metrics.getOrCreate(new Counter.Config(
                        "clpr", "outboundSyncDeferralsCountedAsFailures")
                .withDescription("Outbound CLPR syncs a peer closed for a close reason after more than "
                        + "clpr.syncMaxDeferralsWithoutSuccess since its last successful sync, counted as failures"));
        for (final var result : Result.values()) {
            results.put(
                    result,
                    metrics.getOrCreate(new Counter.Config(
                                    "clpr", "outboundSyncs_" + result.name().toLowerCase(Locale.ROOT))
                            .withDescription("Outbound CLPR syncs that ended this way")));
        }
    }

    @Override
    public void synchronize(
            @NonNull final ClprChannel channel,
            @NonNull final List<ClprEndpoint> providedEndpoints,
            final long localEndpointManifestVersion,
            final long peerObservedManifestVersion) {
        final var clprConfig = configProvider.getConfiguration().getConfigData(ClprConfig.class);
        if (!clprConfig.enabled()) {
            return;
        }
        final var channelId = channel.channelId().toHex();
        final var status = channel.status();
        if (status == ClprChannelStatus.PENDING || status == ClprChannelStatus.CLOSED) {
            logger.debug("[CLPR-SYNC-OUTBOUND] skipping ineligible channel conn={} status={}", channelId, status);
            return;
        }
        final var selected = peerSelector.selectEndpoint(channel, providedEndpoints);
        if (selected == null) {
            results.get(Result.NO_PEER).increment();
            return;
        }
        final var peerId = selected.peerId();
        final var endpoint = selected.endpoint();
        logger.debug(
                "[CLPR-SYNC-OUTBOUND] streaming sync start conn={} peer={} status={} "
                        + "nextMsgId={} ackedMsgId={} receivedMsgId={}",
                channelId,
                peerId,
                status,
                channel.nextMessageId(),
                channel.ackedMessageId(),
                channel.receivedMessageId());

        // DNS resolution and the stream share the same deadline.
        final var deadline = Deadline.after(clprConfig.syncTimeoutSeconds(), TimeUnit.SECONDS);
        try {
            // A peer advertises its TLS certificate only when its TLS listener is serving, in which
            // case the advertised port is that listener's; otherwise it advertises its plaintext port.
            // The client accepts only the advertised certificate.
            final var client = clientCache.clientFor(
                    endpoint.serviceEndpoint().ipAddress(),
                    endpoint.serviceEndpoint().port(),
                    endpoint.tlsCertificate(),
                    deadline);
            final boolean completed;
            try (var call = client.sync(deadline)) {
                completed = new Exchange(call, channel, peerId)
                        .run(localEndpointManifestVersion, peerObservedManifestVersion);
            }
            if (completed) {
                results.get(Result.SUCCEEDED).increment();
                peerSelector.recordSuccess(channel.channelId(), peerId);
            } else {
                results.get(Result.INCOMPLETE).increment();
                peerSelector.recordFailure(channel.channelId(), peerId);
            }
        } catch (final RejectedExecutionException e) {
            results.get(Result.DEFERRED_LOCALLY).increment();
            // Local capacity says nothing about the peer's health. Let the next scheduled tick retry.
            logger.debug(
                    "[CLPR-SYNC-OUTBOUND] deferring sync for channel {} via peer {}: {}",
                    channelId,
                    peerId,
                    e.getMessage());
        } catch (final ClprSyncException | ClientException e) {
            final var code = Status.fromThrowable(e).getCode();
            if (code == Status.Code.NOT_FOUND) {
                // The peer is reachable but has not registered or completed this channel yet, which is expected
                // while the two ledgers set the channel up; retry next cycle without counting a peer failure
                results.get(Result.CHANNEL_NOT_FOUND).increment();
                logger.debug("Peer {} does not have channel {} yet: {}", peerId, channelId, e.getMessage());
                return;
            }
            final var closeReason = ClprSyncCloseReason.of(e);
            if (closeReason.isPresent()) {
                // The peer says it is healthy: it was serving its limit of streams, or this node kept it waiting past
                // one of its deadlines. Retry on a later tick; the selector counts the sync as a failure only once the
                // peer has closed too many this way since its last successful one.
                final var reason = closeReason.get();
                results.get(Result.DEFERRED_BY_PEER).increment();
                deferrals.get(reason).increment();
                final boolean countedAsFailure = peerSelector.recordDeferral(channel.channelId(), peerId);
                if (countedAsFailure) {
                    deferralsCountedAsFailures.increment();
                }
                logger.debug(
                        "[CLPR-SYNC-OUTBOUND] peer {} closed the sync for channel {}: {} countedAsFailure={}",
                        peerId,
                        channelId,
                        reason.wireName(),
                        countedAsFailure);
                DEFERRAL_LOG.info(
                        CLPR,
                        "Deferred CLPR syncs that peers closed for a close reason (latest: peer {}, channel {}, {})",
                        peerId,
                        channelId,
                        reason.wireName());
                return;
            }
            // ClprSyncException: stream failure. ClientException: destination validation or channel setup failed. Both
            // are
            // peer-level failures for the breaker.
            results.get(Result.FAILED).increment();
            peerSelector.recordFailure(channel.channelId(), peerId);
            // The status is in the message (not only in the stack trace) so failures can be told apart per line
            logger.error("Streaming sync failed for channel {} via peer {} with status {}", channelId, peerId, code, e);
        }
    }

    /**
     * One cycle over one stream, in the three phases of the protocol: {@link #open} (the two one-shot requests),
     * {@link #sendBundles} (our bundles, each answered by the peer), and {@link #close} (half-close and drain). Holds
     * the per-stream bookkeeping — inbound message count, whether every submission was accepted — so each phase can
     * update it without threading it through parameters.
     *
     * <p>Not thread-safe; one instance is driven by the single thread that runs {@link #synchronize}.
     */
    private final class Exchange {

        private final ClprStreamingSyncCall call;
        private final ClprChannel channel;
        private final Bytes channelIdBytes;
        private final String channelId;
        private final String peerId;

        /**
         * Messages read from the peer so far, against {@link #maxPeerMessages}.
         */
        private int inboundMessages;

        /**
         * Whether every bundle the peer sent was accepted for submission.
         */
        private boolean allSubmitted = true;

        private Exchange(
                @NonNull final ClprStreamingSyncCall call,
                @NonNull final ClprChannel channel,
                @NonNull final String peerId) {
            this.call = requireNonNull(call);
            this.channel = requireNonNull(channel);
            this.channelIdBytes = channel.channelId();
            this.channelId = channelIdBytes.toHex();
            this.peerId = requireNonNull(peerId);
        }

        /**
         * Drives the whole cycle.
         *
         * @return {@code true} when the exchange ran to a clean close and every inbound bundle was accepted for
         * submission; {@code false} when the peer closed early, sent another channel's payload, exceeded the inbound
         * message limit, or a submission was refused
         * @throws ClprSyncException if a write or read on the stream fails
         */
        private boolean run(final long localEndpointManifestVersion, final long peerObservedManifestVersion)
                throws ClprSyncException {
            final var openingPayload = open();
            if (openingPayload == null) {
                return false;
            }
            final var peerRequest = openingPayload.bundleRequest();
            // The peer's live report of its copy of our manifest; the cached observation is the fallback.
            final long peerManifestVersion =
                    peerRequest != null ? peerRequest.currentEndpointManifestVersion() : peerObservedManifestVersion;
            final boolean includeEndpointManifest = peerManifestVersion < localEndpointManifestVersion;
            return sendBundles(openProducer(peerRequest), includeEndpointManifest) && close();
        }

        /**
         * Messages 1 and 2: writes our one-shot request — no bundle yet, ours can only be shaped once the peer's
         * request is known — then reads the peer's request plus its bundle for us, and submits that bundle.
         *
         * @return the peer's opening message, or {@code null} when it closed the stream or sent an invalid reply
         */
        @Nullable
        private ClprStreamingSyncPayload open() throws ClprSyncException {
            call.write(ClprStreamingSyncPayload.newBuilder()
                    .channelId(channelIdBytes)
                    .bundleRequest(bundleRequestFor(channel))
                    .build());
            // read() blocks until the peer sends a message.
            final var opening = call.read();
            if (opening == null) {
                logger.warn(
                        "[CLPR-SYNC-OUTBOUND] peer closed the stream before replying conn={} peer={}",
                        channelId,
                        peerId);
                return null;
            }
            return receive(opening) ? opening : null;
        }

        /**
         * Opens this side's bundle producer for the cycle, logging the range decisions it reports.
         */
        @NonNull
        private ClprBundleProducer openProducer(@Nullable final ClprBundleRequest peerRequest) {
            final boolean closing =
                    channel.status() == ClprChannelStatus.CLOSING || channel.status() == ClprChannelStatus.DRAINED;
            final var producer =
                    new ClprBundleProducer(stateProofManager, channel, peerRequest, closing, maxBundlesPerCycle);
            if (producer.peerClosed()) {
                logger.debug(
                        "[CLPR-SYNC-OUTBOUND] peer reports CLOSED; skipping bundle conn={} peer={}", channelId, peerId);
            } else if (producer.overClaimFallback()) {
                logger.warn(
                        "[CLPR-SYNC-OUTBOUND] peer received_message_id higher than local next_message_id conn={} "
                                + "peer={} requestedMessageId={} nextMsgId={}; falling back to ackedMessageId+1={}",
                        channelId,
                        peerId,
                        requireNonNull(peerRequest).currentReceivedMessageId(),
                        channel.nextMessageId(),
                        producer.nextStartingMessageId());
            }
            return producer;
        }

        /**
         * Messages 3..n: writes each bundle the producer yields and reads the peer's answer to it.
         *
         * @return {@code false} when the peer closed the stream before answering, or exceeded the inbound limit
         */
        private boolean sendBundles(@NonNull final ClprBundleProducer producer, final boolean includeEndpointManifest)
                throws ClprSyncException {
            for (Bytes bundle = producer.next(includeEndpointManifest);
                    bundle != null;
                    bundle = producer.next(includeEndpointManifest)) {
                logger.debug(
                        "[CLPR-SYNC-OUTBOUND] sending bundle conn={} peer={} bundleBytes={} nextRangeStart={} "
                                + "includeEndpointManifest={}",
                        channelId,
                        peerId,
                        bundle.length(),
                        producer.nextStartingMessageId(),
                        includeEndpointManifest);
                call.write(ClprStreamingSyncPayload.newBuilder()
                        .channelId(channelIdBytes)
                        .bundleResponse(ClprBundleResponse.newBuilder()
                                .bundlePayload(bundle)
                                .build())
                        .build());
                final var reply = call.read();
                if (reply == null) {
                    logger.warn(
                            "[CLPR-SYNC-OUTBOUND] peer closed the stream before answering our bundle conn={} peer={}",
                            channelId,
                            peerId);
                    return false;
                }
                if (!receive(reply)) {
                    return false;
                }
            }
            return true;
        }

        /**
         * Nothing left on this side: half-closes, then reads until the peer closes too.
         *
         * @return whether every bundle the peer sent this cycle was accepted, or {@code false} if it exceeded the
         * inbound limit while draining
         */
        private boolean close() throws ClprSyncException {
            call.halfClose();
            for (ClprStreamingSyncPayload trailing = call.read(); trailing != null; trailing = call.read()) {
                if (!receive(trailing)) {
                    return false;
                }
            }
            logger.debug(
                    "[CLPR-SYNC-OUTBOUND] streaming sync complete conn={} peer={} inboundMessages={} allSubmitted={}",
                    channelId,
                    peerId,
                    inboundMessages,
                    allSubmitted);
            return allSubmitted;
        }

        /**
         * Checks and counts one message from the peer, then submits the bundle it carries.
         *
         * @return {@code false} when the message belongs to another channel or exceeds the inbound limit; the stream
         * should then be abandoned
         */
        private boolean receive(@NonNull final ClprStreamingSyncPayload message) {
            if (!channelIdBytes.equals(message.channelId())) {
                logger.warn(
                        "[CLPR-SYNC-OUTBOUND] peer sent payload for another channel conn={} peer={} "
                                + "receivedChannel={}; abandoning the stream",
                        channelId,
                        peerId,
                        message.channelId());
                return false;
            }
            inboundMessages++;
            if (inboundMessages > maxPeerMessages) {
                logger.warn(
                        "[CLPR-SYNC-OUTBOUND] inbound message limit reached conn={} peer={} limit={}; "
                                + "abandoning the stream",
                        channelId,
                        peerId,
                        maxPeerMessages);
                return false;
            }
            submitInbound(message);
            return true;
        }

        /**
         * Submits the bundle {@code message} carries, if any, recording whether the submitter accepted it.
         */
        private void submitInbound(@NonNull final ClprStreamingSyncPayload message) {
            final var bundleResponse = message.bundleResponse();
            if (bundleResponse == null || bundleResponse.bundlePayload().length() == 0) {
                return;
            }
            final var submitted = bundleSubmitter.submitBundle(ClprSyncPayload.newBuilder()
                    .channelId(channelIdBytes)
                    .bundlePayload(bundleResponse.bundlePayload())
                    .build());
            logger.debug(
                    "[CLPR-SYNC-OUTBOUND] peer bundle submit attempted conn={} peer={} bundleBytes={} success={}",
                    channelId,
                    peerId,
                    bundleResponse.bundlePayload().length(),
                    submitted);
            if (!submitted) {
                logger.warn("Bundle submission failed for channel {} via peer {}", channelId, peerId);
                allSubmitted = false;
            }
        }
    }

    /**
     * This side's one-shot request: its own live view of the Channel, which the peer shapes its bundle by.
     */
    @NonNull
    private static ClprBundleRequest bundleRequestFor(@NonNull final ClprChannel channel) {
        return ClprBundleRequest.newBuilder()
                .currentReceivedMessageId(channel.receivedMessageId())
                .currentStatus(channel.status())
                .currentTrustAnchorId(channel.trustAnchorId())
                .currentEndpointManifestVersion(channel.endpointManifestVersion())
                .build();
    }
}
