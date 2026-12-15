// SPDX-License-Identifier: Apache-2.0
package com.swirlds.logging.api.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeout;

import com.swirlds.base.test.fixtures.io.WithSystemError;
import com.swirlds.config.api.Configuration;
import com.swirlds.logging.api.Level;
import com.swirlds.logging.api.internal.emergency.EmergencyLoggerImpl;
import com.swirlds.logging.test.fixtures.util.LoggingTestUtils;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@WithSystemError
class DefaultLoggingSystemTest {

    private static final String CONFIG_FILE_NAME = "log.properties";

    @BeforeEach
    void cleanupBefore() {
        // reset the emergency logger to remove messages from previous tests
        EmergencyLoggerImpl.getInstance().publishLoggedEvents();
    }

    @Test
    @DisplayName("Test that the periodic reload does not wait for a missing configuration file")
    void testReloadDoesNotWaitForMissingFile(@TempDir final Path tempDir) {
        // given
        final Path missingFile = tempDir.resolve(CONFIG_FILE_NAME);

        // when
        // the reload runs on the shared scheduler thread; a wait here blocks every other task of that thread
        final Optional<Configuration> configuration =
                assertTimeout(Duration.ofSeconds(2), () -> DefaultLoggingSystem.reloadConfiguration(missingFile));

        // then
        assertThat(configuration).isEmpty();
    }

    @Test
    @DisplayName("Test that the periodic reload does not wait for an empty configuration file")
    void testReloadDoesNotWaitForEmptyFile(@TempDir final Path tempDir) throws IOException {
        // given
        final Path emptyFile = Files.createFile(tempDir.resolve(CONFIG_FILE_NAME));

        // when
        final Optional<Configuration> configuration =
                assertTimeout(Duration.ofSeconds(2), () -> DefaultLoggingSystem.reloadConfiguration(emptyFile));

        // then
        assertThat(configuration).isPresent();
    }

    @Test
    @DisplayName("Test that the periodic reload reads an existing configuration file")
    void testReloadReadsExistingFile(@TempDir final Path tempDir) throws IOException {
        // given
        final Path file = tempDir.resolve(CONFIG_FILE_NAME);
        Files.writeString(file, "logging.level=TRACE\n");

        // when
        final Optional<Configuration> configuration = DefaultLoggingSystem.reloadConfiguration(file);

        // then
        assertThat(configuration).isPresent();
        assertThat(configuration.get().getValue("logging.level")).isEqualTo("TRACE");
    }

    @Test
    @DisplayName("Test that the startup reads a valid configuration file")
    void testStartupReadsValidFile(@TempDir final Path tempDir) throws IOException {
        // given
        final Path file = tempDir.resolve(CONFIG_FILE_NAME);
        Files.writeString(file, "logging.level=TRACE\nlogging.handler.FILE.level=DEBUG\n");

        // when
        final Configuration configuration = DefaultLoggingSystem.createConfiguration(file);

        // then
        assertThat(configuration.getValue("logging.level")).isEqualTo("TRACE");
        assertThat(EmergencyLoggerImpl.getInstance().publishLoggedEvents()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "logging.level=DEBG",
                "logging.level.com.sample=DEBG",
                "logging.marker.OTHER=DEFAULT",
                "logging.handler.FILE.level=DEBG",
                "logging.handler.FILE.marker.OTHER=DEFAULT",
                "logging.reloadConfigPeriod=soon"
            })
    @DisplayName("Test that the startup uses the default configuration if the file has a malformed value")
    void testStartupWithInvalidFileUsesDefaultConfiguration(final String invalidLine, @TempDir final Path tempDir)
            throws IOException {
        // given
        final Path file = tempDir.resolve(CONFIG_FILE_NAME);
        Files.writeString(file, "logging.level.com.other=TRACE\n" + invalidLine + "\n");

        // when
        final Configuration configuration = DefaultLoggingSystem.createConfiguration(file);

        // then
        assertThat(configuration.exists("logging.level.com.other")).isFalse();
        assertThat(LoggingTestUtils.getEmergencyLoggerEvents(Level.WARN)).hasSize(1);
    }

    @Test
    @DisplayName("Test that the periodic reload keeps the current configuration if the file has a malformed value")
    void testReloadWithInvalidFileKeepsConfigurationAndReportsOnce(@TempDir final Path tempDir) throws IOException {
        // given
        final Path file = tempDir.resolve(CONFIG_FILE_NAME);
        final LoggingSystem loggingSystem = new LoggingSystem(LoggingTestUtils.getConfigBuilder()
                .withValue("logging.level", "ERROR")
                .getOrCreateConfig());
        final AtomicReference<String> lastFailure = new AtomicReference<>();

        // when the file has a malformed value
        Files.writeString(file, "logging.level=DEBG\n");
        DefaultLoggingSystem.reload(file, loggingSystem, lastFailure);
        DefaultLoggingSystem.reload(file, loggingSystem, lastFailure);

        // then the configuration is unchanged and the failure is reported once
        assertThat(loggingSystem.isEnabled("test.Class", Level.WARN, null)).isFalse();
        assertThat(loggingSystem.isEnabled("test.Class", Level.ERROR, null)).isTrue();
        assertThat(LoggingTestUtils.getEmergencyLoggerEvents(Level.WARN)).hasSize(1);

        // when the file has another malformed value
        Files.writeString(file, "logging.level=INF0\n");
        DefaultLoggingSystem.reload(file, loggingSystem, lastFailure);

        // then the new failure is reported
        assertThat(loggingSystem.isEnabled("test.Class", Level.WARN, null)).isFalse();
        assertThat(LoggingTestUtils.getEmergencyLoggerEvents(Level.WARN)).hasSize(1);

        // when the file is repaired
        Files.writeString(file, "logging.level=TRACE\n");
        DefaultLoggingSystem.reload(file, loggingSystem, lastFailure);

        // then the configuration is applied
        assertThat(loggingSystem.isEnabled("test.Class", Level.TRACE, null)).isTrue();
        assertThat(EmergencyLoggerImpl.getInstance().publishLoggedEvents()).isEmpty();

        // when the file is broken again
        Files.writeString(file, "logging.level=DEBG\n");
        DefaultLoggingSystem.reload(file, loggingSystem, lastFailure);

        // then the last valid configuration stays active and the failure is reported again
        assertThat(loggingSystem.isEnabled("test.Class", Level.TRACE, null)).isTrue();
        assertThat(LoggingTestUtils.getEmergencyLoggerEvents(Level.WARN)).hasSize(1);
    }

    @Test
    @DisplayName("Test that the periodic reload reports a file that can not be read once")
    void testReloadWithUnreadableFileReportsOnce(@TempDir final Path tempDir) {
        // given
        final LoggingSystem loggingSystem =
                new LoggingSystem(LoggingTestUtils.getConfigBuilder().getOrCreateConfig());
        final AtomicReference<String> lastFailure = new AtomicReference<>();

        // when
        // a directory exists, but it can not be read as a file
        DefaultLoggingSystem.reload(tempDir, loggingSystem, lastFailure);
        DefaultLoggingSystem.reload(tempDir, loggingSystem, lastFailure);

        // then
        assertThat(LoggingTestUtils.getEmergencyLoggerEvents(Level.WARN)).hasSize(1);
    }

    @Test
    @DisplayName("Test that the periodic reload changes nothing if the file is missing")
    void testReloadWithMissingFileChangesNothing(@TempDir final Path tempDir) {
        // given
        final LoggingSystem loggingSystem = new LoggingSystem(LoggingTestUtils.getConfigBuilder()
                .withValue("logging.level", "ERROR")
                .getOrCreateConfig());
        final AtomicReference<String> lastFailure = new AtomicReference<>();

        // when
        DefaultLoggingSystem.reload(tempDir.resolve(CONFIG_FILE_NAME), loggingSystem, lastFailure);

        // then
        assertThat(loggingSystem.isEnabled("test.Class", Level.WARN, null)).isFalse();
        assertThat(EmergencyLoggerImpl.getInstance().publishLoggedEvents()).isEmpty();
    }
}
