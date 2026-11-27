// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.bdd.suites.contract.gasbaseline;

import static com.hedera.services.bdd.spec.queries.QueryVerbs.getTxnRecord;
import static com.hedera.services.bdd.spec.transactions.TxnUtils.isNotEndOfStakingPeriodRecord;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

import com.google.protobuf.ByteString;
import com.hedera.services.bdd.spec.HapiSpecOperation;
import com.hedera.services.bdd.spec.SpecOperation;
import com.hederahashgraph.api.proto.java.TransactionRecord;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Assertions;

/**
 * Baseline of the records produced by system contract calls, used to prove that the gas used and the records of
 * system contract calls (including calls that run out of gas) do not change.
 *
 * <p>Each baseline is a text snapshot of the parent record and all its child records, with the values that change
 * from run to run masked. Snapshots live in {@code src/main/resources/gas-baseline}.
 *
 * <ul>
 *   <li>By default a snapshot is compared with the checked in baseline.</li>
 *   <li>With the environment variable {@value #RECORD_ENV} set to {@code true}, the snapshot is written instead.
 *   Do this only on code whose behavior is meant to be the new baseline (for example when a gas price is changed on
 *   purpose).</li>
 * </ul>
 */
public final class GasBaseline {
    /** Set to {@code true} to write the snapshots instead of comparing with them. */
    public static final String RECORD_ENV = "GAS_BASELINE_RECORD";

    private static final String RESOURCE_DIR = "gas-baseline";
    private static final String MODULE_RESOURCE_DIR = "src/main/resources/" + RESOURCE_DIR;
    private static final String MODULE_MARKER_DIR = "src/main/resources";
    private static final String MASKED = "<masked>";
    private static final Pattern MASKED_NUMBERS = Pattern.compile("(\\w*(?:seconds|nanos|Num|nonce)): -?\\d+");

    private GasBaseline() {}

    /**
     * When {@code maskOutput} is true, the bytes returned by the call are
     * masked (only their size is kept). Use it for functions whose output differs from run to run, for example an
     * address derived from a generated key or an account number.
     */
    public static HapiSpecOperation snapshotOf(
            final String txnName, final String baselineName, final boolean maskOutput) {
        return getTxnRecord(txnName).andAllChildRecords().exposingAllTo(records -> {
            final var nonEmpty = new ArrayList<TransactionRecord>();
            for (final var record : records) {
                // The query answer can contain an empty placeholder record, and a record of the end of a staking
                // period when the clock of the network crosses its boundary; neither belongs to the call
                if (!TransactionRecord.getDefaultInstance().equals(record) && isNotEndOfStakingPeriodRecord(record)) {
                    nonEmpty.add(record);
                }
            }
            if (nonEmpty.isEmpty()) {
                fail("No record for " + txnName);
            }
            checkAgainstBaseline(baselineName, render(nonEmpty, maskOutput));
        });
    }

    /**
     * Returns the operations for one function: for each gas limit, the call made by {@code callAt} followed by the
     * snapshot of its records, as baseline {@code <baselinePrefix>-<gas>}.
     *
     * @param baselinePrefix the prefix of the baseline names, for example {@code has/hbar-allowance}
     * @param gasLimits the gas limits to call with
     * @param callAt given the name of the transaction and the gas limit, returns the contract call; it must use the
     * name in {@code via()} and must wait for a known status, for example with {@code hasAnyKnownStatus()}
     */
    public static List<SpecOperation> sweep(
            final String baselinePrefix, final long[] gasLimits, final BiFunction<String, Long, SpecOperation> callAt) {
        return sweep(baselinePrefix, gasLimits, false, callAt);
    }

    /** Same as {@link #sweep(String, long[], BiFunction)}, with the option to mask the output of the call. */
    public static List<SpecOperation> sweep(
            final String baselinePrefix,
            final long[] gasLimits,
            final boolean maskOutput,
            final BiFunction<String, Long, SpecOperation> callAt) {
        final var ops = new ArrayList<SpecOperation>();
        for (final long gas : gasLimits) {
            final var name = baselinePrefix + "-" + gas;
            ops.add(callAt.apply(name, gas));
            ops.add(snapshotOf(name, name, maskOutput));
        }
        return ops;
    }

    private static void checkAgainstBaseline(final String baselineName, final String actual) {
        if (isRecording()) {
            write(baselineName, actual);
            return;
        }
        final var expected = read(baselineName);
        if (expected == null) {
            fail("No baseline '" + baselineName + "'; record it with " + RECORD_ENV + "=true on unchanged code");
        }
        if (!expected.equals(actual)) {
            writeActual(baselineName, actual);
        }
        assertEquals(expected, actual, "Record of '" + baselineName + "' differs from its baseline");
    }

    static String render(final List<TransactionRecord> records, final boolean maskOutput) {
        final var sb = new StringBuilder();
        for (int i = 0; i < records.size(); i++) {
            sb.append(i == 0 ? "# parent\n" : "# child " + i + "\n");
            sb.append(MASKED_NUMBERS
                    .matcher(normalized(records.get(i), maskOutput).toString())
                    .replaceAll("$1: " + MASKED));
            sb.append('\n');
        }
        return sb.toString();
    }

    private static TransactionRecord normalized(final TransactionRecord record, final boolean maskOutput) {
        final var builder = record.toBuilder()
                .clearConsensusTimestamp()
                .clearParentConsensusTimestamp()
                .clearTransactionHash()
                .clearTransactionFee()
                .clearReceipt();
        builder.setReceipt(record.getReceipt().toBuilder().clearExchangeRate().clearBlockNumber());
        if (record.hasContractCallResult()) {
            // Keep only the size of the call data, it can contain signatures that differ from run to run
            final var result = record.getContractCallResult();
            final var normalizedResult = result.toBuilder()
                    .setFunctionParameters(ByteString.copyFrom(
                            new byte[result.getFunctionParameters().size()]));
            if (maskOutput) {
                normalizedResult.setContractCallResult(ByteString.copyFrom(
                        new byte[result.getContractCallResult().size()]));
            }
            builder.setContractCallResult(normalizedResult);
        }
        return builder.build();
    }

    private static boolean isRecording() {
        return Boolean.parseBoolean(System.getenv(RECORD_ENV));
    }

    private static String read(final String baselineName) {
        try (final InputStream in =
                GasBaseline.class.getResourceAsStream("/" + RESOURCE_DIR + "/" + baselineName + ".txt")) {
            return in == null ? null : new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void write(final String baselineName, final String content) {
        final var path =
                Objects.requireNonNull(moduleDir()).resolve(MODULE_RESOURCE_DIR).resolve(baselineName + ".txt");
        try {
            Files.createDirectories(path.getParent());
            Files.writeString(path, content, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Writes the differing snapshot to the build directory, so it can be compared with the baseline. */
    private static void writeActual(final String baselineName, final String actual) {
        final var path = Objects.requireNonNull(moduleDir())
                .resolve("build/gas-baseline-actual")
                .resolve(baselineName + ".txt");
        try {
            Files.createDirectories(path.getParent());
            Files.writeString(path, actual, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Path moduleDir() {
        Path dir = Paths.get("").toAbsolutePath();
        while (dir != null) {
            if (Files.isDirectory(dir.resolve(MODULE_MARKER_DIR))) {
                return dir;
            }
            final var inRepoRoot = dir.resolve("hedera-node/test-clients");
            if (Files.isDirectory(inRepoRoot.resolve(MODULE_MARKER_DIR))) {
                return inRepoRoot;
            }
            dir = dir.getParent();
        }
        Assertions.fail("Cannot find the test-clients module directory from "
                + Paths.get("").toAbsolutePath());
        return null;
    }
}
