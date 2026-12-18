// SPDX-License-Identifier: Apache-2.0
package com.hedera.services.yahcli.commands.clpr;

import static com.hedera.services.bdd.spec.transactions.TxnVerbs.clprSubmitBundle;
import static com.hedera.services.yahcli.config.ConfigUtils.configFrom;

import com.hedera.services.yahcli.suites.ClprTxnSuite;
import java.nio.file.Path;
import java.util.concurrent.Callable;
import org.hiero.picocli.CommandLine.Command;
import org.hiero.picocli.CommandLine.HelpCommand;
import org.hiero.picocli.CommandLine.Option;
import org.hiero.picocli.CommandLine.ParentCommand;

/**
 * Submits a {@code ClprSubmitBundle} HAPI transaction carrying a verifier-checked
 * payload of cross-ledger messages for a given channel. The payload can be supplied as
 * a hex string ({@code --bundle-payload}) or as raw bytes loaded from a file
 * ({@code --bundle-payload-file}). The transaction payer is used for relay accounting.
 *
 * <p>This is the operator-facing manual counterpart to the in-process bundle submission
 * done automatically by {@code ClprChannelManager.performSync}.
 */
@Command(
        name = "submit-bundle",
        subcommands = {HelpCommand.class},
        description = "Submits a ClprSubmitBundle transaction.")
public class SubmitBundleCommand implements Callable<Integer> {

    @ParentCommand
    ClprCommand clprCommand;

    @Option(
            names = {"--channel-id"},
            paramLabel = "<hex>",
            required = true,
            description = "Hex-encoded channel id")
    String channelIdHex;

    @Option(
            names = {"--bundle-payload"},
            paramLabel = "<hex>",
            description = "Hex-encoded bundle payload bytes (mutually exclusive with --bundle-payload-file)")
    String bundlePayloadHex;

    @Option(
            names = {"--bundle-payload-file"},
            paramLabel = "<path>",
            description = "Path to a binary file with the bundle payload bytes")
    String bundlePayloadFile;

    @Option(
            names = "--expected-cached-manifest-version",
            paramLabel = "<version>",
            description = "Admin recovery only. Replace this exact cached version with a lower verified manifest.")
    String expectedCachedManifestVersion;

    @Override
    public Integer call() throws Exception {
        final var config = configFrom(clprCommand.getYahcli());

        final var fileProvided = bundlePayloadFile != null && !bundlePayloadFile.isBlank();
        final var hexProvided = bundlePayloadHex != null && !bundlePayloadHex.isBlank();
        if (fileProvided && hexProvided) {
            throw new IllegalArgumentException(
                    "Cannot specify both --bundle-payload and --bundle-payload-file; pick one.");
        }
        final byte[] payload;
        if (fileProvided) {
            payload = ClprArgs.readBytesFile(Path.of(bundlePayloadFile));
        } else if (hexProvided) {
            payload = ClprArgs.parseHex(bundlePayloadHex);
        } else {
            throw new IllegalArgumentException("Must supply --bundle-payload or --bundle-payload-file");
        }

        final var op = clprSubmitBundle()
                .channelId(ClprArgs.requiredBytes("channel-id", channelIdHex))
                .bundlePayload(payload);
        if (expectedCachedManifestVersion != null) {
            op.expectedCachedManifestVersion(Long.parseUnsignedLong(expectedCachedManifestVersion));
        }

        final var delegate = new ClprTxnSuite(config, "ClprSubmitBundle", op);
        delegate.runSuiteSync();
        return ClprOutcome.reportTxn(
                config,
                delegate,
                op,
                "submitted CLPR bundle (" + payload.length + " bytes)",
                "could not submit CLPR bundle");
    }
}
