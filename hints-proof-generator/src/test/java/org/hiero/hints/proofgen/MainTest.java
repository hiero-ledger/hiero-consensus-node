// SPDX-License-Identifier: Apache-2.0
package org.hiero.hints.proofgen;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import com.hedera.hapi.block.stream.MerklePath;
import com.hedera.hapi.block.stream.SiblingNode;
import com.hedera.hapi.block.stream.StateProof;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class MainTest {
    private static final String LEAF = "0a0b0c0d0e0f1011";

    private record Result(int exitCode, String out, String err) {}

    @TempDir
    private Path dir;

    private String roster;

    @BeforeEach
    void createRoster() {
        roster = dir.resolve("roster").toString();
        assertThat(run("init", "--nodes", "4", "--out", roster).exitCode()).isZero();
    }

    private static Result run(final String... args) {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final ByteArrayOutputStream err = new ByteArrayOutputStream();
        final int exitCode = new Main(new PrintStream(out, true, UTF_8), new PrintStream(err, true, UTF_8)).run(args);
        return new Result(exitCode, out.toString(UTF_8), err.toString(UTF_8));
    }

    /** Reads one top-level field of the JSON that the tool prints. */
    private static String field(final String json, final String name) {
        final Matcher matcher =
                Pattern.compile("(?m)^  \"" + name + "\": \"?([^\",\n]*)\"?,?$").matcher(json);
        assertThat(matcher.find()).as("field %s", name).isTrue();
        return matcher.group(1);
    }

    private String path(final String name) {
        return dir.resolve(name).toString();
    }

    @Test
    void noArgumentsPrintUsage() {
        final Result result = run();

        assertThat(result.exitCode()).isZero();
        assertThat(result.out()).startsWith("tss: ").contains("TEST KEYS ONLY");
    }

    @ParameterizedTest
    @ValueSource(strings = {"help", "--help", "-h"})
    void helpPrintsUsage(final String command) {
        final Result result = run(command);

        assertThat(result.exitCode()).isZero();
        assertThat(result.out()).startsWith("tss: ");
    }

    @Test
    void summaryShortensOnlyLongHexValues() {
        final Map<String, Object> fixture = new LinkedHashMap<>();
        fixture.put("short", "deadbeef");
        fixture.put("longHex", "ab".repeat(201));
        fixture.put("longText", "[0, 1], ".repeat(40));
        fixture.put("number", 7);
        fixture.put("nested", Map.of("a", "b"));

        final Map<String, Object> summary = Main.summaryOnly(fixture);

        assertThat(summary)
                .containsEntry("short", "deadbeef")
                .containsEntry("longHex", "201 bytes")
                .containsEntry("longText", "[0, 1], ".repeat(40))
                .containsEntry("number", 7)
                .containsEntry("nested", "EIP-2537 encoding, see file");
    }

    @Test
    void unknownCommandPrintsUsageToStderr() {
        final Result result = run("bogus", "x");

        assertThat(result.exitCode()).isEqualTo(2);
        assertThat(result.out()).isEmpty();
        assertThat(result.err()).startsWith("tss: ");
    }

    @Test
    void versionPrintsLibraryVersions() {
        final Result result = run("version");

        assertThat(result.exitCode()).isZero();
        assertThat(result.out()).startsWith("hedera-cryptography ").contains(", consensus node ");
    }

    @Test
    void initPrintsRosterSummaryAndIgnoresHintsOnlyFlag() throws IOException {
        final Result result = run("init", "--nodes", "4", "--hints-only", "--out", path("other"));

        assertThat(result.exitCode()).isZero();
        assertThat(field(result.out(), "mode")).isEqualTo("hints-only");
        assertThat(field(result.out(), "generation")).isEqualTo("0");
        assertThat(result.out())
                .contains("\"nodeIds\": \"[0, 1, 2, 3]\"")
                .contains("\"weights\": \"[100, 100, 100, 100]\"");
        assertThat(Roster.load(dir.resolve("other")).hintsVerificationKey())
                .isEqualTo(Roster.load(Path.of(roster)).hintsVerificationKey());
    }

    @Test
    void weightOfOneIsAccepted() throws IOException {
        assertThat(run("init", "--nodes", "2", "--weights", "1,1", "--out", path("light"))
                        .exitCode())
                .isZero();
        assertThat(Roster.load(dir.resolve("light")).weights()).containsExactly(1, 1);
    }

    @Test
    void rosterWithOneNodeSignsAndVerifies() {
        assertThat(run("init", "--nodes", "1", "--out", path("one")).exitCode()).isZero();

        final Result signed = run("sign", "--roster", path("one"), "--message", "00");

        assertThat(signed.exitCode()).isZero();
        assertThat(field(signed.out(), "verified")).isEqualTo("true");
    }

    @Test
    void rotateAssignsIdsAndIncrementsGeneration() throws IOException {
        final Result grown = run("rotate", "--nodes", "6", "--from", roster, "--out", path("grown"));

        assertThat(grown.exitCode()).isZero();
        assertThat(Roster.load(dir.resolve("grown")).nodeIds()).containsExactly(0, 1, 2, 3, 4, 5);
        assertThat(Roster.load(dir.resolve("grown")).weights()).containsExactly(100, 100, 100, 100, 100, 100);
        assertThat(Roster.load(dir.resolve("grown")).generation()).isEqualTo(1);
        assertThat(Roster.load(Path.of(roster)).generation()).isZero();

        final Result shrunk = run("rotate", "--nodes", "2", "--weights", "10,30", "--from", path("grown"));

        assertThat(shrunk.exitCode()).isZero();
        final Roster inPlace = Roster.load(dir.resolve("grown"));
        assertThat(inPlace.nodeIds()).containsExactly(0, 1);
        assertThat(inPlace.weights()).containsExactly(10, 30);
        assertThat(inPlace.generation()).isEqualTo(2);
    }

    @Test
    void rotateGivesNewNodesIdsAfterTheLargestId() throws IOException {
        final Path sparse = rosterWith(rosterFile().replace("nodeIds=0,1,2,3", "nodeIds=0,5,7,9"));

        final Result result = run("rotate", "--nodes", "5", "--from", sparse.toString());

        assertThat(result.exitCode()).isZero();
        assertThat(Roster.load(sparse).nodeIds()).containsExactly(0, 5, 7, 9, 10);
    }

    @Test
    void errorThatIsNotExpectedGivesErrorLine() throws IOException {
        final Path overflow = rosterWith(rosterFile().replace("nodeIds=0,1,2,3", "nodeIds=0,1,2," + Long.MAX_VALUE));

        assertError(run("rotate", "--nodes", "5", "--from", overflow.toString()), "ArithmeticException");
    }

    @Test
    void signPrintsFullFixtureWhenNoFileIsGiven() {
        final Result result = run("sign", "--roster", roster, "--message", "0xdeadbeef");

        assertThat(result.exitCode()).isZero();
        assertThat(field(result.out(), "message")).isEqualTo("deadbeef");
        assertThat(field(result.out(), "signers")).isEqualTo("all");
        assertThat(field(result.out(), "verified")).isEqualTo("true");
        assertThat(field(result.out(), "signature")).hasSize(2 * Hints.SIGNATURE_LENGTH);
        assertThat(field(result.out(), "signature"))
                .isEqualTo(field(result.out(), "hintsVerificationKey") + field(result.out(), "hintsSignature"));
        assertThat(result.out()).contains("\"evm\": {").contains("\"thresholdDenominator\": 2");
    }

    @Test
    void signWithFileWritesFullFixtureAndPrintsSummary() throws IOException {
        final Path file = dir.resolve("out").resolve("sig.json");

        final Result result = run("sign", "--roster", roster, "--message", "deadbeef", "--out", file.toString());

        assertThat(result.exitCode()).isZero();
        assertThat(field(result.out(), "signature")).isEqualTo(Hints.SIGNATURE_LENGTH + " bytes");
        assertThat(result.out()).contains("\"evm\": \"EIP-2537 encoding, see file\"");
        final String json = Files.readString(file);
        assertThat(field(json, "signature")).hasSize(2 * Hints.SIGNATURE_LENGTH);
        assertThat(json).contains("\"evm\": {");
    }

    @Test
    void signBelowThresholdReportsNotVerified() {
        final Result half = run("sign", "--roster", roster, "--message", "deadbeef", "--signers", "0,1");
        final Result more = run("sign", "--roster", roster, "--message", "deadbeef", "--signers", "0, 1, 2");

        assertThat(half.exitCode()).isZero();
        assertThat(field(half.out(), "verified")).isEqualTo("false");
        assertThat(half.out()).contains("\"signers\": \"[0, 1]\"");
        assertThat(field(more.out(), "verified")).isEqualTo("true");
    }

    @Test
    void verifyPrintsValidOrInvalid() throws IOException {
        final String signature =
                field(run("sign", "--roster", roster, "--message", "deadbeef").out(), "signature");
        final String key = Hex.hex(Roster.load(Path.of(roster)).hintsVerificationKey());
        run("init", "--nodes", "5", "--out", path("other"));

        final Result valid = run("verify", "--roster", roster, "--message", "deadbeef", "--signature", signature);
        final Result byKey = run("verify", "--hints-vk", key, "--message", "deadbeef", "--signature", signature);
        final Result otherMessage =
                run("verify", "--roster", roster, "--message", "deadbeee", "--signature", signature);
        final Result otherRoster =
                run("verify", "--roster", path("other"), "--message", "deadbeef", "--signature", signature);

        assertThat(valid.exitCode()).isZero();
        assertThat(valid.out().lines()).containsExactly("VALID");
        assertThat(byKey.out().lines()).containsExactly("VALID");
        assertThat(otherMessage.exitCode()).isEqualTo(1);
        assertThat(otherMessage.out().lines()).containsExactly("INVALID");
        assertThat(otherRoster.exitCode()).isEqualTo(1);
        assertThat(otherRoster.out().lines()).containsExactly("INVALID");
    }

    @Test
    void stateProofWritesFilesThatVerifyProofAccepts() throws Exception {
        final String base = path("proofs/sp");

        final Result made = run("state-proof", "--roster", roster, "--leaf", LEAF, "--state-depth", "9", "--out", base);

        assertThat(made.exitCode()).isZero();
        final String json = Files.readString(Path.of(base + ".json"));
        final byte[] bin = Files.readAllBytes(Path.of(base + ".bin"));
        assertThat(field(json, "kind")).isEqualTo("direct-state-item");
        assertThat(field(json, "digest")).isEqualTo("SHA_256");
        assertThat(field(json, "stateItemLeaf")).isEqualTo(LEAF);
        assertThat(field(json, "rosterGeneration")).isEqualTo("0");
        assertThat(field(json, "rootMatchesCnStateProofVerifier")).isEqualTo("true");
        assertThat(field(json, "stateRootHash")).hasSize(64).isNotEqualTo(field(json, "blockRootHash"));
        assertThat(field(made.out(), "blockRootHash")).isEqualTo(field(json, "blockRootHash"));
        assertThat(field(made.out(), "stateProof")).endsWith(" bytes");
        assertThat(field(json, "verified")).isEqualTo("true");
        assertThat(field(json, "message")).isEqualTo(field(json, "blockRootHash"));
        assertThat(field(json, "stateProof")).isEqualTo(Hex.hex(bin));
        final List<SiblingNode> siblings =
                StateProof.PROTOBUF.parse(Bytes.wrap(bin)).paths().getFirst().siblings();
        assertThat(siblings).hasSize(9 + 4 + 1);
        // The state root is subtree 3 of 16. The block timestamp is the last sibling, on the left.
        assertThat(siblings.subList(9, 14))
                .extracting(SiblingNode::isLeft)
                .containsExactly(false, true, false, false, true);

        final Result verified = run("verify-proof", "--proof", base + ".bin", "--roster", roster);

        assertThat(verified.exitCode()).isZero();
        assertThat(verified.out().lines()).containsExactly("blockRootHash=" + field(json, "blockRootHash"), "VALID");
    }

    @Test
    void verifyProofRejectsChangedLeafAndOtherKey() throws Exception {
        final String base = path("sp");
        run("state-proof", "--roster", roster, "--leaf", LEAF, "--out", base);
        run("init", "--nodes", "5", "--out", path("other"));
        final StateProof proof = StateProof.PROTOBUF.parse(Bytes.wrap(Files.readAllBytes(Path.of(base + ".bin"))));
        // The default depth of the state tree is 6.
        assertThat(proof.paths().getFirst().siblings()).hasSize(6 + 4 + 1);
        final MerklePath changedPath = proof.paths()
                .getFirst()
                .copyBuilder()
                .stateItemLeaf(Bytes.fromHex("ff" + LEAF.substring(2)))
                .build();
        final StateProof changed = proof.copyBuilder().paths(changedPath).build();
        Files.write(
                dir.resolve("changed.bin"), StateProof.PROTOBUF.toBytes(changed).toByteArray());

        final Result changedLeaf = run("verify-proof", "--proof", path("changed.bin"), "--roster", roster);
        final Result otherKey = run("verify-proof", "--proof", base + ".bin", "--roster", path("other"));

        assertThat(changedLeaf.exitCode()).isEqualTo(1);
        assertThat(changedLeaf.out().lines()).last().isEqualTo("INVALID");
        assertThat(otherKey.exitCode()).isEqualTo(1);
        assertThat(otherKey.out().lines()).last().isEqualTo("INVALID");
    }

    @Test
    void blockProofWritesFilesThatVerifyProofAccepts() throws Exception {
        final String base = path("bp");

        final Result made =
                run("block-proof", "--roster", roster, "--indirect", "3", "--digest", "sha384", "--out", base);

        assertThat(made.exitCode()).isZero();
        final String json = Files.readString(Path.of(base + ".json"));
        final byte[] bin = Files.readAllBytes(Path.of(base + ".bin"));
        final StateProof proof = StateProof.PROTOBUF.parse(Bytes.wrap(bin));
        assertThat(field(json, "kind")).isEqualTo("indirect-block");
        assertThat(field(json, "digest")).isEqualTo("SHA_384");
        assertThat(field(json, "indirectDepth")).isEqualTo("3");
        assertThat(field(json, "verified")).isEqualTo("true");
        assertThat(field(json, "stateProof")).isEqualTo(Hex.hex(bin));
        assertThat(field(json, "message")).isEqualTo(field(json, "signedBlockRootHash"));
        assertThat(proof.paths()).hasSize(3);
        assertThat(proof.paths().get(1).hashOrThrow().toHex()).isEqualTo(field(json, "provenBlockRootHash"));
        // 4 siblings for each of the 3 later blocks, plus a timestamp sibling for each one except the signed block.
        assertThat(proof.paths().get(1).siblings()).hasSize(3 * 4 + 2);
        // The previous block root is subtree 1 of 16, so its 4 siblings are on the right.
        assertThat(proof.paths().get(1).siblings())
                .extracting(SiblingNode::isLeft)
                .containsExactly(
                        false, false, false, false, true, false, false, false, false, true, false, false, false, false);

        final Result verified = run("verify-proof", "--proof", base + ".bin", "--digest", "sha384", "--roster", roster);
        final Result wrongDigest = run("verify-proof", "--proof", base + ".bin", "--roster", roster);

        assertThat(verified.exitCode()).isZero();
        assertThat(verified.out().lines())
                .containsExactly("blockRootHash=" + field(json, "signedBlockRootHash"), "VALID");
        assertThat(wrongDigest.exitCode()).isEqualTo(1);
        assertThat(wrongDigest.err()).contains("has a hash of 48 bytes");
    }

    @Test
    void proofCommandsAcceptTheLimitsOfTheirRanges() {
        assertThat(run("state-proof", "--roster", roster, "--leaf", LEAF, "--state-depth", "0", "--out", path("d0"))
                        .exitCode())
                .isZero();
        assertThat(run("state-proof", "--roster", roster, "--leaf", LEAF, "--state-depth", "64", "--out", path("d64"))
                        .exitCode())
                .isZero();
        assertThat(run("block-proof", "--roster", roster, "--indirect", "1000", "--out", path("i1000"))
                        .exitCode())
                .isZero();
        assertThat(run("verify-proof", "--proof", path("i1000.bin"), "--roster", roster)
                        .exitCode())
                .isZero();
    }

    @Test
    void proofThatDoesNotVerifyIsNotWritten() throws IOException {
        run("init", "--nodes", "4", "--weights", "10,20,30,40", "--out", path("weighted"));
        final String otherKey = Hex.hex(Roster.load(dir.resolve("weighted")).hintsAggregationKey());
        final Path mixed =
                rosterWith(rosterFile().replaceAll("(?m)^hintsAggregationKey=.*$", "hintsAggregationKey=" + otherKey));

        final Result stateProof = run("state-proof", "--roster", mixed.toString(), "--leaf", LEAF, "--out", path("sp"));
        final Result blockProof =
                run("block-proof", "--roster", mixed.toString(), "--indirect", "1", "--out", path("bp"));

        assertError(stateProof, "is not valid");
        assertError(blockProof, "is not valid");
        assertThat(dir.resolve("sp.bin")).doesNotExist();
        assertThat(dir.resolve("sp.json")).doesNotExist();
        assertThat(dir.resolve("bp.bin")).doesNotExist();
        assertThat(dir.resolve("bp.json")).doesNotExist();
    }

    @Test
    void verifyProofRefusesFilesThatAreNotCompleteProofs() throws IOException {
        final StateProof unsigned = StateProof.newBuilder()
                .paths(MerklePath.newBuilder()
                        .stateItemLeaf(Bytes.fromHex(LEAF))
                        .nextPathIndex(-1)
                        .build())
                .build();
        Files.write(
                dir.resolve("unsigned.bin"),
                StateProof.PROTOBUF.toBytes(unsigned).toByteArray());
        Files.write(dir.resolve("garbage.bin"), new byte[] {(byte) 0xff, (byte) 0xff, (byte) 0xff});

        final Result noSignature = run("verify-proof", "--proof", path("unsigned.bin"), "--roster", roster);
        final Result garbage = run("verify-proof", "--proof", path("garbage.bin"), "--roster", roster);
        final Result directory = run("verify-proof", "--proof", dir.toString(), "--roster", roster);
        final Result missing = run("verify-proof", "--proof", path("missing.bin"), "--roster", roster);

        assertThat(noSignature.exitCode()).isEqualTo(1);
        assertThat(noSignature.err()).contains("no signed block proof");
        assertThat(garbage.exitCode()).isEqualTo(1);
        assertThat(garbage.err()).contains("Not a valid StateProof protobuf");
        assertThat(directory.exitCode()).isEqualTo(1);
        assertThat(directory.err()).startsWith("error: ");
        assertThat(missing.exitCode()).isEqualTo(1);
        assertThat(missing.err()).contains("no such file").doesNotContain("tss init");
    }

    @Test
    void badOptionsGiveErrorMessages() {
        assertError(run("sign", "--roster", roster, "--message", "00", "--signers", "4"), "positions from 0 to 3");
        assertError(run("sign", "--roster", roster, "--message", "00", "--signers", "-1"), "positions from 0 to 3");
        assertError(run("sign", "--roster", roster, "--message", "00", "--singers", "0"), "Unknown option --singers");
        assertError(run("sign", "--roster", roster, "--message", "0"), "Not a hex value");
        assertError(run("sign", "--message", "--roster", roster), "--message needs a value");
        assertError(run("state-proof", "--roster", roster, "--leaf", "zz"), "--out is required");
        assertError(
                run("state-proof", "--roster", roster, "--leaf", LEAF, "--state-depth", "65", "--out", path("x")),
                "--state-depth must be from 0 to 64");
        assertError(
                run("block-proof", "--roster", roster, "--indirect", "1001", "--out", path("x")),
                "--indirect must be from 1 to 1000");
        assertError(run("sign", "--roster", roster, "--message", ""), "--message must not be empty");
        assertError(run("sign", "--roster", roster), "--message is required");
        assertError(
                run("sign", "--roster", roster, "--message", "00", "--signers", "0,0"), "--signers has a duplicate");
        assertError(run("sign", "--roster", roster, "--message"), "--message needs a value");
        assertError(run("init", "--nodes", "2000000000", "--out", path("x")), "must be from 1 to 63");
        assertError(run("version", "--foo", "1"), "Unknown option --foo");
        assertError(run("block-proof", "--roster", roster, "--indirect", "2"), "--out is required");
        assertError(run("sign", "foo"), "Expected --name value pairs");
        assertError(run("sign", "--roster", path("missing"), "--message", "00"), "Run `tss init` first.");
        assertError(run("init", "--nodes", "-1", "--out", path("x")), "--nodes must be at least 1");
        assertError(run("init", "--nodes", "0", "--out", path("x")), "--nodes must be at least 1");
        assertError(run("init", "--nodes", "64", "--out", path("x")), "must be from 1 to 63");
        assertError(run("init", "--nodes", "two", "--out", path("x")), "--nodes must be a whole number");
        assertError(
                run("init", "--nodes", "2", "--weights", "a,b", "--out", path("x")), "--weights must be whole numbers");
        assertError(
                run("sign", "--roster", roster, "--message", "00", "--signers", "x"),
                "--signers must be a whole number");
        assertError(run("init", "--nodes", "2", "--weights", "1,0", "--out", path("x")), "must be greater than 0");
        assertError(run("init", "--nodes", "2", "--weights", "1", "--out", path("x")), "exactly 2 entries");
        assertError(run("state-proof", "--roster", roster, "--leaf", LEAF), "--out is required");
        assertError(
                run("state-proof", "--roster", roster, "--leaf", LEAF, "--state-depth", "-1", "--out", path("x")),
                "--state-depth must be from 0 to 64");
        assertError(
                run("state-proof", "--roster", roster, "--leaf", LEAF, "--digest", "md5", "--out", path("x")),
                "--digest must be sha256 or sha384");
        assertError(
                run("block-proof", "--roster", roster, "--indirect", "0", "--out", path("x")),
                "--indirect must be from 1 to 1000");
        assertError(
                run("verify", "--roster", roster, "--ledger-id", "00", "--message", "00", "--signature", "00"),
                "--ledger-id needs a WRAPS proof");
        assertError(
                run("verify", "--roster", roster, "--hints-vk", "00", "--message", "00", "--signature", "00"),
                "cannot be used together");
        assertError(
                run("verify", "--hints-vk", "00", "--message", "00", "--signature", "00"),
                "verification key must be 1096 bytes");
        assertThat(dir.resolve("x")).doesNotExist();
    }

    @Test
    void rostersThatTheToolCannotUseAreRefused() throws IOException {
        final String good = Files.readString(Path.of(roster, Roster.FILE_NAME));
        final String version = "cryptoVersion=" + Hints.cryptoVersion();

        assertError(signWith(good.replace(version, "cryptoVersion=0.0.0-other")), "but this tool uses");
        assertError(signWith(good.replace("mode=hints-only", "mode=tss")), "Roster mode tss is not supported");
        assertError(signWith(good.replace("weights=100,100,100,100", "weights=100,100")), "4 node ids but 2 weights");
        assertError(signWith("generation=0\n"), "Roster file has no ");
        assertError(signWith(good.replace("hintsN=8", "hintsN=16")), "hinTS setup that is not valid");
        assertError(signWith(good.replaceAll("(?m)^crs=.*$", "crs=")), "hinTS setup that is not valid");
        assertError(
                signWith(good.replaceAll("(?m)^hintsAggregationKey=.*$", "hintsAggregationKey=")),
                "hinTS setup that is not valid");
        assertError(
                signWith(good.replaceAll("hintsVerificationKey=.*", "hintsVerificationKey=00")),
                "verification key of 1 bytes");
        assertError(
                run("sign", "--roster", Path.of(roster, Roster.FILE_NAME).toString(), "--message", "00"), "Exception");
    }

    private String rosterFile() throws IOException {
        return Files.readString(Path.of(roster, Roster.FILE_NAME));
    }

    private Path rosterWith(final String rosterFile) throws IOException {
        final Path other = Files.createTempDirectory(dir, "roster");
        Files.writeString(other.resolve(Roster.FILE_NAME), rosterFile);
        return other;
    }

    private Result signWith(final String rosterFile) throws IOException {
        return run("sign", "--roster", rosterWith(rosterFile).toString(), "--message", "00");
    }

    private static void assertError(final Result result, final String message) {
        assertThat(result.exitCode()).as(message).isEqualTo(1);
        assertThat(result.out()).as(message).isEmpty();
        assertThat(result.err()).as(message).contains(message).doesNotContain("\tat ");
    }
}
