// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.workflows.clpr;

import static com.hedera.hapi.node.base.ResponseCodeEnum.BUSY;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_BUNDLE_VERIFICATION_FAILED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_CHANNEL_NOT_FOUND;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_INVALID_CHANNEL_STATUS;
import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_NOT_ENABLED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INVALID_TRANSACTION_BODY;
import static com.hedera.hapi.node.base.ResponseCodeEnum.SUCCESS;
import static com.hedera.node.app.service.clpr.ClprServiceConstants.CLPR_EVM_ADDRESS_BYTES;
import static com.hedera.node.app.service.clpr.ClprServiceConstants.CLPR_SERVICE_ACCOUNT_ID;
import static com.hedera.node.app.spi.workflows.PreCheckException.validateTruePreCheck;
import static java.util.Objects.requireNonNull;

import com.hedera.hapi.node.base.ResponseHeader;
import com.hedera.hapi.node.base.Timestamp;
import com.hedera.hapi.node.contract.ContractCallLocalQuery;
import com.hedera.hapi.node.state.clpr.ClprBundleContent;
import com.hedera.hapi.node.state.clpr.ClprChannel;
import com.hedera.hapi.node.state.clpr.ClprChannelStatus;
import com.hedera.hapi.node.state.clpr.ClprLedgerConfiguration;
import com.hedera.hapi.node.state.clpr.ClprMessagePayload;
import com.hedera.hapi.node.state.clpr.ClprSyncPayload;
import com.hedera.hapi.node.transaction.Query;
import com.hedera.node.app.fees.ExchangeRateManager;
import com.hedera.node.app.fees.FeeManager;
import com.hedera.node.app.service.clpr.ClprChannelLifecycle;
import com.hedera.node.app.service.clpr.ReadableChannelStore;
import com.hedera.node.app.service.clpr.ReadableLedgerConfigurationStore;
import com.hedera.node.app.service.clpr.ReadableMessageQueueStore;
import com.hedera.node.app.service.clpr.impl.ClprBundleValidator;
import com.hedera.node.app.service.clpr.impl.ClprBundleValidator.ValidatedBundle;
import com.hedera.node.app.service.clpr.impl.verifier.ClprVerifierFactory;
import com.hedera.node.app.service.contract.impl.handlers.ContractHandlers;
import com.hedera.node.app.spi.records.RecordCache;
import com.hedera.node.app.spi.store.ReadableStoreFactory;
import com.hedera.node.app.spi.workflows.ClprDispatchMetadata;
import com.hedera.node.app.spi.workflows.HandleException;
import com.hedera.node.app.spi.workflows.PreCheckException;
import com.hedera.node.app.store.ReadableStoreFactoryImpl;
import com.hedera.node.app.workflows.query.QueryContextImpl;
import com.hedera.node.config.data.ClprConfig;
import com.hedera.node.config.data.JumboTransactionsConfig;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.base.time.Time;
import com.swirlds.common.utility.AutoCloseableWrapper;
import com.swirlds.config.api.Configuration;
import com.swirlds.state.State;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import javax.inject.Inject;
import javax.inject.Provider;
import javax.inject.Singleton;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.Marker;
import org.apache.logging.log4j.MarkerManager;
import org.hiero.base.concurrent.throttle.RateLimitedLogger;

/**
 * Verifies inbound sync bundles locally before the node pays to submit them for consensus. A bundle that consensus
 * would reject is dropped here, so the node pays neither a {@code ClprSubmitBundle} transaction fee nor the endpoint
 * misbehavior penalty for it.
 *
 * <p>{@link #validate} applies the admission checks of {@code ClprSubmitBundleHandler}, verifies the proof, and runs
 * the shared {@link ClprBundleValidator} checks. The proof is verified by calling the channel's verifier contract
 * through the {@code ContractCallLocal} handler directly, bypassing the paid query workflow, with the native CLPR
 * sender and limits used by the verifier dispatch at consensus.
 *
 * <p>Every read, including the EVM call, uses the node's current working state, and nothing is written to it or
 * charged. Consensus repeats every check against the handling state, which may have advanced since, so passing here
 * does not guarantee acceptance.
 *
 * <p>The verifier runs in a static EVM frame here, but as a non-static child dispatch at consensus. A verifier whose
 * {@code verifyBundle} changes state, for example by writing storage or emitting events, therefore always fails here,
 * even when consensus would accept its result.
 *
 * <p>A bundle received on an inbound sync stream is verified only if the stream's
 * {@link ClprInboundSyncLimits.Permit} has budget for the call; bundles this node fetched itself are not charged.
 */
@Singleton
public class ClprBundlePrevalidator {
    private static final Logger logger = LogManager.getLogger(ClprBundlePrevalidator.class);
    private static final Marker CLPR = MarkerManager.getMarker("CLPR");

    /** Native CLPR sender identity for local verifier calls; matches the verifier dispatch at consensus. */
    private static final ClprDispatchMetadata CLPR_DISPATCH_METADATA =
            new ClprDispatchMetadata(CLPR_SERVICE_ACCOUNT_ID, CLPR_EVM_ADDRESS_BYTES);

    /** Says which size check rejected a bundle, at most once a minute; the caller sees only the response code. */
    private final RateLimitedLogger sizeLog = new RateLimitedLogger(logger, Time.getCurrent(), Duration.ofMinutes(1));

    private final Supplier<AutoCloseableWrapper<State>> stateAccessor;
    private final ClprBundleValidator bundleValidator;
    private final ClprVerifierFactory verifierFactory;
    private final Supplier<ContractHandlers> contractHandlers;
    private final RecordCache recordCache;
    private final ExchangeRateManager exchangeRateManager;
    private final FeeManager feeManager;
    private final Provider<ClprChannelLifecycle> channelLifecycle;

    /**
     * @param stateAccessor supplies the working state that channels, queues, and verifier contracts are read from
     * @param bundleValidator the node-level bundle checks shared with consensus handling
     * @param verifierFactory resolves the verifier for a channel's verifier contract
     * @param contractHandlers supplies the {@code ContractCallLocal} handler that executes the verifier
     * @param recordCache needed to build the local query context
     * @param exchangeRateManager needed to build the local query context
     * @param feeManager needed to build the local query context
     * @param channelLifecycle records the peer's proven view of this ledger's endpoint-manifest version; resolved
     *     lazily
     */
    @Inject
    public ClprBundlePrevalidator(
            @NonNull final Supplier<AutoCloseableWrapper<State>> stateAccessor,
            @NonNull final ClprBundleValidator bundleValidator,
            @NonNull final ClprVerifierFactory verifierFactory,
            @NonNull final Supplier<ContractHandlers> contractHandlers,
            @NonNull final RecordCache recordCache,
            @NonNull final ExchangeRateManager exchangeRateManager,
            @NonNull final FeeManager feeManager,
            @NonNull final Provider<ClprChannelLifecycle> channelLifecycle) {
        this.stateAccessor = requireNonNull(stateAccessor);
        this.bundleValidator = requireNonNull(bundleValidator);
        this.verifierFactory = requireNonNull(verifierFactory);
        this.contractHandlers = requireNonNull(contractHandlers);
        this.recordCache = requireNonNull(recordCache);
        this.exchangeRateManager = requireNonNull(exchangeRateManager);
        this.feeManager = requireNonNull(feeManager);
        this.channelLifecycle = requireNonNull(channelLifecycle);
    }

    /**
     * Rejects an inadmissible channel, an invalid proof, or a bundle that would fail node-level handling.
     * Consensus must repeat these checks because channel state can advance after this call.
     *
     * <p>The checks run in this order, and the first failure is reported: CLPR is enabled; the channel id is 32 bytes;
     * the channel exists and is neither {@code CLOSED} nor {@code PENDING}; the raw payload fits
     * {@code max_sync_bytes} and the verifier's call data limit; the proof verifies; the successor trust-anchor
     * invariant holds; and {@link ClprBundleValidator#prevalidate} passes.
     *
     * <p>This runs on the working state while the handle thread changes it, so the channel read here can be older than
     * the state consensus applies the bundle to. When the proof aligns with that view, a full queue
     * defers submission until a later sync. DATA-only frames ahead of a full queue can also wait if they
     * carry no independent progress. Consensus decides reply ordering and inconclusive queue reads.
     *
     * <p>As at consensus, once the proof and the trust-anchor invariant pass, the peer's proven view of this ledger's
     * endpoint-manifest version is recorded, even if a later check rejects the bundle. Idle peers send pure
     * acknowledgements that are rejected with {@code CLPR_NO_PROGRESS}; without this, the sync runtime would keep
     * resending a manifest the peer already has.
     *
     * @param payload the inbound sync payload
     * @param configuration the node configuration
     * @return what validation established, for the caller to decide whether the bundle is worth submitting
     * @throws PreCheckException with the response code consensus handling reports for the same failure, including
     *     {@code CLPR_NO_PROGRESS} for a valid bundle that consensus rejects as no progress. Other unexpected failures
     *     propagate as runtime exceptions, which callers must treat as a rejection.
     */
    @NonNull
    public Prevalidation validate(@NonNull final ClprSyncPayload payload, @NonNull final Configuration configuration)
            throws PreCheckException {
        return validate(payload, configuration, null);
    }

    /**
     * Same as {@link #validate(ClprSyncPayload, Configuration)}, for a bundle received on an inbound sync stream whose
     * permit is charged for the local verifier call.
     *
     * @param payload the inbound sync payload
     * @param configuration the node configuration
     * @param permit the inbound stream's permit, or {@code null} for a bundle this node fetched itself
     * @return what validation established, for the caller to decide whether the bundle is worth submitting
     * @throws PreCheckException as {@link #validate(ClprSyncPayload, Configuration)} does, or with {@code BUSY} if the
     *     permit's verification budget is exhausted, in which case the verifier was not run
     */
    @NonNull
    public Prevalidation validate(
            @NonNull final ClprSyncPayload payload,
            @NonNull final Configuration configuration,
            @Nullable final ClprInboundSyncLimits.Permit permit)
            throws PreCheckException {
        requireNonNull(payload);
        requireNonNull(configuration);
        final var config = configuration.getConfigData(ClprConfig.class);
        validateTruePreCheck(config.enabled(), CLPR_NOT_ENABLED);
        validateTruePreCheck(payload.channelId().length() == 32, INVALID_TRANSACTION_BODY);
        try (final var stateWrapper = stateAccessor.get()) {
            final var state = requireNonNull(stateWrapper.get());
            final var stores = new ReadableStoreFactoryImpl(state);
            final var channel = stores.readableStore(ReadableChannelStore.class).getChannel(payload.channelId());
            validateTruePreCheck(channel != null, CLPR_CHANNEL_NOT_FOUND);
            validateTruePreCheck(
                    channel.status() != ClprChannelStatus.CLOSED && channel.status() != ClprChannelStatus.PENDING,
                    CLPR_INVALID_CHANNEL_STATUS);
            final var ledgerConfig =
                    stores.readableStore(ReadableLedgerConfigurationStore.class).getConfiguration();
            bundleValidator.validatePayloadSize(payload.bundlePayload(), ledgerConfig.throttlesOrThrow());
            // Spares encoding a payload that cannot verify; the submitter checks this before it hashes a payload.
            validateTruePreCheck(payloadFitsCallData(payload, configuration), CLPR_BUNDLE_VERIFICATION_FAILED);
            final var verifier = verifierFactory.getVerifier(channel.verifierContractOrThrow());
            final var charged = new AtomicBoolean();
            final ClprBundleContent content;
            try {
                content = verifier.verifyBundleLocally(
                        payload.bundlePayload(),
                        channel.trustAnchor(),
                        channel.channelContext(),
                        callData -> callVerifier(
                                state,
                                stores,
                                channel,
                                configuration,
                                config.verifierGasLimit(),
                                callData,
                                permit,
                                charged));
            } catch (final HandleException e) {
                // A bundle that was verified and failed slows its source address down; a refused charge does not
                if (permit != null && charged.get() && e.getStatus() != BUSY) {
                    permit.recordVerificationFailure();
                }
                throw e;
            }
            if (permit != null && charged.get()) {
                permit.recordVerificationSuccess();
            }
            bundleValidator.validateTrustAnchor(content);
            // Pure acks may be rejected as NoProgress. Still retain the peer's proven view of our
            // manifest so the sync runtime does not keep resending an already observed manifest.
            if (content.metadata() != null) {
                channelLifecycle
                        .get()
                        .recordPeerObservedManifestVersion(
                                channel.channelId(), content.metadataOrThrow().endpointManifestVersion());
            }
            final var aligned = bundleValidator.prevalidate(channel, content, ledgerConfig);
            if (aligned == null) {
                return new Prevalidation(channel, null);
            }
            final var queue = stores.readableStore(ReadableMessageQueueStore.class);
            bundleValidator.prevalidateCapacity(
                    channel, aligned, ledgerConfig.throttlesOrThrow(), configuration, queue);
            final var metadata = content.metadata();
            // As in validateReplies, the acknowledgement passes the next DATA message only with a reply among the new
            // messages; without any reply, it stays where it is.
            final boolean ackWaitsForReply = metadata != null
                    && metadata.receivedMessageId() > channel.ackedMessageId()
                    && aligned.newMessages().stream().noneMatch(ClprMessagePayload::hasMessageReply)
                    && ClprBundleValidator.acknowledgementNeedsReply(channel, queue);
            // Consensus stops before sending a configuration update for a bundle without queue metadata
            final var pendingConfigTimestamp = metadata == null
                    ? null
                    : pendingConfigTimestamp(
                            channel,
                            ledgerConfig,
                            ackWaitsForReply ? channel.ackedMessageId() : metadata.receivedMessageId());
            return new Prevalidation(channel, aligned, ackWaitsForReply, pendingConfigTimestamp);
        } catch (final HandleException e) {
            throw new PreCheckException(e.getStatus());
        }
    }

    /**
     * Reads a channel from the working state, the state {@link #validate} reads it from.
     *
     * @param channelId the channel id
     * @return the channel, or {@code null} if there is no such channel
     */
    @Nullable
    public ClprChannel currentChannel(@NonNull final Bytes channelId) {
        requireNonNull(channelId);
        try (final var stateWrapper = stateAccessor.get()) {
            final var state = requireNonNull(stateWrapper.get());
            return new ReadableStoreFactoryImpl(state)
                    .readableStore(ReadableChannelStore.class)
                    .getChannel(channelId);
        }
    }

    /**
     * The timestamp of this ledger's configuration if consensus, on accepting a bundle with queue metadata for
     * {@code channel}, would also send the configuration to the peer, as {@code ClprSubmitBundleHandler} does lazily:
     * the configuration is newer than the one last sent on the channel, and the outbound queue has room for it once the
     * bundle's acknowledgement applies.
     *
     * @param channel the channel as read for validation
     * @param ledgerConfig this ledger's configuration, read from the same state
     * @param acknowledgedThrough the last of this ledger's messages acknowledged once consensus applies the bundle
     * @return the configuration's timestamp, or {@code null} if consensus would not send it
     */
    @Nullable
    private static Timestamp pendingConfigTimestamp(
            @NonNull final ClprChannel channel,
            @NonNull final ClprLedgerConfiguration ledgerConfig,
            final long acknowledgedThrough) {
        final var configTimestamp = ledgerConfig.timestamp();
        final long queued = channel.nextMessageId() - acknowledgedThrough - 1;
        return ClprBundleValidator.isTimestampBefore(channel.lastConfigTimestamp(), configTimestamp)
                        && queued < ledgerConfig.throttlesOrThrow().maxQueueDepth()
                ? configTimestamp
                : null;
    }

    /**
     * What {@link #validate} established about a bundle that passed it.
     *
     * @param channel the channel as read for validation, possibly older than the state consensus applies the bundle to
     * @param aligned the bundle validated against {@code channel}, or {@code null} if it is ahead of that view, so
     *     only a later state can tell whether consensus will accept it
     * @param ackWaitsForReply whether the bundle acknowledges past {@code acked_message_id} while the next message to
     *     acknowledge is a DATA message and none of the bundle's new messages is a reply, so consensus keeps the
     *     acknowledgement where it is ({@link ClprBundleValidator#acknowledgementNeedsReply})
     * @param pendingConfigTimestamp the timestamp of this ledger's configuration if consensus would send it to the
     *     peer on accepting the bundle: the bundle has queue metadata, the configuration is newer than the one last
     *     sent on {@code channel}, and the outbound queue has room for it; {@code null} otherwise
     */
    public record Prevalidation(
            @NonNull ClprChannel channel,
            @Nullable ValidatedBundle aligned,
            boolean ackWaitsForReply,
            @Nullable Timestamp pendingConfigTimestamp) {
        public Prevalidation {
            requireNonNull(channel);
        }

        /** A result whose acknowledgement, if it has one, does not wait for a reply, with no configuration to send. */
        public Prevalidation(@NonNull final ClprChannel channel, @Nullable final ValidatedBundle aligned) {
            this(channel, aligned, false, null);
        }

        /** A result with no configuration to send. */
        public Prevalidation(
                @NonNull final ClprChannel channel,
                @Nullable final ValidatedBundle aligned,
                final boolean ackWaitsForReply) {
            this(channel, aligned, ackWaitsForReply, null);
        }

        /**
         * Whether the bundle moves {@link #channel()} forward at consensus: new messages, an acknowledgement past
         * {@code acked_message_id} that does not wait for a reply, a new trust anchor, a newer endpoint manifest, or a
         * status transition. Consensus also accepts a bundle whose messages the channel has all received; it then
         * resumes a {@code PAUSED} channel, and sends this ledger's configuration to the peer if an update is pending
         * ({@link #pendingConfigTimestamp()}). Such a bundle moves the channel forward in either case. Any other bundle
         * that passes validation, such as a copy of the bundle last applied to an active channel with no configuration
         * update pending, leaves the channel as it is, even if consensus accepts it and charges for it.
         *
         * @return whether the bundle is aligned with the channel and moves it forward
         */
        public boolean advancesChannel() {
            if (aligned == null) {
                return false;
            }
            final var content = aligned.content();
            final var metadata = content.metadata();
            if (metadata == null) {
                return advancesTrustAnchor(content) || aligned.shouldUpdateManifest();
            }
            return !aligned.newMessages().isEmpty()
                    || acknowledgedThrough() > channel.ackedMessageId()
                    || aligned.hasStateProgress()
                    || (!content.messages().isEmpty()
                            && (channel.status() == ClprChannelStatus.PAUSED || pendingConfigTimestamp != null));
        }

        /**
         * The last of this ledger's messages acknowledged once consensus applies the bundle: the bundle's
         * acknowledgement, or {@link #channel()}'s if the bundle has no queue metadata or its acknowledgement waits for
         * a reply ({@link #ackWaitsForReply()}).
         *
         * @return the acknowledgement the bundle leaves on its channel
         */
        public long acknowledgedThrough() {
            final var metadata = aligned == null ? null : aligned.content().metadata();
            return metadata == null || ackWaitsForReply ? channel.ackedMessageId() : metadata.receivedMessageId();
        }

        private boolean advancesTrustAnchor(@NonNull final ClprBundleContent content) {
            return content.newTrustAnchor().length() > 0
                    && !content.newTrustAnchorId().equals(channel.trustAnchorId());
        }
    }

    /**
     * Executes ABI-encoded call data against the channel's verifier contract as a local {@code ContractCallLocal}
     * query on {@code state}.
     *
     * <p>The query context carries the native CLPR dispatch metadata, so, as at consensus, the EVM uses the CLPR
     * service account as the sender, treats the gas as prepaid, checks intrinsic gas against the call data, allows a
     * gas limit above the public query maximum, and applies the CLPR system contract input limits. The handler is
     * invoked directly, so the call is neither throttled nor paid for.
     *
     * @param state the state to execute against
     * @param stores read-only stores over {@code state}
     * @param channel the channel whose verifier contract is called
     * @param configuration the node configuration
     * @param gasLimit the gas available to the verifier, {@code clpr.verifierGasLimit}
     * @param callData the ABI-encoded {@code verifyBundle} call
     * @param permit the inbound stream's permit, charged for the call before it runs; or {@code null}
     * @param charged set once {@code permit} was charged for the call
     * @return the raw EVM return bytes
     * @throws HandleException with {@code CLPR_BUNDLE_VERIFICATION_FAILED} if the call data is over its limit, or the
     *     call fails or reverts, or returns no result; or with {@code BUSY} if the permit's verification budget is
     *     exhausted
     */
    private Bytes callVerifier(
            @NonNull final State state,
            @NonNull final ReadableStoreFactory stores,
            @NonNull final ClprChannel channel,
            @NonNull final Configuration configuration,
            final long gasLimit,
            @NonNull final Bytes callData,
            @Nullable final ClprInboundSyncLimits.Permit permit,
            @NonNull final AtomicBoolean charged) {
        // ABI encoding adds to the payload, so call data can go over the limit even when the raw payload did not.
        if (!fitsCallData(channel.channelId(), "encoded call data", callData, configuration)) {
            throw new HandleException(CLPR_BUNDLE_VERIFICATION_FAILED);
        }
        if (permit != null) {
            // Callers the channel's peer manifest lists use the share set aside for them first
            if (!permit.tryStartVerification(channel)) {
                throw new HandleException(BUSY);
            }
            charged.set(true);
        }
        final var query = Query.newBuilder()
                .contractCallLocal(ContractCallLocalQuery.newBuilder()
                        .contractID(channel.verifierContractOrThrow())
                        .gas(gasLimit)
                        .functionParameters(callData))
                .build();
        final var context =
                new QueryContextImpl(
                        state,
                        stores,
                        query,
                        configuration,
                        recordCache,
                        exchangeRateManager,
                        feeManager,
                        CLPR_SERVICE_ACCOUNT_ID) {
                    @Override
                    public ClprDispatchMetadata clprDispatchMetadata() {
                        return CLPR_DISPATCH_METADATA;
                    }
                };
        // Execute the read-only query directly, without the paid query/submission workflow. Native
        // CLPR gas and calldata rules are enforced by the query's static transaction factory.
        final var response = contractHandlers
                .get()
                .contractCallLocalHandler()
                .findResponse(
                        context,
                        ResponseHeader.newBuilder()
                                .nodeTransactionPrecheckCode(SUCCESS)
                                .build())
                .contractCallLocalOrThrow();
        if (response.headerOrThrow().nodeTransactionPrecheckCode() != SUCCESS || !response.hasFunctionResult()) {
            throw new HandleException(CLPR_BUNDLE_VERIFICATION_FAILED);
        }
        return response.functionResultOrThrow().contractCallResult();
    }

    /**
     * Whether a sync payload fits the verifier's call data limit. The call data holds the whole payload, so a payload
     * over the limit cannot verify, and {@link #validate} rejects it with {@code CLPR_BUNDLE_VERIFICATION_FAILED}, the
     * code the verifier call would report. This reads no state, so a caller can check it before any other work on the
     * payload; a payload that does not fit is reported in the same rate-limited diagnostic.
     *
     * @param payload the sync payload
     * @param configuration the node configuration
     * @return whether the payload fits the verifier's call data limit
     */
    public boolean payloadFitsCallData(
            @NonNull final ClprSyncPayload payload, @NonNull final Configuration configuration) {
        requireNonNull(payload);
        requireNonNull(configuration);
        return fitsCallData(payload.channelId(), "raw payload", payload.bundlePayload(), configuration);
    }

    /**
     * Whether {@code bytes} fit the verifier's call data limit; if not, says so in a rate-limited diagnostic with the
     * byte count, the limit and which bytes were measured, but nothing of their content.
     */
    private boolean fitsCallData(
            @NonNull final Bytes channelId,
            @NonNull final String measured,
            @NonNull final Bytes bytes,
            @NonNull final Configuration configuration) {
        final int limit =
                configuration.getConfigData(JumboTransactionsConfig.class).ethereumMaxCallDataSize();
        if (bytes.length() <= limit) {
            return true;
        }
        logger.debug(
                "[CLPR-SUBMIT] bundle too large to verify channel={} {}={} bytes limit={}",
                channelId,
                measured,
                bytes.length(),
                limit);
        sizeLog.info(
                CLPR,
                "Rejected CLPR bundles too large to verify: {} of {} bytes is over the verifier call data limit of {} "
                        + "(latest channel {})",
                measured,
                bytes.length(),
                limit,
                channelId);
        return false;
    }
}
