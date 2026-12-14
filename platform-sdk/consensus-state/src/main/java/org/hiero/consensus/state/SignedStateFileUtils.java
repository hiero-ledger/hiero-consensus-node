// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.state;

import com.hedera.hapi.platform.state.ConsensusSnapshot;
import com.hedera.pbj.runtime.ParseException;
import com.hedera.pbj.runtime.io.stream.ReadableStreamingData;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.file.Path;

/**
 * Utility methods for dealing with signed states on disk.
 */
public final class SignedStateFileUtils {

    public static final String SIGNATURE_SET_FILE_NAME = "signatureSet.pbj";

    public static final String HASH_INFO_FILE_NAME = "hashInfo.txt";

    /**
     * The name of the file that contains the human-readable address book in the saved state
     */
    public static final String ACTIVE_ROSTER_FILE_NAME = "activeRoster.json";

    /**
     * The name of the file that contains the human-readable consensus snapshot in the saved state
     */
    public static final String CONSENSUS_SNAPSHOT_FILE_NAME = "consensusSnapshot.json";

    private SignedStateFileUtils() {}

    /**
     * Get the consensus snapshot from a given directory. If the consensus snapshot cannot be read, throw an exception.
     *
     * @param dir the path to the directory containing the consensus snapshot
     * @return the consensus snapshot
     * @throws IOException if there is an I/O error reading the consensus snapshot
     * @throws ParseException if there is an error parsing the consensus snapshot
     */
    @NonNull
    public static ConsensusSnapshot getConsensusSnapshot(@NonNull final Path dir) throws IOException, ParseException {
        final Path consensusSnapshotFile = dir.resolve(CONSENSUS_SNAPSHOT_FILE_NAME);
        try (final FileInputStream fis = new FileInputStream(consensusSnapshotFile.toFile())) {
            try (final ReadableStreamingData rsd = new ReadableStreamingData(fis)) {
                return ConsensusSnapshot.JSON.parse(rsd);
            }
        }
    }
}
