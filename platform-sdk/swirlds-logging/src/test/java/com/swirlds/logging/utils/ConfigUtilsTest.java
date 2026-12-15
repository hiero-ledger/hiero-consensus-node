// SPDX-License-Identifier: Apache-2.0
package com.swirlds.logging.utils;

import static org.assertj.core.api.Assertions.assertThat;

import com.swirlds.logging.utils.ConfigUtils.DataSize;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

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
}
