// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.state;

import static org.hiero.consensus.wiring.framework.schedulers.builders.TaskSchedulerConfiguration.DIRECT_THREADSAFE_CONFIGURATION;
import static org.hiero.consensus.wiring.framework.wires.SolderType.OFFER;

import com.hedera.hapi.platform.event.StateSignatureTransaction;
import com.swirlds.base.time.Time;
import com.swirlds.config.api.Configuration;
import com.swirlds.metrics.api.Metrics;
import com.swirlds.state.StateLifecycleManager;
import com.swirlds.state.merkle.VirtualMapState;
import com.swirlds.virtualmap.VirtualMap;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.List;
import java.util.Queue;
import java.util.function.UnaryOperator;
import org.hiero.base.file.FileSystemManager;
import org.hiero.consensus.adapter.transaction.ScopedSystemTransaction;
import org.hiero.consensus.crypto.PlatformSigner;
import org.hiero.consensus.main.model.ConsensusLayerStatus;
import org.hiero.consensus.main.model.KeysAndCerts;
import org.hiero.consensus.main.model.NodeId;
import org.hiero.consensus.main.model.Round;
import org.hiero.consensus.state.config.StateConfig;
import org.hiero.consensus.state.config.StateWiringConfig;
import org.hiero.consensus.state.hashing.DefaultHashLogger;
import org.hiero.consensus.state.hashing.DefaultStateHasher;
import org.hiero.consensus.state.hashing.HashLogger;
import org.hiero.consensus.state.hashing.StateHasher;
import org.hiero.consensus.state.nexus.LatestCompleteStateNexus;
import org.hiero.consensus.state.persistence.DefaultStateSnapshotManager;
import org.hiero.consensus.state.persistence.StateSnapshotManager;
import org.hiero.consensus.state.saved.StateSavingResult;
import org.hiero.consensus.state.sentinel.DefaultSignedStateSentinel;
import org.hiero.consensus.state.sentinel.SignedStateSentinel;
import org.hiero.consensus.state.signed.DefaultStateGarbageCollector;
import org.hiero.consensus.state.signed.ReservedSignedState;
import org.hiero.consensus.state.signed.SignedState;
import org.hiero.consensus.state.signed.StateGarbageCollector;
import org.hiero.consensus.state.signed.StateWithHashComplexity;
import org.hiero.consensus.state.signing.DefaultStateSignatureCollector;
import org.hiero.consensus.state.signing.DefaultStateSigner;
import org.hiero.consensus.state.signing.SignedStateMetrics;
import org.hiero.consensus.state.signing.StateSignatureCollector;
import org.hiero.consensus.state.signing.StateSigner;
import org.hiero.consensus.state.utils.SignedStateReserver;
import org.hiero.consensus.wiring.framework.component.ComponentWiring;
import org.hiero.consensus.wiring.framework.component.InputWireLabel;
import org.hiero.consensus.wiring.framework.model.WiringModel;
import org.hiero.consensus.wiring.framework.transformers.WireFilter;
import org.hiero.consensus.wiring.framework.transformers.WireTransformer;
import org.hiero.consensus.wiring.framework.wires.input.InputWire;
import org.hiero.consensus.wiring.framework.wires.input.NoInput;
import org.hiero.consensus.wiring.framework.wires.output.OutputWire;

/**
 * Module for signed state management.
 */
public class StateModule {

    private final WireTransformer<Round, Long> roundExtractor;

    private final WireTransformer<ReservedSignedState, ReservedSignedState> stateDispatcher;

    private final ComponentWiring<StateHasher, ReservedSignedState> stateHasherWiring;

    private final ComponentWiring<StateSigner, StateSignatureTransaction> stateSignerWiring;
    private final ComponentWiring<StateSignatureCollector, List<ReservedSignedState>> stateSignatureCollectorWiring;

    private final ComponentWiring<StateSnapshotManager, StateSavingResult> stateSnapshotManagerWiring;

    private final OutputWire<ReservedSignedState> hashedStateOutputWire;

    private final InputWire<StateWithHashComplexity> unhashedStatesInputWire;

    private final InputWire<ReservedSignedState> garbageCollectorRegistrationInputWire;

    private final InputWire<Queue<ScopedSystemTransaction<StateSignatureTransaction>>>
            preconsensusSystemTransactionsInputWire;

    private final InputWire<Queue<ScopedSystemTransaction<StateSignatureTransaction>>>
            postconsensusSystemTranscationsInputWire;

    private final InputWire<ConsensusLayerStatus> consensusLayerStatusInputWire;

    private final InputWire<Long> initialRoundNumInputWire;

    private final OutputWire<Long> oldestMinimumBirthRoundOnDiskOutputWire;

    private final InputWire<NoInput> clearInputWire;

    private final StateSignatureCollector stateSignatureCollector;

    private final LatestCompleteStateNexus latestCompleteStateNexus;

    private final StateGarbageCollector garbageCollector;

    private final OutputWire<NoInput> freezeCompleteOutputWire;

    /**
     * Constructor for {@code TransactionHandlingModule}
     *
     * @param model                    the wiring model
     * @param configuration            the configuration
     * @param metrics                  the metrics system
     * @param time                     the time source
     * @param fileSystemManager        the file system manager
     * @param keysAndCerts             the keys and certs
     * @param mainClassName            the main class name of the application
     * @param selfId                   the ID of this node
     * @param swirldName               the swirld name
     * @param stateLifecycleManager    the state lifecycle manager
     * @param latestCompleteStateNexus the latest complete state nexus
     * @param savedStateController     the saved state controller
     */
    public StateModule(
            @NonNull final WiringModel model,
            @NonNull final Configuration configuration,
            @NonNull final Metrics metrics,
            @NonNull final Time time,
            @NonNull final FileSystemManager fileSystemManager,
            @NonNull final KeysAndCerts keysAndCerts,
            @NonNull final String mainClassName,
            @NonNull final NodeId selfId,
            @NonNull final String swirldName,
            @NonNull final StateLifecycleManager<VirtualMapState, VirtualMap> stateLifecycleManager,
            @NonNull final LatestCompleteStateNexus latestCompleteStateNexus,
            @NonNull final SavedStateController savedStateController) {

        // Set up wiring
        this.roundExtractor =
                new WireTransformer<>(model, "State_RoundExtractor", "consensus round", Round::getRoundNum);
        this.stateDispatcher =
                new WireTransformer<>(model, "ReservedSignedStateDispatcher", "signed state", UnaryOperator.identity());

        final StateWiringConfig wiringConfig = configuration.getConfigData(StateWiringConfig.class);
        this.stateHasherWiring = new ComponentWiring<>(
                model,
                StateHasher.class,
                wiringConfig.stateHasher(),
                data -> data instanceof final StateWithHashComplexity swhc ? swhc.hashComplexity() : 1);
        final ComponentWiring<HashLogger, Void> hashLoggerWiring =
                new ComponentWiring<>(model, HashLogger.class, wiringConfig.hashLogger());
        this.stateSignerWiring = new ComponentWiring<>(model, StateSigner.class, wiringConfig.stateSigner());
        this.stateSignatureCollectorWiring =
                new ComponentWiring<>(model, StateSignatureCollector.class, wiringConfig.stateSignatureCollector());
        this.stateSnapshotManagerWiring =
                new ComponentWiring<>(model, StateSnapshotManager.class, wiringConfig.stateSnapshotManager());
        final ComponentWiring<SavedStateController, StateWithHashComplexity> savedStateControllerWiring =
                new ComponentWiring<>(model, SavedStateController.class, DIRECT_THREADSAFE_CONFIGURATION);
        final ComponentWiring<LatestCompleteStateNexus, Void> latestCompleteStateNexusWiring =
                new ComponentWiring<>(model, LatestCompleteStateNexus.class, DIRECT_THREADSAFE_CONFIGURATION);
        final ComponentWiring<StateGarbageCollector, Void> stateGarbageCollectorWiring =
                new ComponentWiring<>(model, StateGarbageCollector.class, wiringConfig.stateGarbageCollector());
        final ComponentWiring<SignedStateSentinel, Void> signedStateSentinelWiring =
                new ComponentWiring<>(model, SignedStateSentinel.class, wiringConfig.signedStateSentinel());

        // Set up input wires
        unhashedStatesInputWire = savedStateControllerWiring.getInputWire(SavedStateController::markSavedState);
        garbageCollectorRegistrationInputWire =
                stateGarbageCollectorWiring.getInputWire(StateGarbageCollector::registerState);
        preconsensusSystemTransactionsInputWire =
                stateSignatureCollectorWiring.getInputWire(StateSignatureCollector::handlePreconsensusSignatures);
        postconsensusSystemTranscationsInputWire =
                stateSignatureCollectorWiring.getInputWire(StateSignatureCollector::handlePostconsensusSignatures);
        consensusLayerStatusInputWire =
                latestCompleteStateNexusWiring.getInputWire(LatestCompleteStateNexus::updateConsensusLayerStatus);
        initialRoundNumInputWire =
                latestCompleteStateNexusWiring.getInputWire(LatestCompleteStateNexus::updateLatestRoundNum);
        clearInputWire = stateSignatureCollectorWiring.getInputWire(StateSignatureCollector::clear);

        oldestMinimumBirthRoundOnDiskOutputWire = stateSnapshotManagerWiring.getTransformedOutput(
                StateSnapshotManager::extractOldestMinimumBirthRoundOnDisk);

        // Wire components
        roundExtractor
                .getOutputWire()
                .solderTo(latestCompleteStateNexusWiring.getInputWire(LatestCompleteStateNexus::updateLatestRoundNum));

        // Eventually mark unhashed state for storage and forward to StateHasher
        savedStateControllerWiring.getOutputWire().solderTo(stateHasherWiring.getInputWire(StateHasher::hashState));

        // The state hasher needs to pass its data through a transformer.
        hashedStateOutputWire = stateHasherWiring
                .getOutputWire()
                .buildAdvancedTransformer(new SignedStateReserver("postHasher_stateReserver"));
        hashedStateOutputWire.solderTo(stateSignerWiring.getInputWire(StateSigner::signState));

        // The hashed state has to be dispatched to the logger and signature collector.
        hashedStateOutputWire.solderTo(stateDispatcher.getInputWire());
        final OutputWire<ReservedSignedState> dispatcherOutputWire = stateDispatcher
                .getOutputWire()
                .buildAdvancedTransformer(new SignedStateReserver("postDispatcher_stateReserver"));
        dispatcherOutputWire.solderTo(hashLoggerWiring.getInputWire(HashLogger::logHashes));
        dispatcherOutputWire.solderTo(
                stateSignatureCollectorWiring.getInputWire(StateSignatureCollector::addReservedState));

        // Split output of StateSignatureCollector into single ReservedSignedStates.
        final OutputWire<ReservedSignedState> allReservedSignedStatesWire = stateSignatureCollectorWiring
                .getOutputWire()
                .<ReservedSignedState>buildSplitter("reservedStateSplitter", "reserved state lists")
                .buildAdvancedTransformer(new SignedStateReserver("allStatesReserver"));

        // Filter states that need to be saved to disk and pass them to StateSnapshotManager
        final WireFilter<ReservedSignedState> saveToDiskFilter =
                new WireFilter<>(model, "saveToDiskFilter", "states", state -> {
                    if (state.get().isStateToSave()) {
                        return true;
                    }
                    state.close();
                    return false;
                });
        allReservedSignedStatesWire.solderTo(saveToDiskFilter.getInputWire());
        saveToDiskFilter
                .getOutputWire()
                .solderTo(stateSnapshotManagerWiring.getInputWire(StateSnapshotManager::saveStateTask));

        // Filter to complete states only and store in latestCompleteStateNexus
        allReservedSignedStatesWire
                .buildFilter("completeStateFilter", "states", rs -> {
                    if (rs.get().isComplete()) {
                        return true;
                    } else {
                        // close the second reservation on states that are not passed on.
                        rs.close();
                        return false;
                    }
                })
                .solderTo(latestCompleteStateNexusWiring.getInputWire(LatestCompleteStateNexus::setStateIfNewer));

        // Setup heartbeat
        model.buildHeartbeatWire(wiringConfig.stateGarbageCollectorHeartbeatPeriod())
                .solderTo(stateGarbageCollectorWiring.getInputWire(StateGarbageCollector::heartbeat), OFFER);
        model.buildHeartbeatWire(wiringConfig.signedStateSentinelHeartbeatPeriod())
                .solderTo(signedStateSentinelWiring.getInputWire(SignedStateSentinel::checkSignedStates), OFFER);

        // Create and bind components
        final StateHasher stateHasher = new DefaultStateHasher(metrics);
        stateHasherWiring.bind(stateHasher);
        final HashLogger hashLogger = new DefaultHashLogger(configuration);
        hashLoggerWiring.bind(hashLogger);
        final StateSigner stateSigner = new DefaultStateSigner(new PlatformSigner(keysAndCerts));
        stateSignerWiring.bind(stateSigner);
        final SignedStateMetrics signedStateMetrics = new SignedStateMetrics(metrics);
        this.stateSignatureCollector = new DefaultStateSignatureCollector(configuration, signedStateMetrics);
        stateSignatureCollectorWiring.bind(stateSignatureCollector);
        final StateConfig stateConfig = configuration.getConfigData(StateConfig.class);
        final String actualMainClassName = stateConfig.getMainClassName(mainClassName);
        final StateSnapshotManager stateSnapshotManager = new DefaultStateSnapshotManager(
                configuration,
                metrics,
                time,
                fileSystemManager,
                actualMainClassName,
                selfId,
                swirldName,
                stateLifecycleManager);
        stateSnapshotManagerWiring.bind(stateSnapshotManager);
        savedStateControllerWiring.bind(savedStateController);
        this.latestCompleteStateNexus = latestCompleteStateNexus;
        latestCompleteStateNexusWiring.bind(latestCompleteStateNexus);
        this.garbageCollector = new DefaultStateGarbageCollector(metrics);
        stateGarbageCollectorWiring.bind(garbageCollector);
        final SignedStateSentinel signedStateSentinel = new DefaultSignedStateSentinel(configuration);
        signedStateSentinelWiring.bind(signedStateSentinel);

        freezeCompleteOutputWire = stateSnapshotManagerWiring
                .getOutputWire()
                .buildTransformer(
                        "freezeStateToDisk",
                        "freezeStateToDisk",
                        ssr -> ssr != null && ssr.freezeState() ? NoInput.getInstance() : null);
    }

    /**
     * Get the input wire for {@link StateWithHashComplexity}s to handle post-consensus.
     *
     * @return the input wire for the transactions
     */
    @InputWireLabel("state to hash")
    @NonNull
    public InputWire<StateWithHashComplexity> unhashedStatesInputWire() {
        return unhashedStatesInputWire;
    }

    /**
     * Get the input wire for registering states in the garbage collector
     *
     * @return the input wire for registering states
     */
    @InputWireLabel("hashed states")
    @NonNull
    public InputWire<ReservedSignedState> garbageCollectorRegistrationInputWire() {
        return garbageCollectorRegistrationInputWire;
    }

    /**
     * Get the input wire for {@link StateSignatureTransaction}s to handle preconsensus.
     *
     * @return the input wire for the transactions
     */
    @InputWireLabel("preconsensus state signatures")
    @NonNull
    public InputWire<Queue<ScopedSystemTransaction<StateSignatureTransaction>>>
            preconsensusSystemTransactionsInputWire() {
        return preconsensusSystemTransactionsInputWire;
    }

    /**
     * Get the input wire for {@link StateSignatureTransaction}s to handle post-consensus.
     *
     * @return the input wire for the transactions
     */
    @InputWireLabel("post consensus state signatures")
    @NonNull
    public InputWire<Queue<ScopedSystemTransaction<StateSignatureTransaction>>>
            postconsensusSystemTranscationsInputWire() {
        return postconsensusSystemTranscationsInputWire;
    }

    /**
     * Get the input wire for setting the latest {@link ConsensusLayerStatus}.
     *
     * @return the input wire for consensus layer status changes
     */
    @NonNull
    public InputWire<ConsensusLayerStatus> consensusLayerStatusInputWire() {
        return consensusLayerStatusInputWire;
    }

    /**
     * {@link InputWire} for the consensus round received from the {@code Hashgraph} component.
     *
     * @return the {@link InputWire} for the consensus round
     */
    @InputWireLabel("round")
    @NonNull
    public InputWire<Round> roundInputWire() {
        return roundExtractor.getInputWire();
    }

    /**
     * {@link InputWire} for the initial round number.
     *
     * @return the {@link InputWire} for the initial round number
     */
    @InputWireLabel("initial round number")
    @NonNull
    public InputWire<Long> initialRoundNumInputWire() {
        return initialRoundNumInputWire;
    }

    /**
     * Get the output wire for hashed states
     *
     * @return the output wire for hashed states
     */
    @NonNull
    public OutputWire<ReservedSignedState> hashedStateOutputWire() {
        return hashedStateOutputWire;
    }

    /**
     * Get the output wire for state signature transactions
     *
     * @return the output wire for state signature transactions
     */
    @NonNull
    public OutputWire<StateSignatureTransaction> stateSignaturesOutputWire() {
        return stateSignerWiring.getOutputWire();
    }

    /**
     * Get the output wire for the oldest minimum birth round on disk.
     *
     * @return the output wire for the oldest minimum birth round on disk.
     */
    @NonNull
    public OutputWire<Long> oldestMinimumBirthRoundOnDiskOutputWire() {
        return oldestMinimumBirthRoundOnDiskOutputWire;
    }

    /**
     * Get the result of state saving.
     *
     * @return the output wire for the result of state saving.
     */
    @NonNull
    public OutputWire<StateSavingResult> stateSavingResultOutputWire() {
        return stateSnapshotManagerWiring.getOutputWire();
    }

    /**
     * The output wire the signals the freeze state has been written to disk.
     *
     * @return the output wire that signals the freeze state has been written to disk.
     */
    @NonNull
    public OutputWire<NoInput> freezeCompleteOutputWire() {
        return freezeCompleteOutputWire;
    }

    /**
     * Get the input wire for clearing the state module.
     *
     * @return the input wire for clearing the state module.
     */
    public InputWire<NoInput> clearInputWire() {
        return clearInputWire;
    }

    /**
     * Flush the {@code StateModule}.
     */
    public void flush() {
        stateHasherWiring.flush();
        stateSignatureCollectorWiring.flush();
    }

    /**
     * Forward a state to the hash logger.
     *
     * @param signedState the state to forward
     */
    public void sendState(@NonNull final SignedState signedState) {
        final ReservedSignedState stateReservedForHasher = signedState.reserve("logging state hash");

        final boolean offerResult = stateDispatcher.getInputWire().offer(stateReservedForHasher);
        if (!offerResult) {
            stateReservedForHasher.close();
        }
    }

    /**
     * Destroys the module.
     */
    public void destroy() {
        stateSignatureCollector.clear(NoInput.getInstance());
        latestCompleteStateNexus.clear();
        garbageCollector.destroy();
    }
}
