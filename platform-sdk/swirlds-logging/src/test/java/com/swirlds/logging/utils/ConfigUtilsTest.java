// SPDX-License-Identifier: Apache-2.0
package com.swirlds.logging.utils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.swirlds.config.api.Configuration;
import com.swirlds.logging.api.internal.level.ConfigLevel;
import com.swirlds.logging.test.fixtures.util.LoggingTestUtils;
import com.swirlds.logging.utils.ConfigUtils.DataSize;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class ConfigUtilsTest {

    @ParameterizedTest
    @CsvSource({
        "5, 5",
        "50, 50",
        "500, 500",
        "5kb, 5120",
        "5 KB, 5120",
        "500kb, 512000",
        "1mb, 1048576",
        "1 GB, 1073741824",
        "1tb, 1099511627776"
    })
    void testDataSizeIsParsed(final String value, final long expectedBytes) {
        assertThat(DataSize.parseFrom(value).asBytes()).isEqualTo(expectedBytes);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "00", "0kb", "0 MB", "-5", "-1gb"})
    void testDataSizeBelowOneIsRejected(final String value) {
        assertThatThrownBy(() -> DataSize.parseFrom(value))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("'" + value + "'");
    }

    @Test
    void testMalformedValueNamesItsProperty() {
        final Configuration configuration = LoggingTestUtils.getConfigBuilder()
                .withValue("logging.level.com.sample", "DEBG")
                .getOrCreateConfig();

        assertThatThrownBy(() -> ConfigUtils.configValueOrElse(
                        configuration, "logging.level.com.sample", ConfigLevel.class, ConfigLevel.UNDEFINED))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("'logging.level.com.sample'");
    }
}
