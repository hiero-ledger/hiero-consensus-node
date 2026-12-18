// SPDX-License-Identifier: Apache-2.0
package org.hiero.otter.fixtures.network.simulation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hiero.consensus.model.test.fixtures.roster.RosterWrapperFactory.createEqualWeightRosterWrapper;
import static org.hiero.otter.fixtures.network.BandwidthLimit.UNLIMITED_BANDWIDTH;

import com.swirlds.config.api.Configuration;
import com.swirlds.config.extensions.test.fixtures.TestConfigBuilder;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.assertj.core.data.Percentage;
import org.hiero.base.utility.test.fixtures.Randotron;
import org.hiero.consensus.crypto.DefaultEventHasher;
import org.hiero.consensus.main.model.NodeId;
import org.hiero.consensus.model.event.EventOrigin;
import org.hiero.consensus.model.event.PlatformEvent;
import org.hiero.consensus.model.hashgraph.EventWindow;
import org.hiero.consensus.model.test.fixtures.event.TestingEventBuilder;
import org.hiero.otter.fixtures.internal.network.ConnectionKey;
import org.hiero.otter.fixtures.network.Topology.ConnectionState;
import org.hiero.otter.fixtures.network.simulation.RecordingReceiver.PeerEventWindow;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@DisplayName("SimulatedNetworkConnectivity Test")
class SimulatedNetworkConnectivityTest {

    private static final NodeId NODE_0 = NodeId.of(0);
    private static final NodeId NODE_1 = NodeId.of(1);
    private static final NodeId NODE_2 = NodeId.of(2);

    private static final Instant START = Instant.parse("2024-01-01T00:00:00Z");

    /** One way latency of every connection. A round trip is therefore 200 ms. */
    private static final Duration LATENCY = Duration.ofMillis(100);

    /** The reconnect delay is 5 round trips (1000 ms) varied by up to 20% either way. */
    private static final long MIN_RECONNECT_DELAY_MILLIS = 800;

    private static final long MAX_RECONNECT_DELAY_MILLIS = 1200;

    /** The default configuration, whose production broadcast and sync settings the delivery delays follow. */
    private static final Configuration CONFIGURATION = new TestConfigBuilder().getOrCreateConfig();

    private static final EventWindow WINDOW = new EventWindow(5, 6, 1, 1);

    private SimulatedNetworkConnectivity network;
    private RecordingReceiver node0;
    private RecordingReceiver node1;
    private RecordingReceiver node2;

    /** The millisecond offset of the latest tick. */
    private long now;

    @BeforeEach
    void setUp() {
        createNetwork(0);
    }

    private void createNetwork(final long seed) {
        createNetwork(seed, Echoes.SEND);
    }

    private void createNetwork(final long seed, @NonNull final Echoes echoes) {
        node0 = new RecordingReceiver(NODE_0);
        node1 = new RecordingReceiver(NODE_1);
        node2 = new RecordingReceiver(NODE_2);
        network = new SimulatedNetworkConnectivity(
                new Random(seed),
                START,
                createEqualWeightRosterWrapper(Randotron.create(), 1L, NODE_0, NODE_1, NODE_2),
                List.of(node0, node1, node2),
                echoes,
                CONFIGURATION);
        now = 0;
        network.tick(at(0));
    }

    @Nested
    @DisplayName("setting up the network")
    class Setup {

        @Test
        @DisplayName("the event receivers may be given in any order")
        void eventReceiversMayBeGivenInAnyOrder() {
            node0 = new RecordingReceiver(NODE_0);
            node1 = new RecordingReceiver(NODE_1);
            node2 = new RecordingReceiver(NODE_2);
            network = new SimulatedNetworkConnectivity(
                    new Random(0),
                    START,
                    createEqualWeightRosterWrapper(Randotron.create(), 1L, NODE_0, NODE_1, NODE_2),
                    List.of(node2, node0, node1),
                    Echoes.SEND,
                    CONFIGURATION);
            network.tick(at(0));
            network.setConnections(connections(true));

            submit(NODE_0);
            tickTo(1);
            tickTo(101);
            assertThat(node1.receivedEvents).hasSize(1);
            assertThat(node2.receivedEvents).hasSize(1);
        }

        @Test
        @DisplayName("a node cannot have more than one event receiver")
        void duplicateEventReceiversAreRejected() {
            assertThatThrownBy(() -> new SimulatedNetworkConnectivity(
                            new Random(0),
                            START,
                            createEqualWeightRosterWrapper(Randotron.create(), 1L, NODE_0),
                            List.of(new RecordingReceiver(NODE_0), new RecordingReceiver(NODE_0)),
                            Echoes.SEND,
                            CONFIGURATION))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("every node in the roster must have an event receiver")
        void missingEventReceiversAreRejected() {
            assertThatThrownBy(() -> new SimulatedNetworkConnectivity(
                            new Random(0),
                            START,
                            createEqualWeightRosterWrapper(Randotron.create(), 1L, NODE_0, NODE_1),
                            List.of(new RecordingReceiver(NODE_0)),
                            Echoes.SEND,
                            CONFIGURATION))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("every event receiver must belong to a node in the roster")
        void eventReceiversOutsideTheRosterAreRejected() {
            assertThatThrownBy(() -> new SimulatedNetworkConnectivity(
                            new Random(0),
                            START,
                            createEqualWeightRosterWrapper(Randotron.create(), 1L, NODE_0),
                            List.of(new RecordingReceiver(NODE_0), new RecordingReceiver(NODE_1)),
                            Echoes.SEND,
                            CONFIGURATION))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("connection data must contain every connection or none")
        void incompleteConnectionDataIsRejected() {
            final Map<ConnectionKey, ConnectionState> incomplete = connections(true);
            incomplete.remove(new ConnectionKey(NODE_1, NODE_0));

            assertThatThrownBy(() -> network.setConnections(incomplete)).isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("connection data with a node that is not part of the network is rejected")
        void connectionDataWithUnknownNodeIsRejected() {
            final Map<ConnectionKey, ConnectionState> connections = connections(true);
            connections.remove(new ConnectionKey(NODE_0, NODE_2));
            connections.put(new ConnectionKey(NODE_0, NodeId.of(42)), state(true));

            assertThatThrownBy(() -> network.setConnections(connections))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("not part of the network");
        }
    }

    @Nested
    @DisplayName("links and their reconnect delay")
    class ReconnectDelay {

        @Test
        @DisplayName("the first connections are established and have no reconnect delay")
        void initialConnectionsAreImmediatelyUsable() {
            network.setConnections(connections(true));

            final PlatformEvent event = submit(NODE_0);
            tickTo(1);
            tickTo(101);

            assertThat(node1.receivedEvents).hasSize(1);
            assertThat(node1.receivedEvents.getFirst().getDescriptor()).isEqualTo(event.getDescriptor());
        }

        @Test
        @DisplayName("nothing is delivered on a link before the reconnect delay after it comes up")
        void nothingIsDeliveredBeforeTheReconnectDelay() {
            network.setConnections(connections(true));
            network.setConnections(connections(false));
            tickTo(10);

            network.setConnections(connections(true));
            final long cameUp = now;
            submit(NODE_0);
            tickTo(cameUp + 1);
            tickTo(cameUp + MIN_RECONNECT_DELAY_MILLIS - 1);

            assertThat(node1.receivedEvents).isEmpty();
            assertThat(node1.receivedEventWindows).isEmpty();

            tickTo(cameUp + MAX_RECONNECT_DELAY_MILLIS);

            assertThat(node1.receivedEvents).hasSize(1);
            assertThat(node1.receivedEventWindows).isNotEmpty();
        }

        @Test
        @DisplayName("the delay of one link does not hold up the others")
        void otherLinksAreNotDelayed() {
            network.setConnections(connections(true));
            final Map<ConnectionKey, ConnectionState> oneLinkCut = connections(true);
            cut(oneLinkCut, NODE_0, NODE_1);
            network.setConnections(oneLinkCut);
            tickTo(10);
            network.setConnections(connections(true));

            submit(NODE_0);
            tickTo(11);
            tickTo(120);

            assertThat(node1.receivedEvents).isEmpty();
            assertThat(node2.receivedEvents).hasSize(1);
        }

        @Test
        @DisplayName("nothing gets through if the link goes down again before the delay has passed")
        void linkGoingDownRestartsTheDelay() {
            network.setConnections(connections(true));
            network.setConnections(connections(false));
            tickTo(10);

            network.setConnections(connections(true));
            final long firstUp = now;
            submit(NODE_0);
            tickTo(firstUp + 300);
            network.setConnections(connections(false));
            tickTo(firstUp + 500);
            network.setConnections(connections(true));
            final long secondUp = now;

            // the first delay would have ended here, but the link was down in between
            tickTo(firstUp + MAX_RECONNECT_DELAY_MILLIS);
            tickTo(secondUp + MIN_RECONNECT_DELAY_MILLIS - 1);
            assertThat(node1.receivedEvents).isEmpty();
            assertThat(node1.receivedEventWindows).isEmpty();

            tickTo(secondUp + MAX_RECONNECT_DELAY_MILLIS);
            assertThat(node1.receivedEvents).hasSize(1);
        }

        @Test
        @DisplayName("the reconnect delay is 5 round trips give or take 20%")
        void reconnectDelayIsWithinJitterOfFiveRoundTrips() {
            for (long seed = 0; seed < 20; seed++) {
                createNetwork(seed);
                network.setConnections(connections(true));
                network.setConnections(connections(false));
                tickTo(10);
                network.setConnections(connections(true));
                final long cameUp = now;
                submit(NODE_0);
                tickTo(cameUp + 1);

                tickTo(cameUp + MIN_RECONNECT_DELAY_MILLIS - 1);
                assertThat(node1.receivedEvents).as("seed %d", seed).isEmpty();
                tickTo(cameUp + MAX_RECONNECT_DELAY_MILLIS);
                assertThat(node1.receivedEvents).as("seed %d", seed).hasSize(1);
            }
        }

        @Test
        @DisplayName("a one-way cut stops both directions")
        void oneWayCutStopsBothDirections() {
            final Map<ConnectionKey, ConnectionState> connections = connections(true);
            connections.put(new ConnectionKey(NODE_1, NODE_0), state(false));
            network.setConnections(connections);

            submit(NODE_0);
            submit(NODE_1);
            network.updateEventWindow(NODE_0, WINDOW);
            network.updateEventWindow(NODE_1, WINDOW);
            tickTo(1);
            tickTo(10_000);

            assertThat(node0.receivedEvents).isEmpty();
            assertThat(node1.receivedEvents).isEmpty();
            assertThat(node0.receivedEventWindows).isEmpty();
            assertThat(node1.receivedEventWindows).isEmpty();
            // the link to the third node is unaffected
            assertThat(node2.receivedEvents).hasSize(2);
        }

        @Test
        @DisplayName("peers' latest windows are sent again when a link comes up")
        void windowsAreResentWhenLinkComesUp() {
            network.setConnections(connections(true));
            network.updateEventWindow(NODE_0, WINDOW);
            tickTo(1);
            tickTo(101);
            assertThat(node1.receivedEventWindows).contains(new PeerEventWindow(NODE_0, WINDOW));
            node1.receivedEventWindows.clear();

            network.setConnections(connections(false));
            tickTo(200);
            network.setConnections(connections(true));
            final long cameUp = now;

            tickTo(cameUp + MIN_RECONNECT_DELAY_MILLIS - 1);
            assertThat(node1.receivedEventWindows).isEmpty();
            tickTo(cameUp + MAX_RECONNECT_DELAY_MILLIS);
            assertThat(node1.receivedEventWindows).contains(new PeerEventWindow(NODE_0, WINDOW));
        }
    }

    @Nested
    @DisplayName("when copies arrive")
    class ArrivalTiming {

        @Test
        @DisplayName("an own event on a link in broadcast mode arrives after the link latency")
        void ownEventArrivesAfterLatency() {
            network.setConnections(connections(true));

            final PlatformEvent event = submit(NODE_0);
            tickTo(1);
            tickTo(100);
            assertThat(node1.receivedEvents).isEmpty();
            tickTo(101);

            assertThat(node1.receivedEvents).hasSize(1);
            assertThat(event.getTimeReceived()).isNotNull();
            assertThat(node1.receivedEvents.getFirst().getTimeReceived()).isEqualTo(at(101));
        }

        @Test
        @DisplayName("a delivered copy of an own event has gossip origin, so the receiver validates its signature")
        void deliveredCopyOfOwnEventHasGossipOrigin() {
            network.setConnections(connections(true));

            // the event creator marks its own events as RUNTIME, which skips signature validation on intake
            final PlatformEvent event = new TestingEventBuilder(new Random())
                    .setCreatorId(NODE_0)
                    .setOrigin(EventOrigin.RUNTIME)
                    .build();
            new DefaultEventHasher().hashEvent(event);
            event.setSenderId(NODE_0);
            network.submitEvent(event);
            tickTo(1);
            tickTo(101);

            assertThat(node1.receivedEvents).hasSize(1);
            final PlatformEvent received = node1.receivedEvents.getFirst();
            assertThat(received.getOrigin()).isEqualTo(EventOrigin.GOSSIP);
            assertThat(received.getHash()).isEqualTo(event.getHash());
            assertThat(received.getGossipEvent()).isSameAs(event.getGossipEvent());
        }

        @Test
        @DisplayName("a forwarded copy arrives after hold-back, round trip, half the pause and the latency")
        void forwardedCopyArrivesAfterSyncDelay() {
            network.setConnections(connections(true));

            // only the forwarded copy is submitted: the creator itself is not part of this test
            forward(create(NODE_0), NODE_1);
            tickTo(1);
            // 250 hold-back + 200 round trip + 50 half the pause + 100 latency
            tickTo(600);
            assertThat(forwardedBy(node2, NODE_1)).isEmpty();
            tickTo(601);

            assertThat(forwardedBy(node2, NODE_1)).hasSize(1);
            assertThat(forwardedBy(node2, NODE_1).getFirst().getTimeReceived()).isEqualTo(at(601));
        }

        @Test
        @DisplayName("a link leaves broadcast mode above a 900 ms round trip and returns 30 s after falling below it")
        void broadcastModeFollowsRoundTrip() {
            network.setConnections(uniform(Duration.ofMillis(500), true));

            // no broadcast: no hold-back, 1000 round trip + 2.5 half the pause + 500 latency
            submit(NODE_0);
            tickTo(1);
            tickTo(2000);
            assertThat(node1.receivedEvents.getFirst().getTimeReceived()).isEqualTo(at(1).plusNanos(1_502_500_000L));

            // the round trip falls to 200 ms
            tickTo(10_000);
            network.setConnections(uniform(Duration.ofMillis(100), true));

            // still out of broadcast mode just before the 30 s have passed: 200 round trip + 2.5 + 100 latency
            tickTo(39_990);
            submit(NODE_0);
            tickTo(39_991);
            tickTo(41_000);
            assertThat(node1.receivedEvents.get(1).getTimeReceived())
                    .isEqualTo(at(39_991).plusNanos(302_500_000L));

            // back in broadcast mode: only the latency
            submit(NODE_0);
            tickTo(41_001);
            tickTo(42_000);
            assertThat(node1.receivedEvents.get(2).getTimeReceived()).isEqualTo(at(41_101));
        }
    }

    @Nested
    @DisplayName("only copies that arrive first are sent")
    class OnlyFirstCopies {

        @Test
        @DisplayName("a forwarded copy that cannot arrive before the creator's copy is not sent")
        void laterForwardedCopyIsNotSent() {
            network.setConnections(unevenConnections());

            final PlatformEvent event = submit(NODE_0);
            tickTo(1);
            tickTo(21);
            assertThat(node1.receivedEvents).hasSize(1);
            forward(event, NODE_1);
            tickTo(22);
            tickTo(1000);

            // creator's copy: 1 + 250. forwarded copy would be: 22 + 250 + 240 + 50 + 120
            assertThat(node2.receivedEvents).hasSize(1);
            assertThat(node2.receivedEvents.getFirst().getSenderId()).isEqualTo(NODE_0);
            assertThat(node2.receivedEvents.getFirst().getTimeReceived()).isEqualTo(at(251));
        }

        @Test
        @DisplayName("a forwarded copy that arrives before the creator's copy is sent, and the creator's copy still is")
        void earlierForwardedCopyIsSent() {
            final Map<ConnectionKey, ConnectionState> connections = new HashMap<>();
            setLatency(connections, NODE_0, NODE_1, 20);
            setLatency(connections, NODE_0, NODE_2, 1000);
            setLatency(connections, NODE_1, NODE_2, 120);
            network.setConnections(connections);

            final PlatformEvent event = submit(NODE_0);
            tickTo(1);
            tickTo(21);
            forward(event, NODE_1);
            tickTo(22);
            tickTo(5000);

            // forwarded copy: 22 + 250 + 240 + 50 + 120. creator's copy, not in broadcast mode: 1 + 2000 + 2.5 + 1000
            assertThat(node2.receivedEvents).hasSize(2);
            assertThat(node2.receivedEvents.get(0).getSenderId()).isEqualTo(NODE_1);
            assertThat(node2.receivedEvents.get(0).getTimeReceived()).isEqualTo(at(682));
            assertThat(node2.receivedEvents.get(1).getSenderId()).isEqualTo(NODE_0);
        }

        @Test
        @DisplayName("a forwarded copy that arrives after the one forwarded before it is not sent")
        void laterForwardedCopyAfterForwardedCopyIsNotSent() {
            network.setConnections(connections(true));

            // the creator is not part of this test
            final PlatformEvent event = create(NODE_0);
            forward(event, NODE_1);
            tickTo(1);
            tickTo(1000);
            forward(event, NODE_2);
            tickTo(1001);
            tickTo(3000);

            assertThat(node2.receivedEvents).hasSize(1);
            assertThat(node2.receivedEvents.getFirst().getSenderId()).isEqualTo(NODE_1);
            // node 0 created the event and gets it back as an echo only once, from node 1: node 2's copy arrives later
            assertThat(node0.receivedEvents).hasSize(1);
            assertThat(node0.receivedEvents.getFirst().getSenderId()).isEqualTo(NODE_1);
        }
    }

    @Nested
    @DisplayName("a link goes down")
    class LinkGoesDown {

        @Test
        @DisplayName("what is in flight on a link that goes down is sent again by a node that has it")
        void inFlightEventsAreReroutedWhenLinkGoesDown() {
            network.setConnections(unevenConnections());

            final PlatformEvent event = submit(NODE_0);
            tickTo(1);
            tickTo(21);
            forward(event, NODE_1);
            tickTo(22);
            tickTo(100);
            assertThat(node2.receivedEvents).isEmpty();

            // the creator's copy to node 2 is in flight; the forwarded copy was not sent, as it would arrive later
            final Map<ConnectionKey, ConnectionState> cut = unevenConnections();
            cut(cut, NODE_0, NODE_2);
            network.setConnections(cut);
            tickTo(101);
            tickTo(2000);

            // 100 + 250 hold-back + 240 round trip + 50 half the pause + 120 latency
            assertThat(node2.receivedEvents).hasSize(1);
            assertThat(node2.receivedEvents.getFirst().getSenderId()).isEqualTo(NODE_1);
            assertThat(node2.receivedEvents.getFirst().getTimeReceived()).isEqualTo(at(760));
        }

        @Test
        @DisplayName("what is in flight on a link that goes down is held if no node that has it can send it again")
        void inFlightEventsAreHeldWhenNoOtherNodeHasThem() {
            network.setConnections(unevenConnections());

            submit(NODE_0);
            tickTo(1);
            tickTo(100);

            // only node 0 has the event, and it can reach nobody over a link that is up
            final Map<ConnectionKey, ConnectionState> cut = unevenConnections();
            cut(cut, NODE_0, NODE_2);
            network.setConnections(cut);
            tickTo(101);
            tickTo(3000);
            assertThat(node2.receivedEvents).isEmpty();

            network.setConnections(unevenConnections());
            tickTo(3001);
            tickTo(8000);
            assertThat(node2.receivedEvents).hasSize(1);
            assertThat(node2.receivedEvents.getFirst().getSenderId()).isEqualTo(NODE_0);
        }

        @Test
        @DisplayName("what is in flight on another link than the one that goes down is left alone")
        void otherInFlightEventsAreNotRerouted() {
            network.setConnections(unevenConnections());

            submit(NODE_0);
            tickTo(1);
            tickTo(100);

            final Map<ConnectionKey, ConnectionState> cut = unevenConnections();
            cut(cut, NODE_1, NODE_2);
            network.setConnections(cut);
            tickTo(101);
            tickTo(2000);

            assertThat(node2.receivedEvents).hasSize(1);
            assertThat(node2.receivedEvents.getFirst().getSenderId()).isEqualTo(NODE_0);
            assertThat(node2.receivedEvents.getFirst().getTimeReceived()).isEqualTo(at(251));
        }

        @Test
        @DisplayName("a copy already in flight over a link that is up replaces the one on a link that goes down")
        void copyAlreadyInFlightReplacesTheLostOne() {
            final Map<ConnectionKey, ConnectionState> connections = new HashMap<>();
            setLatency(connections, NODE_0, NODE_1, 20);
            setLatency(connections, NODE_0, NODE_2, 1000);
            setLatency(connections, NODE_1, NODE_2, 120);
            network.setConnections(connections);

            // node 1's forwarded copy to node 2 arrives first, at 682; the creator's own copy is in flight too
            final PlatformEvent event = submit(NODE_0);
            tickTo(1);
            tickTo(21);
            forward(event, NODE_1);
            tickTo(22);
            tickTo(300);

            final Map<ConnectionKey, ConnectionState> cut = new HashMap<>(connections);
            cut(cut, NODE_1, NODE_2);
            network.setConnections(cut);
            tickTo(301);
            tickTo(6000);

            // the creator's own copy, 1 + 2000 + 2.5 + 1000, arrives before any copy node 0 could send again
            assertThat(node2.receivedEvents).hasSize(1);
            assertThat(node2.receivedEvents.getFirst().getSenderId()).isEqualTo(NODE_0);
        }
    }

    @Nested
    @DisplayName("a link comes up")
    class LinkComesUp {

        @Test
        @DisplayName("an event a node lacks is sent to it when its link to a node that has the event comes back")
        void lackedEventIsSentWhenLinkComesBack() {
            final Map<ConnectionKey, ConnectionState> partial = connections(true);
            cut(partial, NODE_0, NODE_2);
            cut(partial, NODE_1, NODE_2);
            network.setConnections(partial);

            // node 0's copy to node 2 is held, and node 1 does not forward the event to node 2 while their link is down
            final PlatformEvent event = submit(NODE_0);
            tickTo(1);
            tickTo(100);
            forward(event, NODE_1);
            tickTo(101);

            // the link of node 1 and node 2 comes back, the one of node 0 and node 2 stays down
            final Map<ConnectionKey, ConnectionState> healed = connections(true);
            cut(healed, NODE_0, NODE_2);
            network.setConnections(healed);
            tickTo(102);
            tickTo(3000);

            assertThat(node2.receivedEvents).hasSize(1);
            assertThat(node2.receivedEvents.getFirst().getSenderId()).isEqualTo(NODE_1);
        }

        @Test
        @DisplayName("a copy held on one of several links that come back together is not sent again over another")
        void heldCopyIsRecordedWhenSeveralLinksComeBack() {
            final Map<ConnectionKey, ConnectionState> partial = connections(true);
            cut(partial, NODE_0, NODE_2);
            cut(partial, NODE_1, NODE_2);
            network.setConnections(partial);

            // node 1's own copy to node 2 is held, and node 0 does not forward the event to node 2 while their link is
            // down
            final PlatformEvent event = submit(NODE_1);
            tickTo(1);
            tickTo(200);
            forward(event, NODE_0);
            tickTo(201);

            // both links of node 2 come back at once; the link of node 0 and node 2 is dealt with first
            network.setConnections(connections(true));
            tickTo(202);
            tickTo(5000);

            assertThat(node2.receivedEvents).hasSize(1);
            assertThat(node2.receivedEvents.getFirst().getSenderId()).isEqualTo(NODE_1);
        }

        @Test
        @DisplayName("of the copies held on links that come back together, the one delivered first is recorded")
        void earliestHeldCopyIsRecordedWhenSeveralLinksComeBack() {
            final Map<ConnectionKey, ConnectionState> connections = new HashMap<>();
            setLatency(connections, NODE_0, NODE_1, 100);
            setLatency(connections, NODE_0, NODE_2, 1000);
            setLatency(connections, NODE_1, NODE_2, 20);
            final Map<ConnectionKey, ConnectionState> partial = new HashMap<>(connections);
            cut(partial, NODE_0, NODE_2);
            network.setConnections(partial);

            // node 0's own copy to node 2 is held; node 1's forwarded copy to node 2 is sent, as the only one scheduled
            final PlatformEvent event = submit(NODE_0);
            tickTo(1);
            tickTo(101);
            forward(event, NODE_1);
            tickTo(102);

            // node 1's copy is held too, as no node with a link to node 2 that is up has the event
            final Map<ConnectionKey, ConnectionState> isolated = new HashMap<>(partial);
            cut(isolated, NODE_1, NODE_2);
            network.setConnections(isolated);
            tickTo(200);

            // Both links come back together. The link of node 0 and node 2 is dealt with first, but has a reconnect
            // delay of 8 to 12 s; the one of node 1 and node 2 is ready after 160 to 240 ms.
            network.setConnections(connections);
            tickTo(201);
            tickTo(1000);
            assertThat(node2.receivedEvents).hasSize(1);
            assertThat(node2.receivedEvents.getFirst().getSenderId()).isEqualTo(NODE_1);

            // node 2 already has the event from node 1, so nothing is sent again when the link to node 0 goes down
            cut(connections, NODE_0, NODE_2);
            network.setConnections(connections);
            tickTo(1001);
            tickTo(5000);
            assertThat(node2.receivedEvents).hasSize(1);
        }

        @Test
        @DisplayName("an event a node lacks is sent to it when its link comes back to a node that has just restarted")
        void lackedEventIsSentWhenLinkComesBackToRestartedNode() {
            final Map<ConnectionKey, ConnectionState> partial = connections(true);
            cut(partial, NODE_0, NODE_2);
            cut(partial, NODE_1, NODE_2);
            network.setConnections(partial);

            // node 0's copy to node 2 is held, and node 1 does not forward the event to node 2 while their link is down
            final PlatformEvent event = submit(NODE_0);
            tickTo(1);
            tickTo(100);
            forward(event, NODE_1);
            tickTo(101);

            // node 1 restarts, and before the next tick its link to node 2 comes back
            network.nodeRestarted(NODE_1);
            final Map<ConnectionKey, ConnectionState> healed = connections(true);
            cut(healed, NODE_0, NODE_2);
            network.setConnections(healed);
            tickTo(102);
            tickTo(3000);

            assertThat(node2.receivedEvents).hasSize(1);
            assertThat(node2.receivedEvents.getFirst().getSenderId()).isEqualTo(NODE_1);
        }
    }

    @Nested
    @DisplayName("a node restarts")
    class NodeRestarts {

        @Test
        @DisplayName("a node restart starts a reconnect delay on every link of the node")
        void restartDelaysAllLinksOfTheNode() {
            network.setConnections(connections(true));
            submit(NODE_0);
            tickTo(1);
            tickTo(200);
            assertThat(node1.receivedEvents).hasSize(1);

            network.nodeRestarted(NODE_1);
            node1.receivedEvents.clear();
            final long restarted = now;
            tickTo(restarted + 1);
            tickTo(restarted + MIN_RECONNECT_DELAY_MILLIS - 1);
            assertThat(node1.receivedEvents).isEmpty();

            tickTo(restarted + MAX_RECONNECT_DELAY_MILLIS);
            assertThat(node1.receivedEvents).hasSize(1);
        }

        @Test
        @DisplayName("what a restarted node has in flight to a peer is sent again by a node that can deliver it sooner")
        void inFlightFromRestartedNodeIsRerouted() {
            network.setConnections(unevenConnections());

            // node 0's own copy to node 2 arrives first, at 251; node 1's forwarded copy would arrive later, so is not
            // sent
            final PlatformEvent event = submit(NODE_0);
            tickTo(1);
            tickTo(21);
            forward(event, NODE_1);
            tickTo(22);
            tickTo(100);

            // the restart holds node 0's copy until the link of node 0 and node 2 has waited out its reconnect delay,
            // 5 round trips of 500 ms
            network.nodeRestarted(NODE_0);
            tickTo(101);
            tickTo(2000);

            // 100 + 250 hold-back + 240 round trip + 50 half the pause + 120 latency
            assertThat(node2.receivedEvents).hasSize(1);
            assertThat(node2.receivedEvents.getFirst().getSenderId()).isEqualTo(NODE_1);
            assertThat(node2.receivedEvents.getFirst().getTimeReceived()).isEqualTo(at(760));

            tickTo(5000);
            assertThat(node2.receivedEvents).hasSize(1);
        }

        @Test
        @DisplayName("a restart does not delay links between the other nodes")
        void restartLeavesOtherLinksAlone() {
            network.setConnections(connections(true));
            network.nodeRestarted(NODE_1);

            submit(NODE_0);
            tickTo(1);
            tickTo(101);

            assertThat(node2.receivedEvents).hasSize(1);
            assertThat(node1.receivedEvents).isEmpty();
        }

        @Test
        @DisplayName("peers' latest windows are sent again to a restarted node")
        void windowsAreResentOnRestart() {
            network.setConnections(connections(true));
            network.updateEventWindow(NODE_0, WINDOW);
            tickTo(1);
            tickTo(101);
            node1.receivedEventWindows.clear();

            network.nodeRestarted(NODE_1);
            final long restarted = now;

            tickTo(restarted + MIN_RECONNECT_DELAY_MILLIS - 1);
            assertThat(node1.receivedEventWindows).isEmpty();
            tickTo(restarted + MAX_RECONNECT_DELAY_MILLIS);
            assertThat(node1.receivedEventWindows).contains(new PeerEventWindow(NODE_0, WINDOW));
        }

        @Test
        @DisplayName("a restarted node is sent the whole event log again")
        void restartedNodeReceivesLogAgain() {
            network.setConnections(connections(true));

            submit(NODE_0);
            submit(NODE_2);
            tickTo(1);
            tickTo(2000);
            assertThat(node1.receivedEvents).hasSize(2);
            assertThat(node2.receivedEvents).hasSize(1);

            network.nodeRestarted(NODE_1);
            tickTo(2001);
            tickTo(6000);

            assertThat(node1.receivedEvents).hasSize(4);
            assertThat(node2.receivedEvents).hasSize(1);
            assertThat(node0.receivedEvents).hasSize(1);
        }

        @Test
        @DisplayName("an event submitted right after a restart reaches the restarted node once")
        void restartedNodeReceivesNewEventsOnce() {
            network.setConnections(connections(true));

            submit(NODE_1);
            tickTo(1);
            tickTo(2000);

            network.nodeRestarted(NODE_1);
            submit(NODE_0);
            tickTo(2001);
            tickTo(6000);

            // Node 1's own event is not resent to it: no other node has submitted it, so no node holds it to send it
            assertThat(node1.receivedEvents).hasSize(1);
            assertThat(node1.receivedEvents.getFirst().getSenderId()).isEqualTo(NODE_0);
        }

        @Test
        @DisplayName("without echoes a restarted node is sent the events of others again, but not its own")
        void restartedNodeDoesNotGetOwnEventsWithoutEchoes() {
            createNetwork(0, Echoes.NOT_SEND);
            network.setConnections(connections(true));

            final PlatformEvent own = submit(NODE_0);
            final PlatformEvent other = submit(NODE_1);
            tickTo(1);
            tickTo(200);
            forward(own, NODE_1);
            tickTo(201);
            tickTo(2000);
            assertThat(node0.receivedEvents).hasSize(1);

            network.nodeRestarted(NODE_0);
            tickTo(2001);
            tickTo(5000);

            // without echoes, a restarted node is not sent its own events again
            assertThat(node0.receivedEvents).hasSize(2);
            assertThat(node0.receivedEvents)
                    .allSatisfy(event -> assertThat(event.getDescriptor()).isEqualTo(other.getDescriptor()));
        }

        @Test
        @DisplayName("an event sent again to a restarted node goes by sync, even from its creator")
        void eventsAreSentAgainBySync() {
            network.setConnections(uniform(Duration.ofMillis(20), true));

            submit(NODE_0);
            tickTo(1);
            tickTo(2000);
            assertThat(node1.receivedEvents).hasSize(1);

            network.nodeRestarted(NODE_1);
            tickTo(2001);
            tickTo(4000);

            // 2001 + 250 hold-back + 40 round trip + 50 half the pause + 20 latency, which is later than the reconnect
            // delay
            assertThat(node1.receivedEvents).hasSize(2);
            assertThat(node1.receivedEvents.get(1).getSenderId()).isEqualTo(NODE_0);
            assertThat(node1.receivedEvents.get(1).getTimeReceived()).isEqualTo(at(2361));
        }
    }

    @Nested
    @DisplayName("echoes")
    class OwnEventCopies {

        @Test
        @DisplayName("with echoes a node is sent forwarded copies of its own event like any other receiver")
        void echoesAreSentLikeOtherForwardedCopies() {
            network.setConnections(connections(true));

            final PlatformEvent event = submit(NODE_0);
            tickTo(1);
            tickTo(200);
            forward(event, NODE_1);
            forward(event, NODE_2);
            tickTo(201);
            tickTo(3000);

            // both forwarded copies would arrive at the same time, so only the one scheduled first is sent
            assertThat(node0.receivedEvents).hasSize(1);
            assertThat(node0.receivedEvents.getFirst().getSenderId()).isNotEqualTo(NODE_0);
        }

        @Test
        @DisplayName("without echoes a node is sent no forwarded copy of its own event")
        void noEchoesAreSent() {
            createNetwork(0, Echoes.NOT_SEND);
            network.setConnections(connections(true));

            final PlatformEvent event = submit(NODE_0);
            tickTo(1);
            tickTo(200);
            forward(event, NODE_1);
            forward(event, NODE_2);
            tickTo(201);
            tickTo(3000);

            assertThat(node0.receivedEvents).isEmpty();
            assertThat(node1.receivedEvents).hasSize(1);
            assertThat(node2.receivedEvents).hasSize(1);
        }
    }

    @Nested
    @DisplayName("submissions")
    class Submissions {

        @Test
        @DisplayName("the sender of an event is the node that submitted it, even if others submit the same instance")
        void senderIsTakenAtSubmission() {
            network.setConnections(connections(true));

            final PlatformEvent event = create(NODE_0);
            event.setSenderId(NODE_2);
            network.submitEvent(event);
            event.setSenderId(NODE_1);
            network.submitEvent(event);
            tickTo(1);
            tickTo(3000);

            assertThat(node1.receivedEvents).hasSize(1);
            assertThat(node1.receivedEvents.getFirst().getSenderId()).isEqualTo(NODE_2);
            assertThat(node2.receivedEvents).hasSize(1);
            assertThat(node2.receivedEvents.getFirst().getSenderId()).isEqualTo(NODE_1);
        }

        @Test
        @DisplayName("an event submitted again by the same node is delivered once")
        void repeatedSubmissionIsIgnored() {
            network.setConnections(connections(true));

            final PlatformEvent event = submit(NODE_0);
            tickTo(1);
            network.submitEvent(event);
            tickTo(2);
            network.submitEvent(event);
            tickTo(2000);

            assertThat(node1.receivedEvents).hasSize(1);
            assertThat(node2.receivedEvents).hasSize(1);
        }

        @ParameterizedTest(name = "seed {0}")
        @ValueSource(longs = {0, 1, 2, 3, 4, 5, 6, 7})
        @DisplayName("every submitting node is scheduled, even for the same event in the same tick")
        void sameEventFromDifferentNodesIsScheduledForEach(final long seed) {
            createNetwork(seed);
            network.setConnections(connections(true));

            final PlatformEvent event = submit(NODE_0);
            forward(event, NODE_1);
            tickTo(1);
            tickTo(2000);

            // Whether node 1's copy to node 2 is sent depends on which submission the seed schedules first, so only
            // the copies that are sent whatever the order are checked: the creator's own copies, and node 1's copy
            // back to the creator, the only one in flight there
            assertThat(forwardedBy(node1, NODE_0)).hasSize(1);
            assertThat(forwardedBy(node2, NODE_0)).hasSize(1);
            assertThat(forwardedBy(node0, NODE_1)).hasSize(1);
            assertThat(node0.receivedEvents).hasSize(1);
            assertThat(node1.receivedEvents).hasSize(1);
        }
    }

    /**
     * Creates an event of a node, without submitting it.
     */
    @NonNull
    private static PlatformEvent create(@NonNull final NodeId creator) {
        final PlatformEvent event =
                new TestingEventBuilder(new Random()).setCreatorId(creator).build();
        new DefaultEventHasher().hashEvent(event);
        return event;
    }

    /**
     * Creates and submits an event from a node.
     */
    @NonNull
    private PlatformEvent submit(@NonNull final NodeId creator) {
        final PlatformEvent event = create(creator);
        event.setSenderId(creator);
        network.submitEvent(event);
        return event;
    }

    /**
     * Connections of which the one from node 0 to node 2 is slow, and the other two fast enough to send an event over
     * node 1 in broadcast mode.
     */
    @NonNull
    private static Map<ConnectionKey, ConnectionState> unevenConnections() {
        final Map<ConnectionKey, ConnectionState> uneven = new HashMap<>();
        setLatency(uneven, NODE_0, NODE_2, 250);
        setLatency(uneven, NODE_0, NODE_1, 20);
        setLatency(uneven, NODE_1, NODE_2, 120);
        return uneven;
    }

    /**
     * Submits a copy of an event as forwarded by a node.
     */
    private void forward(@NonNull final PlatformEvent event, @NonNull final NodeId forwarder) {
        final PlatformEvent copy = event.copyGossipedData();
        copy.setSenderId(forwarder);
        network.submitEvent(copy);
    }

    @NonNull
    private static List<PlatformEvent> forwardedBy(
            @NonNull final RecordingReceiver receiver, @NonNull final NodeId sender) {
        return receiver.receivedEvents.stream()
                .filter(e -> sender.equals(e.getSenderId()))
                .toList();
    }

    private void tickTo(final long millis) {
        now = millis;
        network.tick(at(millis));
    }

    @NonNull
    private static Instant at(final long millis) {
        return START.plusMillis(millis);
    }

    @NonNull
    private static ConnectionState state(final boolean connected) {
        return new ConnectionState(connected, LATENCY, Percentage.withPercentage(0.0), UNLIMITED_BANDWIDTH);
    }

    /**
     * Connections between all three nodes, all of them up or all of them down.
     */
    @NonNull
    private static Map<ConnectionKey, ConnectionState> connections(final boolean connected) {
        final Map<ConnectionKey, ConnectionState> connections = new HashMap<>();
        for (final NodeId sender : new NodeId[] {NODE_0, NODE_1, NODE_2}) {
            for (final NodeId receiver : new NodeId[] {NODE_0, NODE_1, NODE_2}) {
                if (!sender.equals(receiver)) {
                    connections.put(new ConnectionKey(sender, receiver), state(connected));
                }
            }
        }
        return connections;
    }

    /**
     * Connections between all three nodes with the same latency.
     */
    @NonNull
    private static Map<ConnectionKey, ConnectionState> uniform(final Duration latency, final boolean connected) {
        final Map<ConnectionKey, ConnectionState> connections = new HashMap<>();
        for (final NodeId sender : new NodeId[] {NODE_0, NODE_1, NODE_2}) {
            for (final NodeId receiver : new NodeId[] {NODE_0, NODE_1, NODE_2}) {
                if (!sender.equals(receiver)) {
                    connections.put(
                            new ConnectionKey(sender, receiver),
                            new ConnectionState(
                                    connected, latency, Percentage.withPercentage(0.0), UNLIMITED_BANDWIDTH));
                }
            }
        }
        return connections;
    }

    private static void setLatency(
            @NonNull final Map<ConnectionKey, ConnectionState> connections,
            @NonNull final NodeId a,
            @NonNull final NodeId b,
            final long millis) {
        final ConnectionState state = new ConnectionState(
                true, Duration.ofMillis(millis), Percentage.withPercentage(0.0), UNLIMITED_BANDWIDTH);
        connections.put(new ConnectionKey(a, b), state);
        connections.put(new ConnectionKey(b, a), state);
    }

    private static void cut(
            @NonNull final Map<ConnectionKey, ConnectionState> connections,
            @NonNull final NodeId a,
            @NonNull final NodeId b) {
        connections.put(new ConnectionKey(a, b), state(false));
        connections.put(new ConnectionKey(b, a), state(false));
    }
}
