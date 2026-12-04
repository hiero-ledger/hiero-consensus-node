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
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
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

    /**
     * Enough gas for a system contract call to succeed. Together with one gas limit just below what the system
     * contract needs, it gives the two cases of each function: the system contract runs out of gas, and the call
     * succeeds.
     */
    public static final long ENOUGH_GAS = 2_000_000L;

    private static final String RESOURCE_DIR = "gas-baseline";
    private static final String MODULE_RESOURCE_DIR = "src/main/resources/" + RESOURCE_DIR;
    private static final String MODULE_MARKER_DIR = "src/main/resources";
    private static final String MASKED = "<masked>";
    private static final Pattern MASKED_NUMBERS = Pattern.compile("(\\w*(?:seconds|nanos|Num|nonce)): -?\\d+");
    /**
     * The shard and realm of an entity id. They are left out of the text when zero (the embedded network), and set
     * on a subprocess network (for example 11 and 12 in CI), so their lines are removed to keep one baseline for both.
     */
    private static final Pattern SHARD_AND_REALM_LINES = Pattern.compile("(?m)^\\s*(?:shardNum|realmNum): -?\\d+\\n");

    /** Values of a snapshot that differ from run to run for some functions, and can be masked. */
    public enum Mask {
        /**
         * The bytes returned by the call and the pseudorandom bytes of the record (only their size is kept), for
         * example an address derived from a key, or a random number.
         */
        OUTPUT,
        /**
         * The bytes returned by the call and their size (replaced with {@code <masked>}), for results whose size
         * depends on the network: the token infos hold the ledger id, which a network with TSS (a subprocess network)
         * sets from its history proof, and the embedded network from the configuration.
         */
        OUTPUT_SIZE,
        /**
         * <p>The intrinsic gas of a transaction charges 4 gas for each zero byte of call data and 16 for each non-zero
         * one, so an entity number that changes from run to run changes the parent gas used. This does not weaken the
         * baseline: the parent gas used is the intrinsic gas, the gas of the calling contract and the gas of the
         * system contract, and the last one is the gas used of the child record, which is kept. Functions without
         * entity numbers in the call data keep the parent gas used.
         */
        CALL_DATA_GAS,
        /**
         * The logs of the call (only their number and the sizes of their topics and data are kept), and the bloom
         * filter of the call: they hold the numbers of entities, for example the token and the spender of an approval
         * event.
         */
        LOGS
    }

    private GasBaseline() {}

    /**
     * Returns the operation that queries the parent record of the transaction {@code txnName} and all its child
     * records, and compares their snapshot with the baseline {@code baselineName} (or writes it, see
     * {@link #RECORD_ENV}). The empty placeholder record and the staking period records are left out.
     *
     * @param txnName the name given to the transaction with {@code via()}
     * @param baselineName the name of the baseline, relative to {@code src/main/resources/gas-baseline}
     * @param masks the values that differ from run to run for the function and are masked in the snapshot, see
     * {@link Mask}; none by default
     */
    public static HapiSpecOperation snapshotOf(final String txnName, final String baselineName, final Mask... masks) {
        final Set<Mask> masked = masks.length == 0 ? EnumSet.noneOf(Mask.class) : EnumSet.copyOf(List.of(masks));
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
            checkAgainstBaseline(baselineName, render(nonEmpty, masked));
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
        return sweep(baselinePrefix, gasLimits, new Mask[0], callAt);
    }

    /** Same as {@link #sweep(String, long[], BiFunction)}, with the given values masked, see {@link #masking}. */
    public static List<SpecOperation> sweep(
            final String baselinePrefix,
            final long[] gasLimits,
            final Mask[] masks,
            final BiFunction<String, Long, SpecOperation> callAt) {
        final var ops = new ArrayList<SpecOperation>();
        for (final long gas : gasLimits) {
            final var name = baselinePrefix + "-" + gas;
            ops.add(callAt.apply(name, gas));
            ops.add(snapshotOf(name, name, masks));
        }
        return ops;
    }

    /** Returns the values to mask in a snapshot. */
    public static Mask[] masking(final Mask... masks) {
        return masks;
    }

    /** Returns the setup operations followed by the case operations, as the array {@code hapiTest} takes. */
    public static SpecOperation[] withOps(final List<SpecOperation> setup, final List<SpecOperation> cases) {
        final var all = new ArrayList<>(setup);
        all.addAll(cases);
        return all.toArray(SpecOperation[]::new);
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

    static String render(final List<TransactionRecord> records, final Set<Mask> masks) {
        final var sb = new StringBuilder();
        for (int i = 0; i < records.size(); i++) {
            sb.append(i == 0 ? "# parent\n" : "# child " + i + "\n");
            final var text = SHARD_AND_REALM_LINES
                    .matcher(normalized(records.get(i), i == 0, masks).toString())
                    .replaceAll("");
            sb.append(MASKED_NUMBERS.matcher(text).replaceAll("$1: " + MASKED));
            sb.append('\n');
        }
        return sb.toString();
    }

    private static TransactionRecord normalized(
            final TransactionRecord record, final boolean isParent, final Set<Mask> masks) {
        final var builder = record.toBuilder()
                // The consensus time of the call and of its parent is the time of the run
                .clearConsensusTimestamp()
                .clearParentConsensusTimestamp()
                // The hash is of the signed transaction, which holds the time of the run and the signatures
                .clearTransactionHash()
                // The fee depends on the exchange rate and on the size of the transaction (its signatures and the
                // entity numbers in the call data); the gas used is what the baseline pins
                .clearTransactionFee()
                // The memo is the name of the test class and method, which can be renamed without a change of gas
                .clearMemo();
        // The exchange rate is the rate of the moment, and the block number is the position in the stream of the run
        builder.setReceipt(record.getReceipt().toBuilder().clearExchangeRate().clearBlockNumber());
        if (masks.contains(Mask.OUTPUT) && record.hasPrngBytes()) {
            builder.setPrngBytes(
                    ByteString.copyFrom(new byte[record.getPrngBytes().size()]));
        }
        if (record.hasContractCallResult()) {
            // Keep only the size of the call data, it can contain signatures that differ from run to run
            final var result = record.getContractCallResult();
            final var normalizedResult = result.toBuilder()
                    .setFunctionParameters(ByteString.copyFrom(
                            new byte[result.getFunctionParameters().size()]));
            if (masks.contains(Mask.CALL_DATA_GAS)) {
                // The gas of the call and the gas used by the parent include the gas of the call data, which
                // depends on its zero bytes (the entity numbers); the transfers of the parent hold its fee
                normalizedResult.clearGas();
                if (isParent) {
                    normalizedResult.clearGasUsed();
                    builder.clearTransferList();
                }
            }
            if (masks.contains(Mask.LOGS)) {
                // The bloom filter and the topics are made of the entity numbers in the events
                normalizedResult.clearBloom();
                for (int i = 0; i < result.getLogInfoCount(); i++) {
                    final var log = result.getLogInfo(i);
                    final var maskedLog = log.toBuilder()
                            .clearBloom()
                            .clearTopic()
                            .setData(ByteString.copyFrom(new byte[log.getData().size()]));
                    for (final var topic : log.getTopicList()) {
                        maskedLog.addTopic(ByteString.copyFrom(new byte[topic.size()]));
                    }
                    normalizedResult.setLogInfo(i, maskedLog);
                }
            }
            if (masks.contains(Mask.OUTPUT_SIZE)
                    && !result.getContractCallResult().isEmpty()) {
                normalizedResult.setContractCallResult(ByteString.copyFromUtf8(MASKED));
            } else if (masks.contains(Mask.OUTPUT)) {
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
