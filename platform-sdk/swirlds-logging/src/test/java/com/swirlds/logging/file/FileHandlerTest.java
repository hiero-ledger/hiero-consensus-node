// SPDX-License-Identifier: Apache-2.0
package com.swirlds.logging.file;

import static org.assertj.core.api.Assertions.assertThat;

import com.swirlds.base.test.fixtures.io.WithSystemError;
import com.swirlds.config.api.Configuration;
import com.swirlds.logging.api.Level;
import com.swirlds.logging.api.extensions.event.LogEvent;
import com.swirlds.logging.api.internal.emergency.EmergencyLoggerImpl;
import com.swirlds.logging.api.internal.event.SimpleLogEventFactory;
import com.swirlds.logging.test.fixtures.util.LoggingTestUtils;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@WithSystemError
class FileHandlerTest {

    private static final String HANDLER_NAME = "FILE";

    @BeforeEach
    void cleanupBefore() {
        // reset the emergency logger to remove messages from previous tests
        EmergencyLoggerImpl.getInstance().publishLoggedEvents();
    }

    @ParameterizedTest(name = "buffered={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("Test that an event that arrives after the stop goes to the emergency logger")
    void testEventAfterStopGoesToEmergencyLogger(final boolean buffered, @TempDir final Path tempDir)
            throws IOException {
        // given
        final Path file = tempDir.resolve("stopped.log");
        final FileHandler handler = new FileHandler(HANDLER_NAME, configuration(file), buffered);
        handler.handle(event("before-stop"));

        // when
        // a thread that logs while a reload removes the handler can still hold it
        handler.stopAndFinalize();
        handler.handle(event("after-stop"));
        handler.flush();
        handler.stopAndFinalize();

        // then
        assertThat(Files.readString(file)).contains("before-stop").doesNotContain("after-stop");
        // the event and nothing else: it is no failure, so there is no report of one
        final List<LogEvent> emergencyEvents = EmergencyLoggerImpl.getInstance().publishLoggedEvents();
        assertThat(emergencyEvents)
                .extracting(emergencyEvent -> emergencyEvent.message().getMessage())
                .containsExactly("after-stop");
    }

    private static Configuration configuration(final Path file) {
        return LoggingTestUtils.getConfigBuilder()
                .withValue("logging.handler.%s.enabled".formatted(HANDLER_NAME), "true")
                .withValue("logging.handler.%s.type".formatted(HANDLER_NAME), "file")
                .withValue("logging.handler.%s.file".formatted(HANDLER_NAME), file.toString())
                .getOrCreateConfig();
    }

    private static LogEvent event(final String message) {
        return new SimpleLogEventFactory().createLogEvent(Level.INFO, "test.Class", message);
    }
}
