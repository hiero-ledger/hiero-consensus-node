// SPDX-License-Identifier: Apache-2.0
package com.hedera.node.app.service.clpr.impl;

import static com.hedera.node.app.service.clpr.impl.ClprThrottlesValidator.preserveAdvertisedLimits;
import static java.util.Objects.requireNonNull;

import com.hedera.hapi.node.state.clpr.ClprLedgerConfiguration;
import com.hedera.hapi.node.state.clpr.ClprThrottles;
import com.hedera.node.config.data.ClprConfig;
import com.hedera.node.config.data.ContractsConfig;
import com.hedera.pbj.runtime.Codec;
import com.hedera.pbj.runtime.JsonTools;
import com.hedera.pbj.runtime.ParseException;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.hedera.pbj.runtime.jsonparser.JSONParser;
import com.swirlds.config.api.Configuration;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Loads this ledger's CLPR throttles from a {@link ClprLedgerConfiguration} file in protobuf JSON, the way
 * throttle definitions and fee schedules are loaded from disk.
 *
 * <p>Only {@code throttles} may be set in the file. The node fixes every other field ({@code chain_id},
 * {@code protocol_version}, {@code service_address}, {@code timestamp} and the trust anchors), so a file
 * that sets any of them is rejected rather than partly ignored.
 *
 * <p>At genesis the throttles come from {@link ClprConfig#ledgerConfigurationFile()} if present and valid,
 * otherwise from the bundled {@link #BUNDLED_RESOURCE}. At upgrade, a
 * {@link ClprConfig#upgradeLedgerConfigurationFile()} in the post-upgrade system files directory is applied
 * with a synthetic {@code ClprUpdateLedgerConfiguration}.
 */
public final class ClprLedgerConfigurationFile {
    private static final Logger log = LogManager.getLogger(ClprLedgerConfigurationFile.class);

    /**
     * Classpath resource with the default throttles. Deliberately not under {@code genesis/}, which
     * {@code hedera-file-service-impl} already uses; JPMS treats resource directories as packages, and two
     * modules with the same package fail at boot.
     */
    public static final String BUNDLED_RESOURCE = "clpr/clprLedgerConfiguration.json";

    /** The JSON name of {@code ClprLedgerConfiguration.throttles}. */
    private static final String THROTTLES_FIELD = "throttles";

    private ClprLedgerConfigurationFile() {}

    /**
     * Parses and validates the throttles in a ledger configuration file.
     *
     * @param in the file contents, a {@link ClprLedgerConfiguration} in protobuf JSON
     * @return the validated throttles
     * @throws IllegalArgumentException if the file is malformed, has unknown fields, sets any field other than
     * {@code throttles}, or its throttles are invalid
     * @throws UncheckedIOException if the file cannot be read
     */
    public static ClprThrottles parse(@NonNull final InputStream in) {
        requireNonNull(in);
        final Bytes json;
        try {
            json = Bytes.wrap(in.readAllBytes());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        final ClprLedgerConfiguration parsed;
        try {
            parsed = ClprLedgerConfiguration.JSON.parseStrict(json.toReadableSequentialData());
            parseThrottlesStrictly(json);
        } catch (IOException | ParseException e) {
            throw new IllegalArgumentException("Malformed CLPR ledger configuration", e);
        }
        if (!parsed.hasThrottles()) {
            throw new IllegalArgumentException("CLPR ledger configuration must set throttles");
        }
        final var throttles = parsed.throttlesOrThrow();
        if (!parsed.equals(
                ClprLedgerConfiguration.newBuilder().throttles(throttles).build())) {
            throw new IllegalArgumentException("CLPR ledger configuration may only set throttles");
        }
        if (!ClprThrottlesValidator.areValidThrottles(throttles)) {
            throw new IllegalArgumentException("Invalid CLPR throttles " + throttles);
        }
        return throttles;
    }

    /**
     * Parses the {@code throttles} object strictly. PBJ's strict parsing rejects unknown fields only at the top
     * level and drops them in nested messages, so a misspelt throttle would otherwise take its default value.
     *
     * @param json a ledger configuration that already parsed strictly at the top level
     * @throws ParseException if the {@code throttles} object has an unknown field
     */
    private static void parseThrottlesStrictly(@NonNull final Bytes json) throws IOException, ParseException {
        for (final var pair :
                JsonTools.parseJson(json.toReadableSequentialData()).pair()) {
            if (THROTTLES_FIELD.equals(JsonTools.toJsonFieldName(pair.STRING().getText()))) {
                ClprThrottles.JSON.parse(
                        pair.value().getChild(JSONParser.ObjContext.class, 0),
                        true,
                        Codec.DEFAULT_MAX_DEPTH,
                        Codec.DEFAULT_MAX_SIZE);
            }
        }
    }

    /**
     * Returns the throttles to seed at genesis: from {@link ClprConfig#ledgerConfigurationFile()} if it exists
     * and is valid, otherwise from {@link #BUNDLED_RESOURCE}. An invalid file is logged and ignored rather than
     * thrown, since seeding runs on the handle thread and an exception there would leave the CLPR singletons
     * missing on this node. Gas, queue depth and delivery limits are capped before the first advertisement.
     *
     * @param configuration the active configuration
     * @return the throttles to seed
     */
    public static ClprThrottles initialThrottles(@NonNull final Configuration configuration) {
        requireNonNull(configuration);
        final var path = Path.of(configuration.getConfigData(ClprConfig.class).ledgerConfigurationFile());
        ClprThrottles throttles = null;
        if (Files.exists(path)) {
            try (final var in = Files.newInputStream(path)) {
                throttles = parse(in);
                log.info("CLPR ledger configuration loaded from {}", path.toAbsolutePath());
            } catch (IOException | RuntimeException e) {
                log.error(
                        "Invalid CLPR ledger configuration at {}, using the default throttles from classpath resource {}",
                        path.toAbsolutePath(),
                        BUNDLED_RESOURCE,
                        e);
            }
        }
        if (throttles == null) {
            throttles = bundledThrottles();
        }
        return capped(throttles, configuration);
    }

    /**
     * Returns the configuration to dispatch in a {@code ClprUpdateLedgerConfiguration} to apply the given
     * throttles from an upgrade file, or empty if they match the existing throttles. Applying unchanged
     * throttles would still set a new timestamp, which queues a config update on every channel.
     * Gas is capped at {@code contracts.maxGasPerTransaction}. Growth ceilings apply to payload, sync, bundle count and queue depth
     * before retaining the existing floor for each advertisement.
     *
     * @param existing the existing ledger configuration
     * @param throttles the validated throttles from the upgrade file
     * @param configuration the active configuration
     * @return the configuration to dispatch, if the throttles changed
     */
    public static Optional<ClprLedgerConfiguration> upgradeConfiguration(
            @NonNull final ClprLedgerConfiguration existing,
            @NonNull final ClprThrottles throttles,
            @NonNull final Configuration configuration) {
        requireNonNull(existing);
        requireNonNull(throttles);
        requireNonNull(configuration);
        final var current = existing.throttlesOrElse(ClprThrottles.DEFAULT);
        final var bounded = capped(throttles, configuration);
        final var effective = preserveAdvertisedLimits(bounded, current);
        if (!effective.equals(bounded)) {
            log.warn(
                    "Retaining previously advertised CLPR limits for upgrade file: requested={}, effective={}",
                    throttles,
                    effective);
        }
        if (effective.equals(current)) {
            return Optional.empty();
        }
        return Optional.of(
                ClprLedgerConfiguration.newBuilder().throttles(effective).build());
    }

    private static ClprThrottles bundledThrottles() {
        try (final var in = ClprLedgerConfigurationFile.class.getResourceAsStream("/" + BUNDLED_RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("Missing classpath resource " + BUNDLED_RESOURCE);
            }
            final var throttles = parse(in);
            log.info("CLPR ledger configuration loaded from classpath resource {}", BUNDLED_RESOURCE);
            return throttles;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static ClprThrottles capped(
            @NonNull final ClprThrottles throttles, @NonNull final Configuration configuration) {
        final var maxGasPerTransaction =
                configuration.getConfigData(ContractsConfig.class).maxGasPerTransaction();
        return ClprThrottlesValidator.capDeliveryLimits(
                        throttles, configuration.getConfigData(ClprConfig.class).maxQueueDepthCeiling())
                .copyBuilder()
                .maxGasPerMessage(Math.min(throttles.maxGasPerMessage(), maxGasPerTransaction))
                .build();
    }
}
