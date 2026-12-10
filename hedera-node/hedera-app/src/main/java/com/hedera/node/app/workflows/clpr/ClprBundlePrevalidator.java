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
import com.hedera.hapi.node.contract.ContractCallLocalQuery;
import com.hedera.hapi.node.state.clpr.ClprBundleContent;
import com.hedera.hapi.node.state.clpr.ClprChannel;
import com.hedera.hapi.node.state.clpr.ClprChannelStatus;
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
import com.swirlds.common.utility.AutoCloseableWrapper;
import com.swirlds.config.api.Configuration;
import com.swirlds.state.State;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.util.function.Supplier;
import javax.inject.Inject;
import javax.inject.Provider;
import javax.inject.Singleton;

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
    /** Native CLPR sender identity for local verifier calls; matches the verifier dispatch at consensus. */
    private static final ClprDispatchMetadata CLPR_DISPATCH_METADATA =
            new ClprDispatchMetadata(CLPR_SERVICE_ACCOUNT_ID, CLPR_EVM_ADDRESS_BYTES);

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
     *     {@code CLPR_NO_PROGRESS} for a bundle that is valid but changes nothing. Other unexpected failures propagate
     *     as runtime exceptions, which callers must treat as a rejection.
     */
    @NonNull
    public Prevalidation validate(@NonNull final ClprSyncPayload payload, @NonNull final Configuration configuration)
            throws PreCheckException {
        return validate(payload, configuration, null);
    }

    /**
     * Same as {@link #validate(ClprSyncPayload, Configuration)}, for a bundle received on an inbound sync stream whose
     * permit is charged for the local verifier call. A payload too large for the verifier's call data is rejected
     * before it is encoded.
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
            // The verifier's call data holds the whole payload, so a payload over the call data limit cannot verify.
            // Rejecting it here spares encoding it, with the code the verifier call would report.
            validateTruePreCheck(
                    payload.bundlePayload().length() <= maxCallDataSize(configuration),
                    CLPR_BUNDLE_VERIFICATION_FAILED);
            final var verifier = verifierFactory.getVerifier(channel.verifierContractOrThrow());
            final var content = verifier.verifyBundleLocally(
                    payload.bundlePayload(),
                    channel.trustAnchor(),
                    channel.channelContext(),
                    callData -> callVerifier(
                            state, stores, channel, configuration, config.verifierGasLimit(), callData, permit));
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
            return new Prevalidation(channel, aligned, ackWaitsForReply);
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
     * What {@link #validate} established about a bundle that passed it.
     *
     * @param channel the channel as read for validation, possibly older than the state consensus applies the bundle to
     * @param aligned the bundle validated against {@code channel}, or {@code null} if it is ahead of that view, so
     *     only a later state can tell whether consensus will accept it
     * @param ackWaitsForReply whether the bundle acknowledges past {@code acked_message_id} while the next message to
     *     acknowledge is a DATA message and none of the bundle's new messages is a reply, so consensus keeps the
     *     acknowledgement where it is ({@link ClprBundleValidator#acknowledgementNeedsReply})
     */
    public record Prevalidation(
            @NonNull ClprChannel channel, @Nullable ValidatedBundle aligned, boolean ackWaitsForReply) {
        public Prevalidation {
            requireNonNull(channel);
        }

        /** A result whose acknowledgement, if it has one, does not wait for a reply. */
        public Prevalidation(@NonNull final ClprChannel channel, @Nullable final ValidatedBundle aligned) {
            this(channel, aligned, false);
        }

        /**
         * Whether the bundle moves {@link #channel()} forward at consensus: new messages, an acknowledgement past
         * {@code acked_message_id} that does not wait for a reply, a new trust anchor, a newer endpoint manifest, a
         * status transition, or, for a {@code PAUSED} channel, any messages at all. Consensus resumes a paused channel
         * with every bundle it accepts, including one whose messages the channel has all received. A bundle that passes
         * validation without any of these, such as a copy of the bundle last applied to an active channel, changes
         * nothing at consensus.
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
                    || (channel.status() == ClprChannelStatus.PAUSED
                            && !content.messages().isEmpty());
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
     * @return the raw EVM return bytes
     * @throws HandleException with {@code CLPR_BUNDLE_VERIFICATION_FAILED} if the call fails or reverts, or returns no
     *     result; or with {@code BUSY} if the permit's verification budget is exhausted
     */
    private Bytes callVerifier(
            @NonNull final State state,
            @NonNull final ReadableStoreFactory stores,
            @NonNull final ClprChannel channel,
            @NonNull final Configuration configuration,
            final long gasLimit,
            @NonNull final Bytes callData,
            @Nullable final ClprInboundSyncLimits.Permit permit) {
        if (callData.length() > maxCallDataSize(configuration)) {
            throw new HandleException(CLPR_BUNDLE_VERIFICATION_FAILED);
        }
        if (permit != null && !permit.tryStartVerification(channel.channelId())) {
            throw new HandleException(BUSY);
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

    private static int maxCallDataSize(@NonNull final Configuration configuration) {
        return configuration.getConfigData(JumboTransactionsConfig.class).ethereumMaxCallDataSize();
    }
}
