// SPDX-License-Identifier: Apache-2.0
package com.hedera.statevalidation;

import static com.hedera.statevalidation.analyzer.StateAnalyzer.analyzeKeyToPathValueStorage;
import static com.hedera.statevalidation.analyzer.StateAnalyzer.analyzePathToHashStorage;
import static com.hedera.statevalidation.analyzer.StateAnalyzer.analyzePathToKeyValueStorage;
import static java.util.Objects.requireNonNull;

import com.hedera.statevalidation.report.StateReport;
import com.hedera.statevalidation.util.StateUtils;
import com.swirlds.merkledb.internal.MerkleDbDataSource;
import com.swirlds.state.merkle.VirtualMapState;
import com.swirlds.virtualmap.VirtualMap;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hiero.picocli.CommandLine.Command;
import org.hiero.picocli.CommandLine.Option;
import org.hiero.picocli.CommandLine.ParentCommand;

@Command(name = "analyze", description = "Analyzes the state and generates detailed report.")
public class AnalyzeCommand implements Runnable {

    private static final Logger log = LogManager.getLogger(AnalyzeCommand.class);

    @ParentCommand
    private StateOperatorCommand parent;

    @Option(
            names = {"-p2kv", "--path-to-kv"},
            description = "Analyze path to key-value storage.")
    private boolean analyzePathToKeyValueStorage;

    @Option(
            names = {"-k2p", "--key-to-path"},
            description = "Analyze key to path storage.")
    private boolean analyzeKeyToPathStorage;

    @Option(
            names = {"-p2h", "--path-to-hash"},
            description = "Analyze path to hash storage.")
    private boolean analyzePathToHashStorage;

    private AnalyzeCommand() {}

    @Override
    public void run() {
        parent.initializeStateDir();

        final MerkleDbDataSource vds;

        final VirtualMapState state = StateUtils.getDefaultState();
        final VirtualMap virtualMap = state.getRoot();
        requireNonNull(virtualMap);
        vds = (MerkleDbDataSource) virtualMap.getDataSource();
        requireNonNull(vds);

        final StateReport report = new StateReport();

        // Check flags to pick the branch to run
        boolean anyFlagSet = analyzePathToKeyValueStorage || analyzeKeyToPathStorage || analyzePathToHashStorage;

        // Run all analysis methods if no flags are provided
        if (!anyFlagSet) {
            analyzePathToKeyValueStorage(report, vds);
            analyzeKeyToPathValueStorage(report, vds);
            analyzePathToHashStorage(report, vds);
        } else {
            // Run only the requested validations
            if (analyzePathToKeyValueStorage) {
                analyzePathToKeyValueStorage(report, vds);
            }
            if (analyzeKeyToPathStorage) {
                analyzeKeyToPathValueStorage(report, vds);
            }
            if (analyzePathToHashStorage) {
                analyzePathToHashStorage(report, vds);
            }
        }

        log.info(report);
    }
}
