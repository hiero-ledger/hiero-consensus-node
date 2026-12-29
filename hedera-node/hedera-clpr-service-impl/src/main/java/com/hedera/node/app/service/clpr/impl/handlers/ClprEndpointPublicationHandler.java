// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.clpr.impl.handlers;

import static com.hedera.hapi.node.base.ResponseCodeEnum.INVALID_TRANSACTION_BODY;
import static com.hedera.hapi.util.HapiUtils.asReadableIp;
import static com.hedera.node.app.service.clpr.impl.roster.ClprEndpointBuilder.hasNonNumericHost;
import static com.hedera.node.app.service.clpr.impl.roster.ClprEndpointBuilder.isDnsHostname;
import static com.hedera.node.app.spi.workflows.PreCheckException.validateTruePreCheck;
import static java.util.Objects.requireNonNull;

import com.hedera.hapi.node.base.AccountID;
import com.hedera.hapi.node.state.addressbook.Node;
import com.hedera.hapi.node.state.clpr.ClprEndpoint;
import com.hedera.hapi.node.state.clpr.ClprEndpointManifestConstruction;
import com.hedera.hapi.node.state.clpr.ClprEndpointPublication;
import com.hedera.hapi.node.state.clpr.ClprEndpointPublicationEntry;
import com.hedera.hapi.node.state.roster.RosterEntry;
import com.hedera.hapi.services.auxiliary.clpr.ClprEndpointPublicationTransactionBody;
import com.hedera.node.app.service.addressbook.ReadableNodeStore;
import com.hedera.node.app.service.clpr.ReadableEndpointManifestStore;
import com.hedera.node.app.service.clpr.impl.ClprPeerManifestPolicy;
import com.hedera.node.app.service.clpr.impl.WritableEndpointManifestConstructionStore;
import com.hedera.node.app.spi.workflows.HandleContext;
import com.hedera.node.app.spi.workflows.HandleException;
import com.hedera.node.app.spi.workflows.PreCheckException;
import com.hedera.node.app.spi.workflows.PreHandleContext;
import com.hedera.node.app.spi.workflows.PureChecksContext;
import com.hedera.node.config.data.ClprConfig;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.util.List;
import javax.inject.Inject;
import javax.inject.Singleton;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hiero.consensus.roster.ReadableRosterStore;

/**
 * Handler for {@link ClprEndpointPublicationTransactionBody}. A consensus node self-publishes
 * its CLPR endpoint into the active manifest construction;
 * the assembled manifest is then written to state on construction close. See
 * {@code dev-context/clpr-endpoint-self-publication-design.md} §6.
 *
 * <p><b>Publisher identity.</b> The submitting node is taken from
 * {@code context.creatorInfo().nodeId()} — the platform-authoritative attribution — not
 * from any field on the transaction body. A node cannot publish on another node's behalf.
 *
 * <p><b>Its own address-book entry.</b> A node publishes only itself: the endpoint's {@code account_id} must be
 * the node's account from its address-book entry, serialized as {@code ClprEndpointBuilder} serializes it, and its
 * host, if it has one, one of the HAPI service endpoints of that entry (an IPv4 address, or a domain name while
 * {@code clpr.publishDnsEndpoints} is set). Otherwise the publication is dropped with an info log, so a node cannot
 * point peers at another node's address or account. The port is not compared: a node with a HAPI TLS certificate
 * advertises its node-local {@code grpc.tlsPort}, which the address book does not carry, so consensus has nothing to
 * compare it with. A node can therefore still advertise a wrong port, but only on its own host.
 *
 * <p><b>Store-write rules.</b> Publications routed into the active construction succeed
 * silently; publications that fail admission (no active construction, publisher outside
 * the target set) are dropped with an info log — not an error, since a subsequent
 * construction will absorb the retry (design §6, §7.1).
 */
@Singleton
public class ClprEndpointPublicationHandler extends AbstractClprHandler {
    private static final Logger log = LogManager.getLogger(ClprEndpointPublicationHandler.class);
    private static final long MIN_PORT = 1;
    private static final long MAX_PORT = 65_535;

    @Inject
    public ClprEndpointPublicationHandler() {}

    @Override
    public void pureChecks(@NonNull final PureChecksContext context) throws PreCheckException {
        requireNonNull(context);
        final var op = context.body().clprEndpointPublicationOrThrow();
        // Every target must publish its full endpoint: construction close does not carry entries over from the
        // previous manifest, so a "no-change" acknowledgment would leave the node out of the manifest.
        validateTruePreCheck(op.hasEndpoint(), INVALID_TRANSACTION_BODY);
    }

    @Override
    public void preHandle(@NonNull final PreHandleContext context) throws PreCheckException {
        requireNonNull(context);
        // No additional signers beyond the submitting node's own key (already required as payer).
    }

    @Override
    protected void doHandle(@NonNull final HandleContext context) throws HandleException {
        requireNonNull(context);
        final var op = context.body().clprEndpointPublicationOrThrow();
        final long publisherNodeId = context.creatorInfo().nodeId();

        if (!ClprPeerManifestPolicy.hasValidHost(op.endpointOrThrow())) {
            // Peers reject a manifest carrying this host, so it must never reach a construction.
            log.info("[Clpr] dropped endpoint with a malformed host from node{}", publisherNodeId);
            return;
        }
        if (!hasValidPort(op.endpointOrThrow())) {
            // The manifest must only list TCP ports; peers could never dial this endpoint.
            log.info("[Clpr] dropped endpoint with a port outside 1..65535 from node{}", publisherNodeId);
            return;
        }
        final var clprConfig = context.configuration().getConfigData(ClprConfig.class);
        if (!clprConfig.publishDnsEndpoints() && hasNonNumericHost(op.endpointOrThrow())) {
            // Leave the publisher eligible to contribute its numeric endpoint.
            log.info(
                    "[Clpr] dropped non-numeric endpoint from node{} while DNS publication is disabled",
                    publisherNodeId);
            return;
        }
        final var nodeStore = context.storeFactory().readableStore(ReadableNodeStore.class);
        final var publisher = nodeStore.get(publisherNodeId);
        if (publisher == null || publisher.deleted()) {
            log.info("[Clpr] dropped endpoint from node{}, which has no address-book entry", publisherNodeId);
            return;
        }
        if (!namesOwnAccount(op.endpointOrThrow(), publisher)) {
            log.info("[Clpr] dropped endpoint from node{} naming an account other than its own", publisherNodeId);
            return;
        }
        if (!hasOwnHost(op.endpointOrThrow(), publisher, clprConfig.publishDnsEndpoints())) {
            log.info("[Clpr] dropped endpoint from node{} with a host not in its address-book entry", publisherNodeId);
            return;
        }
        final var publication = toStatePublication(op);
        final var constructionStore =
                context.storeFactory().writableStore(WritableEndpointManifestConstructionStore.class);

        // The publication IS the trigger. If a construction is already gathering, route
        // this publication into it (deterministic: publisher id from creatorInfo, target set on the
        // construction). If none is in flight, OPEN one — but only when this is a fresh endpoint
        // that the manifest does not already contain (full-value membership), so unchanged
        // re-publications don't churn a construction. Both decisions are pure functions of
        // consensus-visible state (the publication + manifest + roster), so every node reaches the
        // same result — no divergence.
        if (constructionStore.get() != null) {
            final boolean admitted = constructionStore.admitPublication(publisherNodeId, publication);
            log.info(
                    "[Clpr] {} publication from node{} into active construction",
                    admitted ? "admitted" : "dropped",
                    publisherNodeId);
            return;
        }

        final var manifestStore = context.storeFactory().readableStore(ReadableEndpointManifestStore.class);
        final var manifest = manifestStore.get();
        if (manifest.endpoints().contains(publication.endpointOrThrow())) {
            // The manifest already reflects exactly this endpoint — nothing changed; do not open.
            log.debug("[Clpr] node{} publication already in manifest — no construction opened", publisherNodeId);
            return;
        }
        final var targetNodeIds = activeRosterNodeIds(context);
        if (targetNodeIds == null || !targetNodeIds.contains(publisherNodeId)) {
            log.info(
                    "[Clpr] dropped publication from node{} — not in the active roster (cannot open construction)",
                    publisherNodeId);
            return;
        }
        final long constructionId = manifest.version() + 1;
        final var opened = ClprEndpointManifestConstruction.newBuilder()
                .constructionId(constructionId)
                .targetNodeIds(targetNodeIds)
                .gatheredPublications(List.of(ClprEndpointPublicationEntry.newBuilder()
                        .nodeId(publisherNodeId)
                        .publication(publication)
                        .build()))
                .gracePeriodEndTime(toTimestamp(context.consensusNow().plus(clprConfig.manifestGracePeriod())))
                .graceExtensionsUsed(0)
                .build();
        constructionStore.put(opened);
        log.info(
                "[Clpr] opened endpoint-manifest construction #{} on node{}'s changed endpoint (targetNodes={})",
                constructionId,
                publisherNodeId,
                targetNodeIds.size());
    }

    /** Active-roster node ids, sorted ascending, or {@code null} if the roster is unavailable. */
    @Nullable
    private static List<Long> activeRosterNodeIds(@NonNull final HandleContext context) {
        final var rosterStore = context.storeFactory().readableStore(ReadableRosterStore.class);
        final var activeRoster = rosterStore.getActiveRoster();
        if (activeRoster == null) {
            return null;
        }
        return activeRoster.rosterEntries().stream()
                .map(RosterEntry::nodeId)
                .sorted()
                .toList();
    }

    /**
     * Whether an endpoint's port is a TCP port, 1 to 65535. The proto field is a {@code uint32}, so the
     * value is compared unsigned. An endpoint without a service endpoint only initiates syncs and has
     * no port to check.
     *
     * @param endpoint the published endpoint
     * @return whether the endpoint has no service endpoint or its port is in range
     */
    private static boolean hasValidPort(@NonNull final ClprEndpoint endpoint) {
        final var serviceEndpoint = endpoint.serviceEndpoint();
        if (serviceEndpoint == null) {
            return true;
        }
        final long port = Integer.toUnsignedLong(serviceEndpoint.port());
        return port >= MIN_PORT && port <= MAX_PORT;
    }

    /**
     * Whether an endpoint names its publisher's account, exactly as {@code ClprEndpointBuilder} serializes it.
     *
     * @param endpoint the published endpoint
     * @param publisher the publisher's address-book entry
     * @return whether the endpoint's {@code account_id} is the publisher's account
     */
    private static boolean namesOwnAccount(@NonNull final ClprEndpoint endpoint, @NonNull final Node publisher) {
        return AccountID.PROTOBUF
                .toBytes(publisher.accountIdOrElse(AccountID.DEFAULT))
                .equals(endpoint.accountId());
    }

    /**
     * Whether an endpoint's host is one of its publisher's HAPI service endpoints: an IPv4 address, or a domain name
     * while DNS publication is enabled, as {@code ClprEndpointBuilder} derives it. An endpoint without a service
     * endpoint only initiates syncs and has no host to check.
     *
     * @param endpoint the published endpoint
     * @param publisher the publisher's address-book entry
     * @param publishDnsEndpoints whether a domain name may be published
     * @return whether the endpoint has no service endpoint or its host is the publisher's own
     */
    private static boolean hasOwnHost(
            @NonNull final ClprEndpoint endpoint, @NonNull final Node publisher, final boolean publishDnsEndpoints) {
        final var serviceEndpoint = endpoint.serviceEndpoint();
        if (serviceEndpoint == null) {
            return true;
        }
        final var host = serviceEndpoint.ipAddress();
        for (final var own : publisher.serviceEndpoint()) {
            if (own.ipAddressV4().length() == 4) {
                if (host.equals(asReadableIp(own.ipAddressV4()))) {
                    return true;
                }
            } else if (publishDnsEndpoints
                    && isDnsHostname(own.domainName())
                    && host.equalsIgnoreCase(own.domainName())) {
                return true;
            }
        }
        return false;
    }

    private static ClprEndpointPublication toStatePublication(
            @NonNull final ClprEndpointPublicationTransactionBody op) {
        // pureChecks guarantees an endpoint is present (no-change acks are rejected).
        return ClprEndpointPublication.newBuilder()
                .endpoint(op.endpointOrThrow())
                .build();
    }
}
