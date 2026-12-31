// SPDX-License-Identifier: Apache-2.0
package com.swirlds.logging.console;

import static org.assertj.core.api.Assertions.assertThat;

import com.swirlds.base.test.fixtures.io.SystemOutProvider;
import com.swirlds.base.test.fixtures.io.WithSystemOut;
import com.swirlds.config.api.Configuration;
import com.swirlds.logging.api.Level;
import com.swirlds.logging.api.extensions.event.LogEvent;
import com.swirlds.logging.api.internal.event.SimpleLogEventFactory;
import com.swirlds.logging.api.internal.event.SimpleLogMessage;
import com.swirlds.logging.test.fixtures.util.LoggingTestUtils;
import edu.umd.cs.findbugs.annotations.Nullable;
import jakarta.inject.Inject;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

@WithSystemOut
class ConsoleHandlerTest {

    /**
     * How every line of an INFO statement starts in these tests.
     */
    private static final String LINE_START = "1000 " + Level.INFO.nameWithFixedSize() + " [main] test - ";

    @Inject
    SystemOutProvider systemOutProvider;

    @Test
    void testLinesWithNonAsciiCharactersAreComplete() {
        // given: a console handler. It is created inside the test, so that it writes to the captured System.out
        final ConsoleHandler handler = new ConsoleHandler("console", configuration());

        // when: two messages with characters that need more than one byte in UTF-8
        handler.handle(event(Level.INFO, "Grüße aus Zürich ✓", null));
        handler.handle(event(Level.INFO, "日本語のメッセージ", null));

        // then: both lines are complete
        final List<String> lines = systemOutProvider.getLines().toList();
        assertThat(lines).containsExactly(LINE_START + "Grüße aus Zürich ✓", LINE_START + "日本語のメッセージ");
    }

    @Test
    void testStackTraceWithNonAsciiCharactersIsComplete() {
        // given
        final ConsoleHandler handler = new ConsoleHandler("console", configuration());

        // when
        handler.handle(event(Level.ERROR, "failed", new IllegalStateException("ungültiger Zustand")));
        handler.handle(event(Level.INFO, "next statement", null));

        // then: the stack trace is not cut off, so the next statement starts on its own line
        final List<String> lines = systemOutProvider.getLines().toList();
        assertThat(lines).anyMatch(line -> line.contains("IllegalStateException: ungültiger Zustand"));
        assertThat(lines.getLast()).isEqualTo(LINE_START + "next statement");
    }

    private static Configuration configuration() {
        return LoggingTestUtils.getConfigBuilder()
                .withValue("logging.handler.console.type", "console")
                .withValue("logging.handler.console.enabled", "true")
                .withValue("logging.handler.console.formatTimestamp", "false")
                .getOrCreateConfig();
    }

    private static LogEvent event(final Level level, final String message, @Nullable final Throwable throwable) {
        return new SimpleLogEventFactory()
                .createLogEvent(level, "test", "main", 1000L, new SimpleLogMessage(message), throwable, null, Map.of());
    }
}
