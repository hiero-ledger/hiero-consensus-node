// SPDX-License-Identifier: Apache-2.0
package com.swirlds.logging.api.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeout;

import com.swirlds.config.api.Configuration;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DefaultLoggingSystemTest {

    private static final String CONFIG_FILE_NAME = "log.properties";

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
}
