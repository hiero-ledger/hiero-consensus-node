// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.state;

import static com.swirlds.logging.legacy.LogMarker.EXCEPTION;
import static com.swirlds.logging.legacy.LogMarker.STATE_TO_DISK;
import static java.util.Objects.requireNonNull;
import static org.hiero.base.file.FileUtils.executeAndRename;
import static org.hiero.consensus.platformstate.PlatformStateUtils.ancientThresholdOf;
import static org.hiero.consensus.platformstate.PlatformStateUtils.getInfoString;
import static org.hiero.consensus.state.SignedStateFileUtils.ACTIVE_ROSTER_FILE_NAME;
import static org.hiero.consensus.state.SignedStateFileUtils.HASH_INFO_FILE_NAME;
import static org.hiero.consensus.state.SignedStateFileUtils.SIGNATURE_SET_FILE_NAME;

import com.hedera.hapi.node.state.roster.Roster;
import com.hedera.hapi.platform.state.ConsensusSnapshot;
import com.hedera.pbj.runtime.io.stream.WritableStreamingData;
import com.swirlds.config.api.Configuration;
import com.swirlds.logging.legacy.payload.StateSavedToDiskPayload;
import com.swirlds.state.StateLifecycleManager;
import com.swirlds.state.merkle.VirtualMapState;
import com.swirlds.virtualmap.VirtualMap;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.io.BufferedWriter;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hiero.base.crypto.Mnemonics;
import org.hiero.base.file.FileSystemManager;
import org.hiero.consensus.main.model.NodeId;
import org.hiero.consensus.pces.PcesModule;
import org.hiero.consensus.pces.impl.DefaultPcesModule;
import org.hiero.consensus.platformstate.PlatformStateUtils;
import org.hiero.consensus.state.saved.SavedStateMetadata;
import org.hiero.consensus.state.signed.ReservedSignedState;
import org.hiero.consensus.state.signed.SignedState;
import org.hiero.consensus.state.snapshot.StateToDiskReason;

/**
 * Utility methods for writing a signed state to disk.
 */
public final class SignedStateFileWriterUtils {

    private static final Logger logger = LogManager.getLogger(SignedStateFileWriterUtils.class);

    private static final String SETTING_USED_FILENAME = "settingsUsed.txt";

    private SignedStateFileWriterUtils() {}

    /**
     * Write a file that contains information about the hash of the state. A useful nugget of information for when a
     * human needs to decide what is contained within a signed state file. If the file already exists in the given
     * directory then it is overwritten.
     *
     * @param directory the directory where the state is being written
     * @param state     the state that is being written
     */
    public static void writeHashInfoFile(@NonNull final Path directory, @NonNull final VirtualMapState state)
            throws IOException {
        final String platformInfo = getInfoString(state);

        logger.info(STATE_TO_DISK.getMarker(), """
                Information for state written to disk:
                {}""", platformInfo);

        final Path hashInfoFile = directory.resolve(HASH_INFO_FILE_NAME);

        final String hashInfo = Mnemonics.generateMnemonic(state.getHash());
        try (final BufferedWriter writer = new BufferedWriter(new FileWriter(hashInfoFile.toFile()))) {
            // even though hash info template content is not required, it's there to preserve backwards compatibility of
            // the file format
            writer.write(String.format(PlatformStateUtils.HASH_INFO_TEMPLATE, hashInfo));
        }
    }

    /**
     * Write the signed state metadata file
     *
     * @param selfId      the id of the platform
     * @param directory   the directory to write to
     * @param signedState the signed state being written
     */
    private static void writeMetadataFile(
            @Nullable final NodeId selfId, @NonNull final Path directory, @NonNull final SignedState signedState)
            throws IOException {
        requireNonNull(directory, "directory must not be null");
        requireNonNull(signedState, "signedState must not be null");

        final Path metadataFile = directory.resolve(SavedStateMetadata.FILE_NAME);

        SavedStateMetadata.create(signedState, selfId, Instant.now()).write(metadataFile);
    }

    /**
     * Write the signature set file.
     *
     * @param directory   the directory to write to
     * @param signedState the signature set file
     */
    public static void writeSignatureSetFile(final @NonNull Path directory, final @NonNull SignedState signedState)
            throws IOException {
        final Path sigSetFile = directory.resolve(SIGNATURE_SET_FILE_NAME);
        try (final FileOutputStream fos = new FileOutputStream(sigSetFile.toFile());
                final WritableStreamingData out = new WritableStreamingData(fos)) {
            signedState.getSigSet().serialize(out);
        }
    }

    /**
     * Write all files that belong in the signed state directory into a directory. The state snapshot is created
     * synchronously.
     * <p>
     * This includes signature files, hash info, metadata, roster, settings, the state snapshot itself, and PCES files.
     * <p>
     * <b>Reservation contract:</b> The caller must hold the reservation for the duration of this call, and keeps
     * ownership of it. This method doesn't release it.
     * <p>
     * <b>Snapshot before PCES copy:</b> PCES copying must happen only after the state snapshot has completed.
     * The copy logic performs a best-effort filesystem scan and does not coordinate with the PCES writer.
     * Recent PCES data may still be buffered or otherwise not yet visible to that scan. Keeping the snapshot
     * write before the PCES scan provides the ordering and I/O activity needed in practice for recent PCES
     * files to be discoverable. Moving the PCES scan earlier can produce a saved state with no copied PCES
     * files. Do not reorder this unless PCES copying is changed to explicitly coordinate with, or sync
     * with the PCES writer.
     *
     * @param configuration         the platform configuration
     * @param fileSystemManager     the file system manager
     * @param selfId                the id of the platform
     * @param directory             the directory where all files should be placed
     * @param reservedSignedState   the reserved state to write. The caller keeps ownership of the reservation
     * @param stateLifecycleManager the state lifecycle manager
     * @throws IOException if the files or the snapshot can't be written
     */
    public static void writeSignedStateFilesToDirectory(
            @NonNull final Configuration configuration,
            @NonNull final FileSystemManager fileSystemManager,
            @Nullable final NodeId selfId,
            @NonNull final Path directory,
            @NonNull final ReservedSignedState reservedSignedState,
            @NonNull final StateLifecycleManager<VirtualMapState, VirtualMap> stateLifecycleManager)
            throws IOException {
        requireNonNull(directory);
        requireNonNull(reservedSignedState);
        requireNonNull(stateLifecycleManager);

        final SignedState signedState = reservedSignedState.get();
        final long pcesLowerBound = ancientThresholdOf(signedState.getState());
        writeSnapshotSupplementalFiles(selfId, directory, signedState, configuration);
        stateLifecycleManager.createSnapshot(signedState.getState(), directory);
        copyPcesFiles(selfId, directory, configuration, fileSystemManager, pcesLowerBound, signedState.getRound());
    }

    /**
     * Write supplemental files for a state snapshot.
     *
     * @param selfId        the id of the platform
     * @param directory     the directory to write to
     * @param signedState   the signed state being written
     * @param configuration the platform configuration
     */
    static void writeSnapshotSupplementalFiles(
            @Nullable final NodeId selfId,
            @NonNull final Path directory,
            @NonNull final SignedState signedState,
            @NonNull final Configuration configuration)
            throws IOException {
        writeSignatureSetFile(directory, signedState);
        writeHashInfoFile(directory, signedState.getState());
        writeMetadataFile(selfId, directory, signedState);
        writeConsensusSnapshotFile(directory, signedState);
        final Roster activeRoster = signedState.getRoster();
        writeRosterFile(directory, activeRoster);
        writeSettingsUsed(directory, configuration);
    }

    /**
     * Copy PCES files for a state snapshot.
     *
     * @param selfId        the id of the platform
     * @param directory     the directory to write to
     * @param configuration the platform configuration
     * @param fileSystemManager the file system manager
     * @param lowerBound    the lower bound of events that are non-ancient with respect to the saved state
     * @param round         the round of the saved state
     */
    static void copyPcesFiles(
            @Nullable final NodeId selfId,
            @NonNull final Path directory,
            @NonNull final Configuration configuration,
            @NonNull final FileSystemManager fileSystemManager,
            final long lowerBound,
            final long round) {
        if (selfId == null) {
            return;
        }

        // This is a temporary measure that allows us to move this functionality into the consensus module
        // with the minimal amount of refactoring. The whole approach has to be revisited (issue #23415).
        final PcesModule pcesModule = new DefaultPcesModule();
        pcesModule.copyPcesFilesRetryOnFailure(configuration, selfId, fileSystemManager, directory, lowerBound, round);
    }

    /**
     * Write the consensus snapshot file. This is a JSON file that contains a human-readable summary of the state of
     * consensus at the time the signed state was created. It is useful for debugging and replaying PCES files on top of
     * the state snapshot.
     *
     * @param directory   the directory to write to
     * @param signedState the signed state being written
     */
    private static void writeConsensusSnapshotFile(
            @NonNull final Path directory, @NonNull final SignedState signedState) {
        final Path consensusSnapshotFile = directory.resolve(SignedStateFileUtils.CONSENSUS_SNAPSHOT_FILE_NAME);
        final ConsensusSnapshot snapshot = PlatformStateUtils.consensusSnapshotOf(signedState.getState());
        if (snapshot == null) {
            logger.error(
                    EXCEPTION.getMarker(),
                    "No consensus snapshot found in state for round {}.",
                    signedState.getRound());
            return;
        }
        try (final BufferedWriter writer = new BufferedWriter(new FileWriter(consensusSnapshotFile.toFile()))) {
            writer.write(ConsensusSnapshot.JSON.toJSON(snapshot));
        } catch (final IOException e) {
            logger.error(
                    EXCEPTION.getMarker(),
                    "Failed to write consensus snapshot file to disk at {}",
                    consensusSnapshotFile,
                    e);
        }
    }

    /**
     * Write the state's roster in human-readable form.
     *
     * @param directory the directory to write to
     * @param roster    the roster to write
     */
    private static void writeRosterFile(@NonNull final Path directory, @NonNull final Roster roster)
            throws IOException {
        final Path rosterFile = directory.resolve(ACTIVE_ROSTER_FILE_NAME);

        try (final BufferedWriter writer = new BufferedWriter(new FileWriter(rosterFile.toFile()))) {
            writer.write(Roster.JSON.toJSON(roster));
        }
    }

    /**
     * Write all the settings to the file settingsUsed.txt, some of which might have been changed by settings.txt.
     *
     * @param directory the directory to write to
     */
    public static void writeSettingsUsed(@NonNull final Path directory, @NonNull final Configuration configuration) {
        requireNonNull(directory);
        requireNonNull(configuration);

        try (final BufferedWriter writer = Files.newBufferedWriter(directory.resolve(SETTING_USED_FILENAME))) {
            final StringBuilder stringBuilder = new StringBuilder();
            generateSettingsUsed(stringBuilder, configuration);
            writer.write(stringBuilder.toString());

            writer.flush();
        } catch (final IOException e) {
            logger.error(EXCEPTION.getMarker(), "Error in writing to settingsUsed.txt", e);
        }
    }

    /**
     * Generate the settings used, some of which might have been changed by settings.txt.
     *
     * @param stringBuilder the string builder to write to
     * @param configuration the configuration to use
     */
    private static void generateSettingsUsed(
            @NonNull final StringBuilder stringBuilder, @NonNull final Configuration configuration) {
        requireNonNull(stringBuilder);
        requireNonNull(configuration);

        stringBuilder.append("------------- Configuration Overrides -------------");
        stringBuilder.append(System.lineSeparator());
        stringBuilder.append(System.lineSeparator());

        final Set<String> propertyNames =
                configuration.getPropertyNames().collect(Collectors.toCollection(TreeSet::new));
        for (final String propertyName : propertyNames) {
            if (configuration.isListValue(propertyName)) {
                final String value =
                        Objects.requireNonNullElse(configuration.getValues(propertyName), List.of()).stream()
                                .map(Object::toString)
                                .collect(Collectors.joining(", "));
                stringBuilder.append(String.format("%s, %s%n", propertyName, value));
            } else {
                stringBuilder.append(String.format("%s, %s%n", propertyName, configuration.getValue(propertyName)));
            }
        }
    }

    /**
     * Writes a signed state to a new directory, creating the state snapshot synchronously. Also writes auxiliary files
     * such as "settingsUsed.txt". The files are written to a temporary directory, which is then moved to
     * {@code savedStateDirectory}, so that directory only exists once it is complete.
     * <p>
     * <b>Reservation contract:</b> The caller must hold the reservation for the duration of this call, and keeps
     * ownership of it. This method doesn't release it. To let a periodic snapshot be created asynchronously, the
     * owner of the reservation uses {@link WriteStateTask} instead.
     *
     * @param configuration         the platform configuration
     * @param fileSystemManager     the file system manager
     * @param selfId                the id of the platform
     * @param savedStateDirectory   the directory where the state will be stored, which must not exist yet
     * @param stateToDiskReason     the reason the state is being written to disk
     * @param reservedSignedState   the reserved state to write. The caller keeps ownership of the reservation
     * @param stateLifecycleManager the state lifecycle manager
     * @throws IOException if the state can't be written
     */
    public static void writeSignedStateToDisk(
            @NonNull final Configuration configuration,
            @NonNull final FileSystemManager fileSystemManager,
            @Nullable final NodeId selfId,
            @NonNull final Path savedStateDirectory,
            @Nullable final StateToDiskReason stateToDiskReason,
            @NonNull final ReservedSignedState reservedSignedState,
            @NonNull final StateLifecycleManager<VirtualMapState, VirtualMap> stateLifecycleManager)
            throws IOException {

        requireNonNull(reservedSignedState);
        requireNonNull(savedStateDirectory);
        requireNonNull(stateLifecycleManager);

        final SignedState signedState = reservedSignedState.get();
        final long round = signedState.getRound();
        final String reason = stateToDiskReason == null ? "UNKNOWN" : stateToDiskReason.toString();

        try {
            logger.info(
                    STATE_TO_DISK.getMarker(),
                    "Started writing round {} state to disk. Reason: {}, directory: {}",
                    round,
                    reason,
                    savedStateDirectory);

            executeAndRename(
                    savedStateDirectory,
                    fileSystemManager.resolveNewTemp(),
                    directory -> writeSignedStateFilesToDirectory(
                            configuration,
                            fileSystemManager,
                            selfId,
                            directory,
                            reservedSignedState,
                            stateLifecycleManager));

            logger.info(
                    STATE_TO_DISK.getMarker(),
                    () -> new StateSavedToDiskPayload(round, signedState.isFreezeState(), reason, savedStateDirectory)
                            .toString());
        } catch (final Throwable e) {
            logger.error(
                    EXCEPTION.getMarker(), "Exception when writing the signed state for round {} to disk:", round, e);
            throw e;
        }
    }
}
