// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.gossip;

import com.hedera.hapi.node.base.SemanticVersion;
import com.swirlds.base.time.Time;
import com.swirlds.config.api.Configuration;
import com.swirlds.metrics.api.Metrics;
import com.swirlds.state.StateLifecycleManager;
import com.swirlds.state.merkle.VirtualMapState;
import com.swirlds.virtualmap.VirtualMap;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.time.Duration;
import java.util.Map;
import java.util.function.Supplier;
import org.hiero.base.concurrent.BlockingResourceProvider;
import org.hiero.consensus.event.IntakeEventCounter;
import org.hiero.consensus.main.model.KeysAndCerts;
import org.hiero.consensus.main.model.NodeId;
import org.hiero.consensus.model.event.PlatformEvent;
import org.hiero.consensus.model.gossip.SyncProgress;
import org.hiero.consensus.model.hashgraph.ConsensusRound;
import org.hiero.consensus.model.hashgraph.EventWindow;
import org.hiero.consensus.model.roster.RosterWrapper;
import org.hiero.consensus.model.status.PlatformStatus;
import org.hiero.consensus.monitoring.FallenBehindMonitor;
import org.hiero.consensus.state.signed.ReservedSignedState;
import org.hiero.consensus.wiring.framework.component.InputWireLabel;
import org.hiero.consensus.wiring.framework.model.WiringModel;
import org.hiero.consensus.wiring.framework.wires.input.InputWire;
import org.hiero.consensus.wiring.framework.wires.input.NoInput;
import org.hiero.consensus.wiring.framework.wires.output.OutputWire;

/**
 * Gossip module interface.
 */
public interface GossipModule {

    /**
     * Initialize the gossip module.
     *
     * @param model the wiring model to use for connecting wires
     * @param configuration the configuration for the gossip module
     * @param metrics the metrics system
     * @param time the time source
     * @param keysAndCerts the keys and certificates of this node
     * @param activeRoster the active roster of nodes in the network
     * @param selfId the ID of this node
     * @param appVersion the application version
     * @param intakeEventCounter the counter for events in the intake pipeline
     * @param latestCompleteState a supplier for the latest complete signed state
     * @param reservedSignedStateResultPromise a promise for the result of reserving a signed state
     * @param fallenBehindMonitor the monitor for detecting if the node has fallen behind
     * @param stateLifecycleManager the manager for the lifecycle of the platform state
     * @param additionalParameters additional parameters for the gossip module
     */
    void initialize(
            @NonNull WiringModel model,
            @NonNull Configuration configuration,
            @NonNull Metrics metrics,
            @NonNull Time time,
            @NonNull KeysAndCerts keysAndCerts,
            @NonNull RosterWrapper activeRoster,
            @NonNull NodeId selfId,
            @NonNull SemanticVersion appVersion,
            @NonNull IntakeEventCounter intakeEventCounter,
            @NonNull Supplier<ReservedSignedState> latestCompleteState,
            @NonNull BlockingResourceProvider<ReservedSignedStateResult> reservedSignedStateResultPromise,
            @NonNull FallenBehindMonitor fallenBehindMonitor,
            @NonNull StateLifecycleManager<VirtualMapState, VirtualMap> stateLifecycleManager,
            @NonNull Map<String, Object> additionalParameters);

    /**
     * {@link OutputWire} for events received through gossip.
     *
     * @return the {@link OutputWire} for the events
     */
    @NonNull
    OutputWire<PlatformEvent> receivedEventOutputWire();

    /**
     * {@link OutputWire} for the average sync lag.
     *
     * @return the {@link OutputWire} for the sync progress
     */
    @NonNull
    OutputWire<SyncProgress> syncProgressOutputWire();

    /**
     * {@link InputWire} for events to be gossiped.
     *
     * @return the {@link InputWire} for events to be gossiped
     */
    @InputWireLabel("events to gossip")
    @NonNull
    InputWire<PlatformEvent> eventToGossipInputWire();

    /**
     * {@link InputWire} for the consensus round received from the {@code Hashgraph} component.
     *
     * @return the {@link InputWire} for the consensus round
     */
    @InputWireLabel("consensus round")
    @NonNull
    InputWire<ConsensusRound> consensusRoundInputWire();

    /**
     * {@link InputWire} for the initial event window.
     *
     * @return the {@link InputWire} for the initial event window
     */
    @InputWireLabel("initial event window")
    @NonNull
    InputWire<EventWindow> initialEventWindowInputWire();

    /**
     * {@link InputWire} for the platform status received from the {@code StatusStateMachine}.
     *
     * @return the {@link InputWire} for the platform status
     */
    @InputWireLabel("PlatformStatus")
    @NonNull
    InputWire<PlatformStatus> platformStatusInputWire();

    /**
     * {@link InputWire} for the health status of the consensus module received from the
     * {@code HealthMonitor}. The health status is represented as a {@link Duration} indicating the
     * time since the system became unhealthy.
     *
     * @return the {@link InputWire} for the health status
     */
    @InputWireLabel("health info")
    @NonNull
    InputWire<Duration> healthStatusInputWire();

    /**
     * {@link InputWire} for control signals to clear internal gossip state.
     *
     * @return the {@link InputWire} for clear signals
     */
    @InputWireLabel("clear")
    @NonNull
    InputWire<NoInput> clearInputWire();

    /**
     * {@link InputWire} for control signals to pause gossiping.
     *
     * @return the {@link InputWire} for pause signals
     */
    @InputWireLabel("pause")
    @NonNull
    InputWire<NoInput> pauseInputWire();

    /**
     * {@link InputWire} for control signals to resume gossiping.
     *
     * @return the {@link InputWire} for resume signals
     */
    @InputWireLabel("resume")
    @NonNull
    InputWire<NoInput> resumeInputWire();

    /**
     * {@link InputWire} for control signals to start gossiping.
     *
     * @return the {@link InputWire} for start signals
     */
    @InputWireLabel("start")
    @NonNull
    InputWire<NoInput> startInputWire();

    /**
     * Flushes the gossip module.
     */
    void flush();

    /**
     * Destroys the module.
     */
    void destroy();
}
