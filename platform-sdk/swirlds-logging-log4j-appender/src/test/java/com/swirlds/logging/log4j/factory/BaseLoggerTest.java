// SPDX-License-Identifier: Apache-2.0
package com.swirlds.logging.log4j.factory;

import static org.assertj.core.api.Assertions.assertThat;

import com.swirlds.logging.api.Level;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class BaseLoggerTest {

    @ParameterizedTest
    @CsvSource({"FATAL, ERROR", "ERROR, ERROR", "WARN, WARN", "INFO, INFO", "DEBUG, DEBUG", "TRACE, TRACE"})
    void convertLevel(final String log4jLevel, final Level expectedLevel) {
        // given
        final org.apache.logging.log4j.Level level = org.apache.logging.log4j.Level.getLevel(log4jLevel);

        // when
        final Level convertedLevel = BaseLogger.convertLevel(level);

        // then
        assertThat(convertedLevel).isEqualTo(expectedLevel);
    }
}
