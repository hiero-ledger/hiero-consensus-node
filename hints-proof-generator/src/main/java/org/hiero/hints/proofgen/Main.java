// SPDX-License-Identifier: Apache-2.0
package org.hiero.hints.proofgen;

import com.hedera.hapi.block.stream.StateProof;
import com.hedera.node.app.hapi.utils.blocks.StateProofVerifier;
import com.hedera.pbj.runtime.ParseException;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import org.hiero.base.crypto.DigestType;

/**
 * Command-line entry point of the {@code tss} tool. The tool generates hinTS rosters, signatures and state
 * proofs for tests of a verifier.
 *
 * <p>A signature of this tool is {@code hintsVerificationKey || hintsSignature}. It has no WRAPS proof, so nothing
 * links the key of one roster to the key of the roster before it.
 */
public final class Main {
    private static final String DEFAULT_ROSTER = "tss-roster";
    private static final int DEFAULT_STATE_DEPTH = 6;
    private static final long DEFAULT_WEIGHT = 100;
    private static final long BLOCK_PERIOD_SECONDS = 2;

    /** A hex string longer than this many characters is shown as a byte count on standard output. */
    private static final int MAX_SUMMARY_HEX_LENGTH = 200;

    private static final int MAX_STATE_DEPTH = 64;
    private static final int MAX_INDIRECT = 1000;

    private static final List<String> COMMANDS =
            List.of("init", "rotate", "sign", "state-proof", "block-proof", "verify", "verify-proof", "version");
    private static final List<String> HELP_COMMANDS = List.of("help", "--help", "-h");

    /** The options that have no value. */
    private static final List<String> FLAGS = List.of("hints-only");

    private static final int EXIT_OK = 0;
    private static final int EXIT_FAILURE = 1;
    private static final int EXIT_USAGE = 2;

    private static final String USAGE = """
            tss: hinTS signatures and state proofs for verifier development. TEST KEYS ONLY.

              init         --nodes N [--weights w1,w2,...] [--out DIR]
                           Genesis roster with deterministic keys. N is from 1 to 63.
              rotate       --nodes M [--weights ...] [--from DIR] [--out DIR]
                           Rotate to M nodes (keeps the first M node ids of the old roster, adds new ones).
              sign         --message HEX [--signers i,j,...] [--roster DIR] [--out FILE.json]
                           Sign any message. --signers takes roster positions. Use it to make a signature
                           below the threshold.
              state-proof  --leaf HEX [--state-depth D] [--digest sha256|sha384] [--roster DIR] --out FILE
                           Directly signed proof of a state item. Writes FILE.bin + FILE.json. D is from 0
                           to 64 (default 6).
              block-proof  --indirect K [--digest sha256|sha384] [--roster DIR] --out FILE
                           Indirect proof of a block root, signed only by the block K blocks later. K is
                           from 1 to 1000.
              verify       --message HEX --signature HEX [--hints-vk HEX | --roster DIR]
              verify-proof --proof FILE.bin [--digest sha256|sha384] [--hints-vk HEX | --roster DIR]
              version

            --roster and --from default to ./tss-roster. For init, --out defaults to ./tss-roster. For rotate,
            --out defaults to --from. --digest defaults to sha256. A signature is hintsVK || hintsSig. The tool
            checks that the key inside the signature is the trusted key. Give only one of --hints-vk and --roster.
            """;

    private final PrintStream out;
    private final PrintStream err;

    /**
     * @param out the stream for results
     * @param err the stream for errors and progress messages
     */
    Main(final PrintStream out, final PrintStream err) {
        this.out = out;
        this.err = err;
    }

    /**
     * @param args the command and its {@code --name value} options
     */
    public static void main(final String[] args) {
        final int exitCode = new Main(System.out, System.err).run(args);
        if (exitCode != EXIT_OK) {
            System.exit(exitCode);
        }
    }

    /**
     * @param args the command and its {@code --name value} options
     * @return the exit code: 0 for success, 1 for an error or a signature that is not valid, 2 for an unknown command
     */
    int run(final String[] args) {
        if (args.length == 0) {
            out.print(USAGE);
            return EXIT_OK;
        }
        if (HELP_COMMANDS.contains(args[0])) {
            out.print(USAGE);
            return EXIT_OK;
        }
        if (!COMMANDS.contains(args[0])) {
            err.print(USAGE);
            return EXIT_USAGE;
        }
        try {
            final Map<String, String> opts = parse(Arrays.copyOfRange(args, 1, args.length));
            return switch (args[0]) {
                case "init" -> init(opts);
                case "rotate" -> rotate(opts);
                case "sign" -> sign(opts);
                case "state-proof" -> stateProof(opts);
                case "block-proof" -> blockProof(opts);
                case "verify" -> verify(opts);
                case "verify-proof" -> verifyProof(opts);
                default -> version(opts);
            };
        } catch (final IllegalArgumentException | IllegalStateException e) {
            err.println("error: " + e.getMessage());
            return EXIT_FAILURE;
        } catch (final NoSuchFileException e) {
            final boolean roster = e.getFile().endsWith(Roster.FILE_NAME);
            final String hint = roster ? ". Run `tss init` first." : "";
            err.println("error: no such file: " + e.getFile() + hint);
            return EXIT_FAILURE;
        } catch (final IOException | RuntimeException e) {
            err.println("error: " + e);
            return EXIT_FAILURE;
        }
    }

    private int init(final Map<String, String> opts) throws IOException {
        allow(opts, "nodes", "weights", "hints-only", "out");
        final int nodes = nodeCount(opts);
        final long[] nodeIds = new long[nodes];
        Arrays.setAll(nodeIds, i -> i);
        final Roster roster = Hints.genesis(nodeIds, weights(opts, nodes));
        final Path rosterDir = Path.of(opts.getOrDefault("out", DEFAULT_ROSTER));
        roster.save(rosterDir);
        out.println(json(rosterSummary(roster)));
        log("Saved genesis roster to " + rosterDir.resolve(Roster.FILE_NAME));
        return EXIT_OK;
    }

    private int rotate(final Map<String, String> opts) throws IOException {
        allow(opts, "nodes", "weights", "from", "out");
        final Path from = Path.of(opts.getOrDefault("from", DEFAULT_ROSTER));
        final Roster previous = Roster.load(from);
        requireUsable(previous);
        final int nodes = nodeCount(opts);
        final long[] nodeIds = new long[nodes];
        final long nextNewId =
                Math.addExact(Arrays.stream(previous.nodeIds()).max().orElse(-1), 1);
        for (int i = 0; i < nodes; i++) {
            nodeIds[i] = i < previous.size() ? previous.nodeIds()[i] : nextNewId + (i - previous.size());
        }
        final Roster next = Hints.rotate(previous, nodeIds, weights(opts, nodes));
        final Path rosterDir = opts.containsKey("out") ? Path.of(opts.get("out")) : from;
        next.save(rosterDir);
        out.println(json(rosterSummary(next)));
        log("Saved generation-" + next.generation() + " roster to " + rosterDir.resolve(Roster.FILE_NAME));
        return EXIT_OK;
    }

    private int sign(final Map<String, String> opts) throws IOException {
        allow(opts, "message", "signers", "roster", "out");
        final Roster roster = loadRoster(opts);
        final byte[] message = Hex.unhex(required(opts, "message"));
        Hints.check(message.length > 0, "--message must not be empty");
        final int[] signers = opts.containsKey("signers")
                ? Arrays.stream(opts.get("signers").split(","))
                        .mapToInt(s -> wholeNumber("signers", s))
                        .toArray()
                : null;
        if (signers != null) {
            Hints.check(Arrays.stream(signers).distinct().count() == signers.length, "--signers has a duplicate");
            for (final int signer : signers) {
                Hints.check(
                        signer >= 0 && signer < roster.size(),
                        "--signers takes roster positions from 0 to " + (roster.size() - 1));
            }
        }
        final Hints.Signature signature = Hints.sign(roster, message, signers);
        final Map<String, Object> fixture = signatureSummary(roster, message, signature);
        fixture.put("signers", signers == null ? "all" : Arrays.toString(signers));
        fixture.put("verified", Hints.verify(roster.hintsVerificationKey(), signature.composite(), message));
        emit(opts, fixture);
        return EXIT_OK;
    }

    private int stateProof(final Map<String, String> opts) throws IOException {
        allow(opts, "leaf", "state-depth", "digest", "roster", "out");
        final Roster roster = loadRoster(opts);
        final DigestType digestType = digestType(opts);
        final BlockTree tree = new BlockTree(digestType);
        final int depth = opts.containsKey("state-depth")
                ? wholeNumber("state-depth", opts.get("state-depth"))
                : DEFAULT_STATE_DEPTH;
        Hints.check(depth >= 0 && depth <= MAX_STATE_DEPTH, "--state-depth must be from 0 to " + MAX_STATE_DEPTH);
        required(opts, "out");
        final BlockTree.StateItem item = tree.stateItem(Hex.unhex(required(opts, "leaf")), depth);
        final BlockTree.Block block =
                tree.block(BlockTree.timestamp(nowSeconds(), 0), tree.randomHash(), item.stateRoot());
        final Hints.Signature signature = Hints.sign(roster, block.rootHash(), null);
        final StateProof proof = tree.directStateProof(item, block, signature.composite());

        final byte[] referenceRoot = tree.computeRoot(proof);
        final byte[] nodeRoot = StateProofVerifier.computeBlockRootHash(proof, tree.digest());
        Hints.check(
                Arrays.equals(referenceRoot, block.rootHash()),
                "The reference verifier computes a different block root");
        Hints.check(
                Arrays.equals(nodeRoot, block.rootHash()),
                "The consensus node StateProofVerifier computes a different block root");

        final Map<String, Object> fixture = signatureSummary(roster, block.rootHash(), signature);
        fixture.put("kind", "direct-state-item");
        fixture.put("digest", digestType.name());
        fixture.put("blockRootHash", Hex.hex(block.rootHash()));
        fixture.put("stateRootHash", Hex.hex(item.stateRoot()));
        fixture.put("stateItemLeaf", Hex.hex(item.leaf()));
        fixture.put("stateProof", Hex.hex(StateProof.PROTOBUF.toBytes(proof).toByteArray()));
        fixture.put("rootMatchesCnStateProofVerifier", true);
        final boolean verified = Hints.verify(roster.hintsVerificationKey(), signature.composite(), referenceRoot);
        Hints.check(verified, "The signature of the roster on the block root is not valid");
        fixture.put("verified", verified);
        writeProof(opts, proof, fixture);
        return EXIT_OK;
    }

    private int blockProof(final Map<String, String> opts) throws IOException {
        allow(opts, "indirect", "digest", "roster", "out");
        final Roster roster = loadRoster(opts);
        final DigestType digestType = digestType(opts);
        final BlockTree tree = new BlockTree(digestType);
        final int indirect = wholeNumber("indirect", required(opts, "indirect"));
        Hints.check(indirect >= 1 && indirect <= MAX_INDIRECT, "--indirect must be from 1 to " + MAX_INDIRECT);
        required(opts, "out");

        final List<BlockTree.Block> chain = new ArrayList<>();
        final long start = nowSeconds();
        byte[] previous = tree.randomHash();
        for (int i = 0; i <= indirect; i++) {
            final BlockTree.Block block =
                    tree.block(BlockTree.timestamp(start + BLOCK_PERIOD_SECONDS * i, 0), previous, tree.randomHash());
            chain.add(block);
            previous = block.rootHash();
        }
        final byte[] signedRoot = chain.getLast().rootHash();
        final Hints.Signature signature = Hints.sign(roster, signedRoot, null);
        final StateProof proof = tree.indirectBlockProof(chain, signature.composite());

        final byte[] referenceRoot = tree.computeRoot(proof);
        Hints.check(
                Arrays.equals(referenceRoot, signedRoot),
                "The reference verifier computes a different signed block root");

        final Map<String, Object> fixture = signatureSummary(roster, signedRoot, signature);
        fixture.put("kind", "indirect-block");
        fixture.put("digest", digestType.name());
        fixture.put("indirectDepth", indirect);
        fixture.put("provenBlockRootHash", Hex.hex(chain.getFirst().rootHash()));
        fixture.put("signedBlockRootHash", Hex.hex(signedRoot));
        fixture.put("stateProof", Hex.hex(StateProof.PROTOBUF.toBytes(proof).toByteArray()));
        final boolean verified = Hints.verify(roster.hintsVerificationKey(), signature.composite(), referenceRoot);
        Hints.check(verified, "The signature of the roster on the block root is not valid");
        fixture.put("verified", verified);
        writeProof(opts, proof, fixture);
        return EXIT_OK;
    }

    private int verify(final Map<String, String> opts) throws IOException {
        allow(opts, "message", "signature", "hints-vk", "ledger-id", "roster");
        final boolean ok = Hints.verify(
                trustedKey(opts), Hex.unhex(required(opts, "signature")), Hex.unhex(required(opts, "message")));
        out.println(ok ? "VALID" : "INVALID");
        return ok ? EXIT_OK : EXIT_FAILURE;
    }

    private int verifyProof(final Map<String, String> opts) throws IOException {
        allow(opts, "proof", "digest", "hints-vk", "ledger-id", "roster");
        final StateProof proof;
        try {
            proof = StateProof.PROTOBUF.parse(Bytes.wrap(Files.readAllBytes(Path.of(required(opts, "proof")))));
        } catch (final ParseException e) {
            throw new IllegalArgumentException("Not a valid StateProof protobuf: " + e.getMessage());
        }
        if (!proof.hasSignedBlockProof()) {
            throw new IllegalArgumentException("The proof has no signed block proof");
        }
        final BlockTree tree = new BlockTree(digestType(opts));
        final byte[] root = tree.computeRoot(proof);
        final byte[] signature =
                proof.signedBlockProofOrThrow().blockSignature().toByteArray();
        final boolean ok = Hints.verify(trustedKey(opts), signature, root);
        out.println("blockRootHash=" + Hex.hex(root));
        out.println(ok ? "VALID" : "INVALID");
        return ok ? EXIT_OK : EXIT_FAILURE;
    }

    private int version(final Map<String, String> opts) {
        allow(opts);
        out.println("hedera-cryptography " + Hints.cryptoVersion() + ", consensus node "
                + Hints.moduleVersion(StateProofVerifier.class));
        return EXIT_OK;
    }

    private static Map<String, Object> rosterSummary(final Roster roster) {
        final Map<String, Object> fixture = new LinkedHashMap<>();
        fixture.put("mode", Roster.MODE);
        fixture.put("cryptoVersion", roster.cryptoVersion());
        fixture.put("generation", roster.generation());
        fixture.put("nodeIds", roster.nodeIdList().toString());
        fixture.put("weights", Arrays.toString(roster.weights()));
        fixture.put("hintsVerificationKey", Hex.hex(roster.hintsVerificationKey()));
        return fixture;
    }

    private static Map<String, Object> signatureSummary(
            final Roster roster, final byte[] message, final Hints.Signature signature) {
        final Map<String, Object> fixture = new LinkedHashMap<>();
        fixture.put("mode", Roster.MODE);
        fixture.put("cryptoVersion", roster.cryptoVersion());
        fixture.put("rosterGeneration", roster.generation());
        fixture.put("message", Hex.hex(message));
        fixture.put("signature", Hex.hex(signature.composite()));
        fixture.put("hintsVerificationKey", Hex.hex(signature.hintsVerificationKey()));
        fixture.put("hintsSignature", Hex.hex(signature.hintsSignature()));
        fixture.put("evm", Eip2537.export(message, signature.hintsVerificationKey(), signature.hintsSignature()));
        return fixture;
    }

    private void writeProof(final Map<String, String> opts, final StateProof proof, final Map<String, Object> fixture)
            throws IOException {
        final String base = required(opts, "out");
        final Path bin = Path.of(base + ".bin");
        final Path jsonFile = Path.of(base + ".json");
        if (bin.getParent() != null) {
            Files.createDirectories(bin.getParent());
        }
        Files.write(bin, StateProof.PROTOBUF.toBytes(proof).toByteArray());
        Files.writeString(jsonFile, json(fixture) + "\n");
        out.println(json(summaryOnly(fixture)));
        log("Wrote " + bin + " and " + jsonFile);
    }

    /** Prints the fixture, or writes it to {@code --out} and prints a short form. */
    private void emit(final Map<String, String> opts, final Map<String, Object> fixture) throws IOException {
        final String text = json(fixture);
        if (!opts.containsKey("out")) {
            out.println(text);
            return;
        }
        final Path file = Path.of(opts.get("out"));
        if (file.getParent() != null) {
            Files.createDirectories(file.getParent());
        }
        Files.writeString(file, text + "\n");
        out.println(json(summaryOnly(fixture)));
    }

    /** Replaces the nested object and each long hex string with a short description. */
    static Map<String, Object> summaryOnly(final Map<String, Object> fixture) {
        final Map<String, Object> summary = new LinkedHashMap<>();
        fixture.forEach((key, value) -> {
            if (value instanceof Map) {
                summary.put(key, "EIP-2537 encoding, see file");
            } else if (value instanceof final String s && s.length() > MAX_SUMMARY_HEX_LENGTH && isHex(s)) {
                summary.put(key, s.length() / 2 + " bytes");
            } else {
                summary.put(key, value);
            }
        });
        return summary;
    }

    private static boolean isHex(final String text) {
        return text.chars().allMatch(c -> Character.digit(c, 16) >= 0);
    }

    private static String json(final Map<String, ?> map) {
        return json(map, "");
    }

    private static String json(final Map<String, ?> map, final String indent) {
        final String inner = indent + "  ";
        return map.entrySet().stream()
                .map(e -> inner + "\"" + e.getKey() + "\": " + jsonValue(e.getValue(), inner))
                .collect(Collectors.joining(",\n", "{\n", "\n" + indent + "}"));
    }

    @SuppressWarnings("unchecked")
    private static String jsonValue(final Object value, final String indent) {
        if (value instanceof final Map<?, ?> map) {
            return json((Map<String, ?>) map, indent);
        }
        return value instanceof final String s ? "\"" + s + "\"" : String.valueOf(value);
    }

    /** Reads {@code --name value} pairs. Only a flag has no value. */
    private static Map<String, String> parse(final String[] args) {
        final Map<String, String> opts = new HashMap<>();
        for (int i = 0; i < args.length; i++) {
            if (!args[i].startsWith("--")) {
                throw new IllegalArgumentException("Expected --name value pairs, got: " + args[i]);
            }
            final String name = args[i].substring(2);
            if (FLAGS.contains(name)) {
                opts.put(name, "true");
            } else if (i + 1 >= args.length || args[i + 1].startsWith("--")) {
                throw new IllegalArgumentException("--" + name + " needs a value");
            } else {
                opts.put(name, args[++i]);
            }
        }
        return opts;
    }

    /** Refuses an option that the command does not have, so that a typing error is not ignored. */
    private static void allow(final Map<String, String> opts, final String... names) {
        final List<String> allowed = List.of(names);
        for (final String name : opts.keySet()) {
            if (!allowed.contains(name)) {
                throw new IllegalArgumentException("Unknown option --" + name);
            }
        }
    }

    private static int nodeCount(final Map<String, String> opts) {
        final int nodes = wholeNumber("nodes", required(opts, "nodes"));
        Hints.check(nodes >= 1, "--nodes must be at least 1");
        Hints.hintsDomainFor(nodes);
        return nodes;
    }

    private static int wholeNumber(final String name, final String value) {
        try {
            return Integer.parseInt(value.trim());
        } catch (final NumberFormatException e) {
            throw new IllegalArgumentException("--" + name + " must be a whole number");
        }
    }

    private static String required(final Map<String, String> opts, final String name) {
        final String value = opts.get(name);
        if (value == null) {
            throw new IllegalArgumentException("--" + name + " is required");
        }
        return value;
    }

    private static long[] weights(final Map<String, String> opts, final int nodes) {
        if (!opts.containsKey("weights")) {
            final long[] equal = new long[nodes];
            Arrays.fill(equal, DEFAULT_WEIGHT);
            return equal;
        }
        final long[] weights;
        try {
            weights = Roster.parseLongs(opts.get("weights"));
        } catch (final NumberFormatException e) {
            throw new IllegalArgumentException("--weights must be whole numbers");
        }
        Hints.check(weights.length == nodes, "--weights must have exactly " + nodes + " entries");
        Hints.check(Arrays.stream(weights).allMatch(weight -> weight > 0), "--weights must be greater than 0");
        return weights;
    }

    private static DigestType digestType(final Map<String, String> opts) {
        return switch (opts.getOrDefault("digest", "sha256").toLowerCase(Locale.ROOT)) {
            case "sha256", "sha-256" -> DigestType.SHA_256;
            case "sha384", "sha-384" -> DigestType.SHA_384;
            default -> throw new IllegalArgumentException("--digest must be sha256 or sha384");
        };
    }

    private static Roster loadRoster(final Map<String, String> opts) throws IOException {
        final Roster roster = Roster.load(Path.of(opts.getOrDefault("roster", DEFAULT_ROSTER)));
        requireUsable(roster);
        return roster;
    }

    /** Refuses a roster from another library version, because the signature format depends on that version. */
    private static void requireUsable(final Roster roster) {
        Hints.check(
                Hints.cryptoVersion().equals(roster.cryptoVersion()),
                "The roster was made with hinTS library " + roster.cryptoVersion() + ", but this tool uses "
                        + Hints.cryptoVersion() + ". Run `tss init` again.");
    }

    private static byte[] trustedKey(final Map<String, String> opts) throws IOException {
        if (opts.containsKey("ledger-id")) {
            throw new IllegalArgumentException("--ledger-id needs a WRAPS proof, which this tool does not make");
        }
        if (opts.containsKey("hints-vk") && opts.containsKey("roster")) {
            throw new IllegalArgumentException("--hints-vk and --roster cannot be used together. Give only one.");
        }
        return opts.containsKey("hints-vk")
                ? Hex.unhex(opts.get("hints-vk"))
                : Roster.load(Path.of(opts.getOrDefault("roster", DEFAULT_ROSTER)))
                        .hintsVerificationKey();
    }

    private static long nowSeconds() {
        return System.currentTimeMillis() / 1000;
    }

    private void log(final String message) {
        err.println(message);
    }
}
