// SPDX-License-Identifier: Apache-2.0
package com.hedera.statevalidation;

import com.hedera.statevalidation.exporter.DiffExporter;
import com.hedera.statevalidation.util.StateUtils;
import com.swirlds.state.merkle.VirtualMapState;
import java.io.File;
import java.util.List;
import java.util.concurrent.Callable;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hiero.picocli.CommandLine;
import org.hiero.picocli.CommandLine.Command;
import org.hiero.picocli.CommandLine.Option;
import org.hiero.picocli.CommandLine.Parameters;
import org.jspecify.annotations.NonNull;

/**
 * Compares two states and creates files that can be used to diff them.
 */
@Command(name = "diff", description = "Compares two states and creates a diff.")
public class DiffCommand implements Callable<Integer> {

    private static final Logger log = LogManager.getLogger(DiffCommand.class);
    private static final String STATE_1 = "STATE1";
    private static final String STATE_2 = "STATE2";

    @CommandLine.ParentCommand
    private StateOperatorCommand parent;

    @Parameters(index = "0", description = "Second state directory.")
    private File stateDir2;

    @Option(
            names = {"-s", "--service-name"},
            description = "Service name.")
    private String serviceName;

    @Option(
            names = {"-k", "--state-key"},
            description = "State key.")
    private String stateKey;

    @Option(
            names = {"-o", "--out"},
            required = true,
            description = "Resulting diff directory path.")
    private String outputDirStr;

    @Option(
            names = {"-i", "--ignore-field"},
            split = ",",
            description = "Value field(s) to ignore when comparing entries. Entries that differ only in the "
                    + "ignored fields are treated as identical and suppressed from the diff. Repeat the option or "
                    + "provide a comma-separated list to ignore several fields. Paths use dotted notation with an "
                    + "explicit array wildcard, e.g. 'accountId.accountNum', 'transfers[*].amount', 'tokens[*]'. "
                    + "Only value fields are supported.")
    private List<String> ignoreFields;

    @Override
    public Integer call() {
        final File outputDirectory = new File(outputDirStr);
        if (!outputDirectory.exists()) {
            throw new RuntimeException(outputDirectory.getAbsolutePath() + " does not exist");
        }
        log.debug("Initializing the first state...");
        parent.initializeStateDir();
        System.setProperty("tmp.dir", getTmpDir(parent.getStateDir()));
        long start = System.currentTimeMillis();
        final VirtualMapState state1 = StateUtils.getState(STATE_1);
        log.debug("First state has been initialized in {} seconds.", (System.currentTimeMillis() - start) / 1000);

        log.debug("Initializing the second state...");
        System.setProperty("state.dir", stateDir2.getAbsolutePath());
        System.setProperty("tmp.dir", getTmpDir(stateDir2));
        start = System.currentTimeMillis();
        final VirtualMapState state2 = StateUtils.getState(STATE_2);
        log.debug("Second state has been initialized in {} seconds.", (System.currentTimeMillis() - start) / 1000);

        if (ignoreFields != null && !ignoreFields.isEmpty()) {
            log.info("Ignoring value fields during diff: {}", ignoreFields);
        }

        final DiffExporter exporter =
                new DiffExporter(outputDirectory, state1, state2, serviceName, stateKey, ignoreFields);
        return exporter.export();
    }

    private @NonNull String getTmpDir(File parentDir) {
        return parentDir.toPath().resolve("tmp").toFile().getAbsolutePath();
    }
}
