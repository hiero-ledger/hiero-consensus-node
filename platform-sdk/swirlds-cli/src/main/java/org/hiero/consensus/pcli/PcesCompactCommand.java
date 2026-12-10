// SPDX-License-Identifier: Apache-2.0
package org.hiero.consensus.pcli;

import static org.hiero.consensus.constructable.ConstructableRegistration.setupConstructableRegistry;

import java.nio.file.Path;
import org.hiero.consensus.pces.impl.common.PcesUtilities;
import org.hiero.picocli.CommandLine;

@CommandLine.Command(
        name = "compact",
        mixinStandardHelpOptions = true,
        description = "Compact the generational span of all PCES files in a given directory tree.")
@SubcommandOf(PcesCommand.class)
public class PcesCompactCommand extends AbstractCommand {

    private Path rootDirectory;

    @CommandLine.Parameters(description = "The root directory of the PCES files to compact.")
    private void setRootDirectory(final Path rootDirectory) {
        this.rootDirectory = pathMustExist(rootDirectory);
    }

    /**
     * Entry point for program.
     */
    @Override
    public Integer call() {
        setupConstructableRegistry();
        PcesUtilities.compactPreconsensusEventFiles(rootDirectory);
        return 0;
    }
}
