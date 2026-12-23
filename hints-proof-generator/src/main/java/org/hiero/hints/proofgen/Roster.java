// SPDX-License-Identifier: Apache-2.0
package org.hiero.hints.proofgen;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.stream.Collectors;

/**
 * A test roster and its hinTS keys, as saved in {@value #FILE_NAME}.
 *
 * <p>The secret key of each node is derived from its node id, so the file holds everything that is necessary to
 * sign. Never use a roster of this tool on a real network.
 *
 * @param cryptoVersion the version of the hinTS library that made the keys
 * @param generation 0 for a genesis roster, plus one for each rotation
 * @param nodeIds the node ids, in roster order
 * @param weights the weight of each node, in roster order
 * @param hintsN the hinTS domain size, a power of two greater than the node count
 * @param crs the common reference string of the hinTS setup
 * @param hintsVerificationKey the key that a verifier trusts
 * @param hintsAggregationKey the key that combines partial signatures
 */
record Roster(
        String cryptoVersion,
        int generation,
        long[] nodeIds,
        long[] weights,
        int hintsN,
        byte[] crs,
        byte[] hintsVerificationKey,
        byte[] hintsAggregationKey) {

    static final String FILE_NAME = "roster.properties";

    /** The value of the {@code mode} field in the roster file and in each fixture. */
    static final String MODE = "hints-only";

    int size() {
        return nodeIds.length;
    }

    List<Long> nodeIdList() {
        return Arrays.stream(nodeIds).boxed().toList();
    }

    /**
     * @param dir the roster directory
     * @return the roster in {@code dir}
     * @throws IOException if the roster file is missing or not readable
     * @throws IllegalStateException if the roster has a WRAPS proof chain or a field is missing
     */
    static Roster load(final Path dir) throws IOException {
        final Properties props = new Properties();
        try (Reader in = Files.newBufferedReader(dir.resolve(FILE_NAME))) {
            props.load(in);
        }
        final String mode = props.getProperty("mode", MODE);
        if (!MODE.equals(mode)) {
            throw new IllegalStateException("Roster mode " + mode + " is not supported. Run `tss init` again.");
        }
        final long[] nodeIds = parseLongs(required(props, "nodeIds"));
        final long[] weights = parseLongs(required(props, "weights"));
        if (nodeIds.length != weights.length) {
            throw new IllegalStateException("Roster file has " + nodeIds.length + " node ids but " + weights.length
                    + " weights. Run `tss init` again.");
        }
        final byte[] verificationKey = Hex.unhex(required(props, "hintsVerificationKey"));
        if (verificationKey.length != Hints.VERIFICATION_KEY_LENGTH) {
            throw new IllegalStateException("Roster file has a verification key of " + verificationKey.length
                    + " bytes. Run `tss init` again.");
        }
        final int hintsN = Integer.parseInt(required(props, "hintsN"));
        final byte[] crs = Hex.unhex(required(props, "crs"));
        final byte[] aggregationKey = Hex.unhex(required(props, "hintsAggregationKey"));
        if (hintsN != Hints.hintsDomainFor(nodeIds.length) || crs.length == 0 || aggregationKey.length == 0) {
            throw new IllegalStateException("Roster file has a hinTS setup that is not valid. Run `tss init` again.");
        }
        return new Roster(
                required(props, "cryptoVersion"),
                Integer.parseInt(required(props, "generation")),
                nodeIds,
                weights,
                hintsN,
                crs,
                verificationKey,
                aggregationKey);
    }

    private static String required(final Properties props, final String name) {
        final String value = props.getProperty(name);
        if (value == null) {
            throw new IllegalStateException("Roster file has no " + name + ". Run `tss init` again.");
        }
        return value;
    }

    /**
     * Writes the roster file, and creates {@code dir} if it does not exist.
     *
     * @param dir the roster directory
     * @throws IOException if the file is not writable
     */
    void save(final Path dir) throws IOException {
        Files.createDirectories(dir);
        final Properties props = new Properties();
        props.setProperty("mode", MODE);
        props.setProperty("cryptoVersion", cryptoVersion);
        props.setProperty("generation", Integer.toString(generation));
        props.setProperty("nodeIds", joinLongs(nodeIds));
        props.setProperty("weights", joinLongs(weights));
        props.setProperty("hintsN", Integer.toString(hintsN));
        props.setProperty("crs", Hex.hex(crs));
        props.setProperty("hintsVerificationKey", Hex.hex(hintsVerificationKey));
        props.setProperty("hintsAggregationKey", Hex.hex(hintsAggregationKey));
        try (Writer out = Files.newBufferedWriter(dir.resolve(FILE_NAME))) {
            props.store(out, "hinTS test roster. TEST KEYS ONLY. The keys come from the node ids.");
        }
    }

    static long[] parseLongs(final String csv) {
        return Arrays.stream(csv.split(","))
                .map(String::trim)
                .mapToLong(Long::parseLong)
                .toArray();
    }

    private static String joinLongs(final long[] values) {
        return Arrays.stream(values).mapToObj(Long::toString).collect(Collectors.joining(","));
    }
}
