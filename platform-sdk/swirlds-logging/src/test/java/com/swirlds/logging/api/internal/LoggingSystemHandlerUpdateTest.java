// SPDX-License-Identifier: Apache-2.0
package com.swirlds.logging.api.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.swirlds.base.test.fixtures.io.WithSystemError;
import com.swirlds.config.api.Configuration;
import com.swirlds.config.extensions.test.fixtures.TestConfigBuilder;
import com.swirlds.logging.api.Level;
import com.swirlds.logging.api.Logger;
import com.swirlds.logging.api.extensions.event.LogEvent;
import com.swirlds.logging.api.extensions.handler.LogHandler;
import com.swirlds.logging.api.internal.emergency.EmergencyLoggerImpl;
import com.swirlds.logging.test.fixtures.InMemoryHandler;
import com.swirlds.logging.test.fixtures.util.LoggingTestUtils;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests that {@link LoggingSystem#update(Configuration)} keeps the handlers in line with the configuration.
 */
@WithSystemError
class LoggingSystemHandlerUpdateTest {

    private static final String LOGGER_NAME = "test.Class";

    private LoggingSystem loggingSystem;

    @BeforeEach
    void cleanupBefore() {
        // reset the emergency logger to remove messages from previous tests
        EmergencyLoggerImpl.getInstance().publishLoggedEvents();
    }

    @AfterEach
    void stopLoggingSystem() {
        if (loggingSystem != null) {
            // closes the log files, so that the temporary directory can be deleted
            loggingSystem.stopAndFinalize();
        }
    }

    @Test
    @DisplayName("Test that an update creates a handler that the new configuration adds")
    void testUpdateAddsHandler(@TempDir final Path tempDir) throws IOException {
        // given
        final Path file = tempDir.resolve("added.log");
        final Logger logger = installHandlers(emptyConfig().getOrCreateConfig());

        // when
        loggingSystem.update(fileHandler(emptyConfig(), "ADDED", file).getOrCreateConfig());
        logger.info("after-update");

        // then
        assertThat(loggingSystem.getHandlers()).hasSize(1);
        assertThat(contentOf(file)).contains("after-update");
    }

    @Test
    @DisplayName("Test that an update stops and removes a handler that the new configuration no longer defines")
    void testUpdateRemovesHandler(@TempDir final Path tempDir) throws IOException {
        // given
        final Path file = tempDir.resolve("removed.log");
        final Logger logger =
                installHandlers(fileHandler(emptyConfig(), "REMOVED", file).getOrCreateConfig());
        logger.info("before-update");

        // when
        loggingSystem.update(emptyConfig().getOrCreateConfig());
        logger.info("after-update");

        // then
        assertThat(loggingSystem.getHandlers()).isEmpty();
        assertThat(contentOf(file)).contains("before-update").doesNotContain("after-update");
    }

    @Test
    @DisplayName("Test that an update stops and removes a handler that the new configuration disables")
    void testUpdateRemovesDisabledHandler(@TempDir final Path tempDir) throws IOException {
        // given
        final Path file = tempDir.resolve("disabled.log");
        final Logger logger = installHandlers(fileHandler(emptyConfig(), "DISABLED", file)
                .withValue("logging.handler.DISABLED.append", "false")
                .getOrCreateConfig());
        logger.info("before-update");

        // when
        loggingSystem.update(fileHandler(emptyConfig(), "DISABLED", file, false)
                .withValue("logging.handler.DISABLED.append", "false")
                .getOrCreateConfig());
        logger.info("after-update");

        // then
        assertThat(loggingSystem.getHandlers()).isEmpty();
        // a file handler without append overwrites its file when it is created, so it must not be created again
        assertThat(contentOf(file)).contains("before-update").doesNotContain("after-update");
    }

    @Test
    @DisplayName("Test that an update creates a handler again if one of its settings changes")
    void testUpdateCreatesHandlerAgainIfSettingChanges(@TempDir final Path tempDir) throws IOException {
        // given
        final Path oldFile = tempDir.resolve("old.log");
        final Path newFile = tempDir.resolve("new.log");
        final Logger logger =
                installHandlers(fileHandler(emptyConfig(), "FILE", oldFile).getOrCreateConfig());
        final LogHandler oldHandler = loggingSystem.getHandlers().getFirst();
        logger.info("before-update");

        // when
        loggingSystem.update(fileHandler(emptyConfig(), "FILE", newFile).getOrCreateConfig());
        logger.info("after-update");

        // then
        assertThat(loggingSystem.getHandlers()).hasSize(1).doesNotContain(oldHandler);
        assertThat(contentOf(oldFile)).contains("before-update").doesNotContain("after-update");
        assertThat(contentOf(newFile)).contains("after-update").doesNotContain("before-update");
    }

    @Test
    @DisplayName("Test that an event that reaches a handler after an update stopped it goes to the emergency logger")
    void testEventForStoppedHandlerGoesToEmergencyLogger(@TempDir final Path tempDir) throws IOException {
        // given
        final Path oldFile = tempDir.resolve("old.log");
        final Path newFile = tempDir.resolve("new.log");
        installHandlers(fileHandler(emptyConfig(), "FILE", oldFile).getOrCreateConfig());
        // a thread that logs during the update can still hold the handler that the update stops
        final LogHandler oldHandler = loggingSystem.getHandlers().getFirst();

        // when
        loggingSystem.update(fileHandler(emptyConfig(), "FILE", newFile).getOrCreateConfig());
        oldHandler.handle(loggingSystem.getLogEventFactory().createLogEvent(Level.INFO, LOGGER_NAME, "late-event"));

        // then
        assertThat(Files.readString(oldFile)).doesNotContain("late-event");
        assertThat(contentOf(newFile)).doesNotContain("late-event");
        final List<LogEvent> emergencyEvents = EmergencyLoggerImpl.getInstance().publishLoggedEvents();
        assertThat(emergencyEvents)
                .filteredOn(event -> event.level() == Level.INFO)
                .extracting(event -> event.message().getMessage())
                .containsExactly("late-event");
        // it is no failure, so there is no report of one
        assertThat(emergencyEvents)
                .filteredOn(event -> event.level() == Level.WARN || event.level() == Level.ERROR)
                .isEmpty();
    }

    @Test
    @DisplayName("Test that an update keeps a handler if only its levels and markers change")
    void testUpdateKeepsHandlerIfOnlyLevelsChange(@TempDir final Path tempDir) throws IOException {
        // given
        final Path file = tempDir.resolve("kept.log");
        final Logger logger = installHandlers(fileHandler(emptyConfig(), "KEPT", file)
                .withValue("logging.handler.KEPT.append", "false")
                .getOrCreateConfig());
        final LogHandler handler = loggingSystem.getHandlers().getFirst();
        logger.info("before-update");

        // when
        loggingSystem.update(fileHandler(emptyConfig(), "KEPT", file)
                .withValue("logging.handler.KEPT.append", "false")
                .withValue("logging.handler.KEPT.inheritLevels", "false")
                .withValue("logging.handler.KEPT.level", "ERROR")
                .withValue("logging.handler.KEPT.level.com.sample", "TRACE")
                .withValue("logging.handler.KEPT.marker.SAMPLE", "ENABLED")
                .getOrCreateConfig());
        logger.info("info-after-update");
        logger.error("error-after-update");

        // then
        assertThat(loggingSystem.getHandlers()).containsExactly(handler);
        assertThat(contentOf(file))
                .contains("before-update", "error-after-update")
                .doesNotContain("info-after-update");
    }

    @Test
    @DisplayName("Test that an update never removes a handler that was added by code")
    void testUpdateKeepsHandlerThatWasAddedByCode(@TempDir final Path tempDir) {
        // given
        final Path file = tempDir.resolve("file.log");
        final Configuration configuration = emptyConfig().getOrCreateConfig();
        final Logger logger = installHandlers(configuration);
        final InMemoryHandler addedByCode = new InMemoryHandler(configuration);
        loggingSystem.addHandler(addedByCode);

        // when
        loggingSystem.update(fileHandler(emptyConfig(), "FILE", file).getOrCreateConfig());
        loggingSystem.update(emptyConfig().getOrCreateConfig());
        logger.info("after-update");

        // then
        assertThat(loggingSystem.getHandlers()).containsExactly(addedByCode);
        assertThat(addedByCode.getEvents())
                .extracting(event -> event.message().getMessage())
                .containsExactly("after-update");
    }

    @Test
    @DisplayName("Test that an update creates no handler if the handlers were not installed from the configuration")
    void testUpdateWithoutInstalledHandlersCreatesNone(@TempDir final Path tempDir) {
        // given
        final Path file = tempDir.resolve("file.log");
        loggingSystem = new LoggingSystem(emptyConfig().getOrCreateConfig());

        // when
        loggingSystem.update(fileHandler(emptyConfig(), "FILE", file).getOrCreateConfig());

        // then
        assertThat(loggingSystem.getHandlers()).isEmpty();
        assertThat(file).doesNotExist();
    }

    @Test
    @DisplayName("Test that an update skips a handler that can not be created and reports it once")
    void testUpdateSkipsHandlerThatCanNotBeCreated(@TempDir final Path tempDir) throws IOException {
        // given
        final Path file = tempDir.resolve("good.log");
        final Logger logger = installHandlers(emptyConfig().getOrCreateConfig());

        // when
        loggingSystem.update(brokenAndGoodHandler(tempDir, file).getOrCreateConfig());
        logger.info("after-update");

        // then
        assertThat(loggingSystem.getHandlers()).hasSize(1);
        assertThat(contentOf(file)).contains("after-update");
        assertThat(LoggingTestUtils.getEmergencyLoggerEvents(Level.ERROR))
                .extracting(event -> event.message().getMessage())
                .containsExactly("Unable to create logging handler 'BROKEN'");

        // when another property changes
        loggingSystem.update(brokenAndGoodHandler(tempDir, file)
                .withValue("logging.level", "TRACE")
                .getOrCreateConfig());

        // then the handler is not created again
        assertThat(loggingSystem.getHandlers()).hasSize(1);
        assertThat(LoggingTestUtils.getEmergencyLoggerEvents(Level.ERROR)).isEmpty();
    }

    @Test
    @DisplayName("Test that a disabled file handler does not create its file")
    void testDisabledHandlerDoesNotCreateItsFile(@TempDir final Path tempDir) {
        // given
        final Path file = tempDir.resolve("disabled.log");
        final Configuration configuration =
                fileHandler(emptyConfig(), "DISABLED", file, false).getOrCreateConfig();

        // when
        installHandlers(configuration);

        // then
        assertThat(loggingSystem.getHandlers()).isEmpty();
        assertThat(file).doesNotExist();
    }

    @Test
    @DisplayName("Test that installing the handlers twice creates every handler once")
    void testInstallHandlersTwiceCreatesHandlersOnce(@TempDir final Path tempDir) {
        // given
        final Path file = tempDir.resolve("file.log");
        installHandlers(fileHandler(emptyConfig(), "FILE", file).getOrCreateConfig());

        // when
        loggingSystem.installHandlers();

        // then
        assertThat(loggingSystem.getHandlers()).hasSize(1);
    }

    /**
     * Creates the logging system of the test and installs the handlers of the given configuration.
     *
     * @param configuration the configuration
     * @return a logger of the logging system
     */
    private Logger installHandlers(final Configuration configuration) {
        loggingSystem = new LoggingSystem(configuration);
        loggingSystem.installHandlers();
        return loggingSystem.getLogger(LOGGER_NAME);
    }

    /**
     * Flushes all handlers and reads the given log file.
     *
     * @param file the log file
     * @return the content of the file
     */
    private String contentOf(final Path file) throws IOException {
        loggingSystem.getHandlers().forEach(LogHandler::flush);
        return Files.readString(file);
    }

    private static TestConfigBuilder emptyConfig() {
        return LoggingTestUtils.getConfigBuilder();
    }

    private static TestConfigBuilder fileHandler(
            final TestConfigBuilder configBuilder, final String handlerName, final Path file) {
        return fileHandler(configBuilder, handlerName, file, true);
    }

    private static TestConfigBuilder fileHandler(
            final TestConfigBuilder configBuilder, final String handlerName, final Path file, final boolean enabled) {
        return configBuilder
                .withValue("logging.handler.%s.enabled".formatted(handlerName), String.valueOf(enabled))
                .withValue("logging.handler.%s.type".formatted(handlerName), "file")
                .withValue("logging.handler.%s.file".formatted(handlerName), file.toString());
    }

    private static TestConfigBuilder brokenAndGoodHandler(final Path tempDir, final Path goodFile) {
        return fileHandler(fileHandler(emptyConfig(), "BROKEN", tempDir.resolve("broken.log")), "GOOD", goodFile)
                .withValue("logging.handler.BROKEN.file-rolling.maxFileSize", "big");
    }
}
