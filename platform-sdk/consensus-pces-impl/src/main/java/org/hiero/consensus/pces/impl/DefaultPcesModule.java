// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.pces.impl;

import static java.util.Objects.requireNonNull;
import static org.hiero.base.CompareTo.isLessThan;
import static org.hiero.consensus.wiring.framework.wires.SolderType.INJECT;

import com.swirlds.base.time.Time;
import com.swirlds.config.api.Configuration;
import com.swirlds.metrics.api.Metrics;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.function.UnaryOperator;
import org.hiero.base.file.FileSystemManager;
import org.hiero.consensus.io.RecycleBin;
import org.hiero.consensus.main.model.NodeId;
import org.hiero.consensus.metrics.statistics.EventPipelineTracker;
import org.hiero.consensus.model.event.PlatformEvent;
import org.hiero.consensus.model.hashgraph.ConsensusRound;
import org.hiero.consensus.model.hashgraph.EventWindow;
import org.hiero.consensus.pces.PcesModule;
import org.hiero.consensus.pces.config.PcesConfig;
import org.hiero.consensus.pces.config.PcesWiringConfig;
import org.hiero.consensus.pces.impl.common.CommonPcesWriter;
import org.hiero.consensus.pces.impl.common.PcesFileManager;
import org.hiero.consensus.pces.impl.common.PcesFileReader;
import org.hiero.consensus.pces.impl.common.PcesFileTracker;
import org.hiero.consensus.pces.impl.common.PcesUtilities;
import org.hiero.consensus.pces.impl.copy.BestEffortPcesFileCopy;
import org.hiero.consensus.pces.impl.replayer.PcesReplayer;
import org.hiero.consensus.pces.impl.replayer.PcesReplayerWiring;
import org.hiero.consensus.pces.impl.writer.DefaultInlinePcesWriter;
import org.hiero.consensus.pces.impl.writer.InlinePcesWriter;
import org.hiero.consensus.status.monitor.StatusMonitorModule;
import org.hiero.consensus.wiring.framework.component.ComponentWiring;
import org.hiero.consensus.wiring.framework.model.WiringModel;
import org.hiero.consensus.wiring.framework.transformers.WireTransformer;
import org.hiero.consensus.wiring.framework.wires.input.InputWire;
import org.hiero.consensus.wiring.framework.wires.output.OutputWire;

/**
 * Default implementation of the {@link PcesModule}.
 */
public class DefaultPcesModule implements PcesModule {

    @Nullable
    private WireTransformer<ConsensusRound, ConsensusRound> consensusRoundDispatcher;

    @Nullable
    private ComponentWiring<InlinePcesWriter, PlatformEvent> pcesWriterWiring;

    @Nullable
    private PcesReplayerWiring pcesReplayerWiring;

    @Nullable
    private CommonPcesWriter commonPcesWriter;

    @Nullable
    private PcesCoordinator pcesCoordinator;

    @Nullable
    private InlinePcesWriter pcesWriter;

    @Nullable
    private InputWire<PlatformEvent> eventsToWriteInputWire;

    @Nullable
    private InputWire<EventWindow> initialEventWindowInputWire;

    @Nullable
    private InputWire<Long> minimumBirthRoundInputWire;

    @Nullable
    private InputWire<Long> discontinuityInputWire;

    /**
     * {@inheritDoc}
     */
    @Override
    public void initialize(
            @NonNull final WiringModel model,
            @NonNull final Configuration configuration,
            @NonNull final Metrics metrics,
            @NonNull final Time time,
            @NonNull final NodeId selfId,
            @NonNull final RecycleBin recycleBin,
            @NonNull final FileSystemManager fileSystemManager,
            final long startingRound,
            @NonNull final Runnable flushPrimaryPipeline,
            @NonNull final StatusMonitorModule statusMonitorModule,
            @NonNull final Runnable signalEndOfPcesReplay,
            @Nullable final EventPipelineTracker pipelineTracker) {
        //noinspection VariableNotUsedInsideIf
        if (pcesWriterWiring != null) {
            throw new IllegalStateException("Already initialized");
        }

        // Set up wired components
        this.consensusRoundDispatcher = new WireTransformer<>(
                model, "Pces_ConsensusRoundDispatcher", "consensus round", UnaryOperator.identity());
        final WireTransformer<ConsensusRound, EventWindow> eventWindowExtractor = new WireTransformer<>(
                model, "Pces_EventWindowExtractor", "consensus round", ConsensusRound::getEventWindow);
        final PcesWiringConfig wiringConfig = configuration.getConfigData(PcesWiringConfig.class);
        this.pcesWriterWiring = new ComponentWiring<>(model, InlinePcesWriter.class, wiringConfig.pcesInlineWriter());
        this.pcesReplayerWiring = PcesReplayerWiring.create(model);

        // Set up input wires
        eventsToWriteInputWire = pcesWriterWiring.getInputWire(InlinePcesWriter::writeEvent);
        initialEventWindowInputWire = pcesWriterWiring.getInputWire(InlinePcesWriter::updateNonAncientEventBoundary);
        minimumBirthRoundInputWire = pcesWriterWiring.getInputWire(InlinePcesWriter::setMinimumBirthRoundToStore);
        discontinuityInputWire = pcesWriterWiring.getInputWire(InlinePcesWriter::registerDiscontinuity);

        // Wire components
        assert initialEventWindowInputWire != null;
        consensusRoundDispatcher.getOutputWire().solderTo(eventWindowExtractor.getInputWire(), INJECT);
        eventWindowExtractor.getOutputWire().solderTo(initialEventWindowInputWire, INJECT);
        pcesReplayerWiring
                .doneStreamingPcesOutputWire()
                .solderTo(pcesWriterWiring.getInputWire(InlinePcesWriter::beginStreamingNewEvents));

        // Wire metrics
        if (pipelineTracker != null) {
            pipelineTracker.registerMetric("pces");
            this.pcesWriterWiring
                    .getOutputWire()
                    .solderForMonitoring(platformEvent -> pipelineTracker.recordEvent("pces", platformEvent));
        }

        // Create and bind components
        final PcesFileTracker initialPcesFiles;
        try {
            final Path databaseDirectory = PcesUtilities.getDatabaseDirectory(configuration, fileSystemManager, selfId);
            final boolean permitGaps =
                    configuration.getConfigData(PcesConfig.class).permitGaps();
            initialPcesFiles = PcesFileReader.readFilesFromDisk(
                    configuration, recycleBin, databaseDirectory, startingRound, permitGaps);
            final PcesFileManager fileManager = new PcesFileManager(
                    configuration, metrics, time, initialPcesFiles, databaseDirectory, startingRound);
            commonPcesWriter = new CommonPcesWriter(configuration, fileManager);
            pcesWriter = new DefaultInlinePcesWriter(configuration, metrics, time, commonPcesWriter, selfId);
            pcesWriterWiring.bind(pcesWriter);
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }

        final Duration replayHealthThreshold =
                configuration.getConfigData(PcesConfig.class).replayHealthThreshold();
        final PcesReplayer pcesReplayer = new PcesReplayer(
                configuration,
                time,
                pcesReplayerWiring.eventOutput(),
                flushPrimaryPipeline,
                () -> isLessThan(model.getUnhealthyDuration(), replayHealthThreshold));
        pcesReplayerWiring.bind(pcesReplayer);

        this.pcesCoordinator = new PcesCoordinator(
                time, initialPcesFiles, pcesReplayerWiring, statusMonitorModule, signalEndOfPcesReplay);

        consensusRoundDispatcher
                .getOutputWire()
                .solderTo("PcesReplayer", "consensus round", pcesReplayer::setLatestConsensusRound);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void replayPcesEvents(final long pcesReplayLowerBound, final long startingRound) {
        requireNonNull(pcesCoordinator, "Not initialized").replayPcesEvents(pcesReplayLowerBound, startingRound);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    @NonNull
    public OutputWire<PlatformEvent> pcesEventsToReplay() {
        return requireNonNull(pcesReplayerWiring, "Not initialized").eventOutput();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    @NonNull
    public InputWire<PlatformEvent> eventsToWriteInputWire() {
        return requireNonNull(eventsToWriteInputWire, "Not initialized");
    }

    /**
     * {@inheritDoc}
     */
    @Override
    @NonNull
    public OutputWire<PlatformEvent> writtenEventsOutputWire() {
        return requireNonNull(pcesWriterWiring, "Not initialized").getOutputWire();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    @NonNull
    public InputWire<ConsensusRound> consensusRoundInputWire() {
        return requireNonNull(consensusRoundDispatcher, "Not initialized").getInputWire();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    @NonNull
    public InputWire<EventWindow> initialEventWindowInputWire() {
        return requireNonNull(initialEventWindowInputWire, "Not initialized");
    }

    /**
     * {@inheritDoc}
     */
    @Override
    @NonNull
    public InputWire<Long> minimumBirthRoundInputWire() {
        return requireNonNull(minimumBirthRoundInputWire, "Not initialized");
    }

    /**
     * {@inheritDoc}
     */
    @Override
    @NonNull
    public InputWire<Long> discontinuityInputWire() {
        return requireNonNull(discontinuityInputWire, "Not initialized");
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void flush() {
        requireNonNull(pcesWriterWiring, "Not initialized").flush();
        // After the wiring flush, all writeEvent() calls have completed.
        // Sync the current file to ensure data is durable on disk.
        requireNonNull(commonPcesWriter, "Not initialized").syncCurrentFile();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void copyPcesFilesRetryOnFailure(
            @NonNull final Configuration configuration,
            @NonNull final NodeId selfId,
            @NonNull final FileSystemManager fileSystemManager,
            @NonNull final Path destinationDirectory,
            final long lowerBound,
            final long round) {
        requireNonNull(fileSystemManager, "Not initialized");
        BestEffortPcesFileCopy.copyPcesFilesRetryOnFailure(
                configuration, selfId, destinationDirectory, fileSystemManager, lowerBound, round);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void destroy() {
        if (pcesWriter != null) {
            pcesWriter.destroy();
        }
    }
}
