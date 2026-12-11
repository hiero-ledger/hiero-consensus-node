// SPDX-License-Identifier: Apache-2.0
package com.swirlds.logging;

import com.swirlds.base.test.fixtures.io.WithSystemError;
import com.swirlds.logging.api.Level;
import com.swirlds.logging.api.Logger;
import com.swirlds.logging.api.Loggers;
import com.swirlds.logging.api.extensions.event.LogEvent;
import com.swirlds.logging.api.internal.emergency.EmergencyLoggerImpl;
import com.swirlds.logging.test.fixtures.LoggingMirror;
import com.swirlds.logging.test.fixtures.WithLoggingMirror;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

// Some tests pass null on purpose. The emergency logger reports each of these calls on System.err.
// System.err must be captured before the logging mirror starts the default logging system, which prints on startup.
@WithSystemError
@WithLoggingMirror
public class LoggersTest {

    @Inject
    LoggingMirror loggingMirror;

    @AfterEach
    void clearEmergencyLogger() {
        // the emergency logger also queues what it reports; drop the queue so that later tests do not see it
        EmergencyLoggerImpl.getInstance().publishLoggedEvents();
    }

    @Test
    void testLoggerCreationByName() {
        // given
        final String loggerName = "testLoggerCreationByName";

        // when
        final Logger logger = Loggers.getLogger(loggerName);

        // then
        Assertions.assertEquals(loggerName, logger.getName());
    }

    @Test
    void testLoggerCreationByNullName() {
        // given
        final String loggerName = null;

        // when
        final Logger logger = Loggers.getLogger(loggerName);

        // then
        Assertions.assertEquals("", logger.getName());
    }

    @Test
    void testLoggerCreationByClass() {
        // given
        final Class clazz = LoggersTest.class;

        // when
        final Logger logger = Loggers.getLogger(clazz);

        // then
        Assertions.assertEquals(clazz.getName(), logger.getName());
    }

    @Test
    void testLoggerCreationByNullClass() {
        // given
        final Class clazz = null;

        // when
        final Logger logger = Loggers.getLogger(clazz);

        // then
        Assertions.assertEquals("", logger.getName());
    }

    @Test
    void testLoggerCreationByClassReturnsUseableLogger() {
        // given
        final Class clazz = LoggersTest.class;
        final Logger logger = Loggers.getLogger(clazz);

        // when
        logger.error("test");

        // then
        Assertions.assertEquals(1, loggingMirror.getEventCount());
        final LogEvent event = loggingMirror.getEvents().get(0);
        Assertions.assertEquals(clazz.getName(), event.loggerName());
        Assertions.assertEquals(Thread.currentThread().getName(), event.threadName());
        Assertions.assertEquals(Level.ERROR, event.level());
    }

    @Test
    void testLoggerCreationByNameReturnsUseableLogger() {
        // given
        final String loggerName = "testLoggerCreationByName";
        final Logger logger = Loggers.getLogger(loggerName);

        // when
        logger.error("test");

        // then
        Assertions.assertEquals(1, loggingMirror.getEventCount());
        final LogEvent event = loggingMirror.getEvents().get(0);
        Assertions.assertEquals(loggerName, event.loggerName());
        Assertions.assertEquals(Thread.currentThread().getName(), event.threadName());
        Assertions.assertEquals(Level.ERROR, event.level());
    }
}
