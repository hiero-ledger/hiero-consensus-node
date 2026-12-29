// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.clpr.impl.test.handlers;

import static com.hedera.hapi.node.base.ResponseCodeEnum.CLPR_NOT_ENABLED;
import static com.hedera.hapi.node.base.ResponseCodeEnum.INVALID_TRANSACTION_BODY;
import static com.hedera.node.app.spi.fixtures.workflows.ExceptionConditions.responseCode;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.hedera.hapi.node.base.AccountID;
import com.hedera.hapi.node.base.ServiceEndpoint;
import com.hedera.hapi.node.base.TransactionID;
import com.hedera.hapi.node.state.addressbook.Node;
import com.hedera.hapi.node.state.clpr.ClprEndpoint;
import com.hedera.hapi.node.state.clpr.ClprEndpointManifest;
import com.hedera.hapi.node.state.clpr.ClprEndpointManifestConstruction;
import com.hedera.hapi.node.state.clpr.ClprEndpointPublication;
import com.hedera.hapi.node.state.clpr.ClprServiceEndpoint;
import com.hedera.hapi.node.state.roster.Roster;
import com.hedera.hapi.node.state.roster.RosterEntry;
import com.hedera.hapi.node.transaction.TransactionBody;
import com.hedera.hapi.services.auxiliary.clpr.ClprEndpointPublicationTransactionBody;
import com.hedera.node.app.service.addressbook.ReadableNodeStore;
import com.hedera.node.app.service.clpr.ReadableEndpointManifestStore;
import com.hedera.node.app.service.clpr.impl.WritableEndpointManifestConstructionStore;
import com.hedera.node.app.service.clpr.impl.handlers.ClprEndpointPublicationHandler;
import com.hedera.node.app.spi.info.NodeInfo;
import com.hedera.node.app.spi.store.StoreFactory;
import com.hedera.node.app.spi.workflows.HandleContext;
import com.hedera.node.app.spi.workflows.HandleException;
import com.hedera.node.app.spi.workflows.PreCheckException;
import com.hedera.node.app.spi.workflows.PureChecksContext;
import com.hedera.node.config.testfixtures.HederaTestConfigBuilder;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.swirlds.config.api.Configuration;
import java.time.Instant;
import java.util.List;
import org.hiero.consensus.roster.ReadableRosterStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * The publication IS the trigger. The handler admits into an active construction, or —
 * when none is in flight and the published endpoint is not already in the manifest — opens one.
 * Publications are matched to the manifest by full-value membership.
 */
@ExtendWith(MockitoExtension.class)
class ClprEndpointPublicationHandlerTest {

    private static final long PUBLISHER_NODE_ID = 7L;
    private static final long PEER_NODE_ID = 8L;
    private static final AccountID PUBLISHER_ACCOUNT =
            AccountID.newBuilder().accountNum(1001).build();
    private static final AccountID PEER_ACCOUNT =
            AccountID.newBuilder().accountNum(1002).build();
    private static final ClprEndpoint ENDPOINT = ClprEndpoint.newBuilder()
            .serviceEndpoint(ClprServiceEndpoint.newBuilder()
                    .ipAddress("127.0.0.1")
                    .port(50211)
                    .build())
            .tlsCertificate(Bytes.wrap(new byte[] {1, 2, 3, 4}))
            .accountId(AccountID.PROTOBUF.toBytes(PUBLISHER_ACCOUNT))
            .build();
    /** The publisher's address-book entry: its account, and HAPI endpoints at its IPv4 address and its domain name. */
    private static final Node PUBLISHER = Node.newBuilder()
            .nodeId(PUBLISHER_NODE_ID)
            .accountId(PUBLISHER_ACCOUNT)
            .serviceEndpoint(
                    ServiceEndpoint.newBuilder()
                            .ipAddressV4(Bytes.wrap(new byte[] {127, 0, 0, 1}))
                            .port(50211)
                            .build(),
                    ServiceEndpoint.newBuilder()
                            .domainName("node.svc.cluster.local")
                            .port(50211)
                            .build())
            .build();

    private static final ClprEndpoint DNS_ENDPOINT = ENDPOINT.copyBuilder()
            .serviceEndpoint(ENDPOINT.serviceEndpointOrThrow().copyBuilder().ipAddress("node.svc.cluster.local"))
            .build();

    @Mock
    private HandleContext handleContext;

    @Mock
    private PureChecksContext pureChecksContext;

    @Mock
    private NodeInfo creatorInfo;

    @Mock
    private StoreFactory storeFactory;

    @Mock
    private WritableEndpointManifestConstructionStore constructionStore;

    @Mock
    private ReadableEndpointManifestStore manifestStore;

    @Mock
    private ReadableRosterStore rosterStore;

    @Mock
    private ReadableNodeStore nodeStore;

    private ClprEndpointPublicationHandler subject;

    @BeforeEach
    void setUp() {
        subject = new ClprEndpointPublicationHandler();
    }

    // ---- pureChecks ----

    @Test
    @DisplayName("pureChecks accepts endpoint variant")
    void pureChecksAcceptsEndpointVariant() {
        given(pureChecksContext.body()).willReturn(bodyWithEndpoint());
        assertThatCode(() -> subject.pureChecks(pureChecksContext)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("pureChecks rejects when neither oneof variant is set")
    void pureChecksRejectsWhenNeitherSet() {
        given(pureChecksContext.body()).willReturn(bodyWithUnsetOneof());
        assertThatThrownBy(() -> subject.pureChecks(pureChecksContext))
                .isInstanceOf(PreCheckException.class)
                .has(responseCode(INVALID_TRANSACTION_BODY));
    }

    // ---- handle ----

    @Test
    @DisplayName("handle throws CLPR_NOT_ENABLED when clpr.enabled=false")
    void handleRejectsWhenDisabled() {
        setupHandleContext(bodyWithEndpoint(), false);
        assertThatThrownBy(() -> subject.handle(handleContext))
                .isInstanceOf(HandleException.class)
                .has(responseCode(CLPR_NOT_ENABLED));
    }

    @Test
    void handleDropsDnsPublicationBeforeOpeningOrJoiningAConstructionWhenDisabled() {
        setupHandleContext(bodyWithEndpoint(DNS_ENDPOINT), true);

        subject.handle(handleContext);

        verifyNoInteractions(constructionStore, manifestStore, rosterStore);
    }

    @ParameterizedTest
    @ValueSource(strings = {"\u0000", "10.0.0.1\u0000", "node_1.svc.cluster.local", "fe80::1%eth0"})
    void handleDropsMalformedHostBeforeOpeningOrJoiningAConstruction(final String host) {
        final var malformed = ENDPOINT.copyBuilder()
                .serviceEndpoint(ENDPOINT.serviceEndpointOrThrow().copyBuilder().ipAddress(host))
                .build();
        // Dropped even when DNS publication is enabled, since peers reject the host either way.
        setupHandleContext(bodyWithEndpoint(malformed), true, true);

        subject.handle(handleContext);

        verifyNoInteractions(constructionStore, manifestStore, rosterStore);
    }

    @ParameterizedTest
    // -1 is the uint32 port 4294967295
    @ValueSource(ints = {0, 65_536, -1})
    @DisplayName("handle drops an endpoint whose port is outside 1..65535")
    void handleDropsPortOutsideRangeBeforeOpeningOrJoiningAConstruction(final int port) {
        setupHandleContext(bodyWithEndpoint(endpointWithPort(port)), true);

        subject.handle(handleContext);

        verifyNoInteractions(constructionStore, manifestStore, rosterStore);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 65_535})
    @DisplayName("handle admits an endpoint whose port is at the edge of 1..65535")
    void handleAdmitsPortAtRangeEdge(final int port) {
        final var endpoint = endpointWithPort(port);
        setupHandleContext(bodyWithEndpoint(endpoint), true);
        given(constructionStore.get()).willReturn(constructionTargeting(PUBLISHER_NODE_ID, PEER_NODE_ID));
        given(constructionStore.admitPublication(eq(PUBLISHER_NODE_ID), any(ClprEndpointPublication.class)))
                .willReturn(true);

        subject.handle(handleContext);

        verify(constructionStore)
                .admitPublication(
                        PUBLISHER_NODE_ID,
                        ClprEndpointPublication.newBuilder().endpoint(endpoint).build());
    }

    @Test
    @DisplayName("handle admits an endpoint without a service endpoint, which has no port")
    void handleAdmitsEndpointWithoutServiceEndpoint() {
        final var endpoint = ENDPOINT.copyBuilder()
                .serviceEndpoint((ClprServiceEndpoint) null)
                .build();
        setupHandleContext(bodyWithEndpoint(endpoint), true);
        given(constructionStore.get()).willReturn(constructionTargeting(PUBLISHER_NODE_ID, PEER_NODE_ID));
        given(constructionStore.admitPublication(eq(PUBLISHER_NODE_ID), any(ClprEndpointPublication.class)))
                .willReturn(true);

        subject.handle(handleContext);

        verify(constructionStore)
                .admitPublication(
                        PUBLISHER_NODE_ID,
                        ClprEndpointPublication.newBuilder().endpoint(endpoint).build());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("C: admits into an active construction")
    void handleAdmitsIntoActiveConstruction(final boolean publishDns) {
        final var endpoint = publishDns ? DNS_ENDPOINT : ENDPOINT;
        setupHandleContext(bodyWithEndpoint(endpoint), true, publishDns);
        given(constructionStore.get()).willReturn(constructionTargeting(PUBLISHER_NODE_ID, PEER_NODE_ID));
        given(constructionStore.admitPublication(eq(PUBLISHER_NODE_ID), any(ClprEndpointPublication.class)))
                .willReturn(true);

        subject.handle(handleContext);

        verify(constructionStore)
                .admitPublication(
                        PUBLISHER_NODE_ID,
                        ClprEndpointPublication.newBuilder().endpoint(endpoint).build());
        verify(constructionStore, never()).put(any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("C: opens a construction when the published endpoint is not already in the manifest")
    void handleOpensConstructionOnDifferingEndpoint(final boolean publishDns) {
        final var endpoint = publishDns ? DNS_ENDPOINT : ENDPOINT;
        setupHandleContext(bodyWithEndpoint(endpoint), true, publishDns);
        given(constructionStore.get()).willReturn(null);
        given(manifestStore.get()).willReturn(manifest(1L)); // genesis seed: empty
        given(rosterStore.getActiveRoster()).willReturn(rosterOf(PUBLISHER_NODE_ID, PEER_NODE_ID));

        subject.handle(handleContext);

        final var captor = ArgumentCaptor.forClass(ClprEndpointManifestConstruction.class);
        verify(constructionStore).put(captor.capture());
        final var opened = captor.getValue();
        assertThat(opened.constructionId()).isEqualTo(2L); // manifest.version() + 1
        assertThat(opened.targetNodeIds()).containsExactly(PUBLISHER_NODE_ID, PEER_NODE_ID);
        assertThat(opened.gatheredPublications()).hasSize(1);
        assertThat(opened.gatheredPublications().getFirst().nodeId()).isEqualTo(PUBLISHER_NODE_ID);
        assertThat(opened.gatheredPublications().getFirst().publicationOrThrow().endpointOrThrow())
                .isEqualTo(endpoint);
    }

    @Test
    @DisplayName("C: does NOT open when the manifest already contains the exact endpoint")
    void handleDoesNotOpenWhenEndpointAlreadyPresent() {
        setupHandleContext(bodyWithEndpoint(), true);
        given(constructionStore.get()).willReturn(null);
        given(manifestStore.get()).willReturn(manifest(3L, ENDPOINT));

        subject.handle(handleContext);

        verify(constructionStore, never()).put(any());
        verify(constructionStore, never()).admitPublication(anyLong(), any());
    }

    @Test
    @DisplayName("C: does NOT open for a publisher outside the active roster")
    void handleDoesNotOpenForNonRosterPublisher() {
        setupHandleContext(bodyWithEndpoint(), true);
        given(constructionStore.get()).willReturn(null);
        given(manifestStore.get()).willReturn(manifest(1L));
        given(rosterStore.getActiveRoster()).willReturn(rosterOf(PEER_NODE_ID)); // publisher 7 not present

        subject.handle(handleContext);

        verify(constructionStore, never()).put(any());
    }

    // ---- the publisher's own address-book entry ----

    @Test
    @DisplayName("a node with account 0.0.1001 can publish its own address and account, and only its own")
    void nodePublishesOnlyItsOwnAddressAndAccount() {
        final var peer = Node.newBuilder()
                .nodeId(PEER_NODE_ID)
                .accountId(PEER_ACCOUNT)
                .serviceEndpoint(ServiceEndpoint.newBuilder()
                        .ipAddressV4(Bytes.wrap(new byte[] {10, 0, 0, 8}))
                        .port(50211)
                        .build())
                .build();
        lenient().when(nodeStore.get(PEER_NODE_ID)).thenReturn(peer);
        final var own = ENDPOINT.copyBuilder()
                .serviceEndpoint(ENDPOINT.serviceEndpointOrThrow().copyBuilder().port(50212))
                .build();
        final var peersAddress = own.copyBuilder()
                .serviceEndpoint(own.serviceEndpointOrThrow().copyBuilder().ipAddress("10.0.0.8"))
                .build();
        final var peersAccount = own.copyBuilder()
                .accountId(AccountID.PROTOBUF.toBytes(PEER_ACCOUNT))
                .build();
        final var noAccount = own.copyBuilder().accountId(Bytes.EMPTY).build();

        // The peer's address, the peer's account, or no account at all is dropped...
        for (final var endpoint : List.of(peersAddress, peersAccount, noAccount)) {
            setupHandleContext(bodyWithEndpoint(endpoint), true);
            subject.handle(handleContext);
        }
        verifyNoInteractions(constructionStore, manifestStore, rosterStore);

        // ...while its own address and account, on any port, opens a construction.
        setupHandleContext(bodyWithEndpoint(own), true);
        given(constructionStore.get()).willReturn(null);
        given(manifestStore.get()).willReturn(manifest(1L));
        given(rosterStore.getActiveRoster()).willReturn(rosterOf(PUBLISHER_NODE_ID, PEER_NODE_ID));

        subject.handle(handleContext);

        final var captor = ArgumentCaptor.forClass(ClprEndpointManifestConstruction.class);
        verify(constructionStore).put(captor.capture());
        assertThat(captor.getValue()
                        .gatheredPublications()
                        .getFirst()
                        .publicationOrThrow()
                        .endpointOrThrow())
                .isEqualTo(own);
    }

    @Test
    @DisplayName("a domain name in the publisher's entry is its own while DNS publication is enabled")
    void ownDomainNameNeedsDnsPublication() {
        setupHandleContext(bodyWithEndpoint(DNS_ENDPOINT), true, true);
        given(constructionStore.get()).willReturn(constructionTargeting(PUBLISHER_NODE_ID));
        given(constructionStore.admitPublication(eq(PUBLISHER_NODE_ID), any(ClprEndpointPublication.class)))
                .willReturn(true);

        subject.handle(handleContext);

        verify(constructionStore).admitPublication(eq(PUBLISHER_NODE_ID), any(ClprEndpointPublication.class));
    }

    @Test
    @DisplayName("a publisher without an address-book entry, or a deleted one, is dropped")
    void publisherWithoutAddressBookEntryIsDropped() {
        setupHandleContext(bodyWithEndpoint(), true);
        given(nodeStore.get(PUBLISHER_NODE_ID)).willReturn(null);
        subject.handle(handleContext);

        given(nodeStore.get(PUBLISHER_NODE_ID))
                .willReturn(PUBLISHER.copyBuilder().deleted(true).build());
        subject.handle(handleContext);

        verifyNoInteractions(constructionStore, manifestStore, rosterStore);
    }

    @Test
    @DisplayName("an endpoint without a service endpoint is checked only for its account")
    void endpointWithoutServiceEndpointIsCheckedForItsAccount() {
        final var endpoint = ENDPOINT.copyBuilder()
                .serviceEndpoint((ClprServiceEndpoint) null)
                .accountId(AccountID.PROTOBUF.toBytes(PEER_ACCOUNT))
                .build();
        setupHandleContext(bodyWithEndpoint(endpoint), true);

        subject.handle(handleContext);

        verifyNoInteractions(constructionStore, manifestStore, rosterStore);
    }

    // ---- helpers ----

    private void setupHandleContext(final TransactionBody body, final boolean enabled) {
        setupHandleContext(body, enabled, false);
    }

    private void setupHandleContext(final TransactionBody body, final boolean enabled, final boolean publishDns) {
        final Configuration config = HederaTestConfigBuilder.create()
                .withValue("clpr.enabled", enabled ? "true" : "false")
                .withValue("clpr.publishDnsEndpoints", Boolean.toString(publishDns))
                .getOrCreateConfig();
        given(handleContext.configuration()).willReturn(config);
        lenient().when(handleContext.body()).thenReturn(body);
        lenient().when(handleContext.creatorInfo()).thenReturn(creatorInfo);
        lenient().when(creatorInfo.nodeId()).thenReturn(PUBLISHER_NODE_ID);
        lenient().when(handleContext.consensusNow()).thenReturn(Instant.parse("2026-07-30T12:00:00Z"));
        lenient().when(handleContext.storeFactory()).thenReturn(storeFactory);
        lenient()
                .when(storeFactory.writableStore(WritableEndpointManifestConstructionStore.class))
                .thenReturn(constructionStore);
        lenient()
                .when(storeFactory.readableStore(ReadableEndpointManifestStore.class))
                .thenReturn(manifestStore);
        lenient().when(storeFactory.readableStore(ReadableRosterStore.class)).thenReturn(rosterStore);
        lenient().when(storeFactory.readableStore(ReadableNodeStore.class)).thenReturn(nodeStore);
        lenient().when(nodeStore.get(PUBLISHER_NODE_ID)).thenReturn(PUBLISHER);
    }

    private static ClprEndpointManifestConstruction constructionTargeting(final long... nodeIds) {
        final var ids = java.util.Arrays.stream(nodeIds).boxed().toList();
        return ClprEndpointManifestConstruction.newBuilder()
                .constructionId(1L)
                .targetNodeIds(ids)
                .gatheredPublications(List.of())
                .build();
    }

    private static ClprEndpointManifest manifest(final long version, final ClprEndpoint... endpoints) {
        return ClprEndpointManifest.newBuilder()
                .version(version)
                .endpoints(List.of(endpoints))
                .build();
    }

    private static Roster rosterOf(final long... nodeIds) {
        final var entries = java.util.Arrays.stream(nodeIds)
                .mapToObj(id -> RosterEntry.newBuilder().nodeId(id).weight(1).build())
                .toList();
        return Roster.newBuilder().rosterEntries(entries).build();
    }

    private static ClprEndpoint endpointWithPort(final int port) {
        return ENDPOINT.copyBuilder()
                .serviceEndpoint(ENDPOINT.serviceEndpointOrThrow().copyBuilder().port(port))
                .build();
    }

    private static TransactionBody bodyWithEndpoint() {
        return bodyWithEndpoint(ENDPOINT);
    }

    private static TransactionBody bodyWithEndpoint(final ClprEndpoint endpoint) {
        return TransactionBody.newBuilder()
                .transactionID(TransactionID.DEFAULT)
                .clprEndpointPublication(ClprEndpointPublicationTransactionBody.newBuilder()
                        .endpoint(endpoint)
                        .build())
                .build();
    }

    private static TransactionBody bodyWithUnsetOneof() {
        return TransactionBody.newBuilder()
                .transactionID(TransactionID.DEFAULT)
                .clprEndpointPublication(
                        ClprEndpointPublicationTransactionBody.newBuilder().build())
                .build();
    }
}
