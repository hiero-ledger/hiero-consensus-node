// SPDX-License-Identifier: Apache-2.0
package com.swirlds.virtualmap.sync.streams;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.hedera.pbj.runtime.io.DataEncodingException;
import com.hedera.pbj.runtime.io.stream.ReadableStreamingData;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.UncheckedIOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class FrameHeaderTest {

    @ParameterizedTest
    @CsvSource({
        "0, 1",
        "1, 1",
        "126, 1",
        "127, 2",
        "16382, 2",
        "16383, 3",
        "2097150, 3",
        "2097151, 4",
        "268435454, 4",
        "268435455, 5",
        "2147483646, 5"
    })
    @DisplayName("A message length round-trips, and its header is as long as the length plus one needs")
    void roundTrip(final int length, final int headerSize) throws IOException {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        FrameHeaderTestUtils.writeHeader(out, length);
        assertEquals(headerSize, out.size());

        final byte[] buffer = new byte[FrameHeader.MAX_SIZE];
        assertEquals(headerSize, FrameHeader.encode(buffer, length));

        final ByteArrayInputStream in = new ByteArrayInputStream(out.toByteArray());
        assertEquals(length, FrameHeader.read(new ReadableStreamingData(in)));
        assertEquals(0, in.available());
    }

    @Test
    @DisplayName("The end of stream header is a single zero byte")
    void endOfStream() throws IOException {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        FrameHeader.writeEndOfStream(out);
        assertArrayEquals(new byte[] {0}, out.toByteArray());
        assertEquals(FrameHeader.END_OF_STREAM, FrameHeader.read(streamOf(out.toByteArray())));
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, Integer.MIN_VALUE, Integer.MAX_VALUE})
    @DisplayName("A length that doesn't fit the header is rejected")
    void wrongLength(final int length) {
        assertThrows(IllegalArgumentException.class, () -> FrameHeader.encode(new byte[FrameHeader.MAX_SIZE], length));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "80", "FF FF"})
    @DisplayName("A stream that ends inside a header fails")
    void streamEndsInsideHeader(final String header) {
        final UncheckedIOException e =
                assertThrows(UncheckedIOException.class, () -> FrameHeader.read(streamOf(bytes(header))));
        assertInstanceOf(EOFException.class, e.getCause());
    }

    @Test
    @DisplayName("A header longer than a varint fails")
    void headerTooLong() {
        final byte[] header = bytes("80 80 80 80 80 80 80 80 80 80 01");
        assertThrows(DataEncodingException.class, () -> FrameHeader.read(streamOf(header)));
    }

    @Test
    @DisplayName("A padded header in range is accepted")
    void paddedHeader() {
        // 1, padded to six bytes: an empty message
        assertEquals(0, FrameHeader.read(streamOf(bytes("81 80 80 80 80 00"))));
    }

    @Test
    @DisplayName("The largest header is Integer.MAX_VALUE")
    void largestHeader() {
        // Four full groups, then 0x07
        assertEquals(Integer.MAX_VALUE - 1, FrameHeader.read(streamOf(bytes("FF FF FF FF 07"))));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                // Integer.MAX_VALUE + 1
                "80 80 80 80 08",
                // 2^35, a valid varint one byte longer than any header
                "80 80 80 80 80 01",
                // -1 as a ten-byte varint
                "FF FF FF FF FF FF FF FF FF 01"
            })
    @DisplayName("A header above Integer.MAX_VALUE fails")
    void headerOutOfRange(final String header) {
        assertThrows(DataEncodingException.class, () -> FrameHeader.read(streamOf(bytes(header))));
    }

    @Test
    @DisplayName("Consecutive headers are read one at a time")
    void consecutiveHeaders() throws IOException {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        FrameHeaderTestUtils.writeHeader(out, 300);
        FrameHeaderTestUtils.writeHeader(out, 5);
        FrameHeader.writeEndOfStream(out);

        final ReadableStreamingData in = streamOf(out.toByteArray());
        assertEquals(300, FrameHeader.read(in));
        assertEquals(5, FrameHeader.read(in));
        assertEquals(FrameHeader.END_OF_STREAM, FrameHeader.read(in));
    }

    /// Wraps bytes the way [AsyncInputStream] wraps its socket stream.
    private static ReadableStreamingData streamOf(final byte[] bytes) {
        return new ReadableStreamingData(new ByteArrayInputStream(bytes));
    }

    /// Parses space-separated hex bytes.
    private static byte[] bytes(final String hex) {
        if (hex.isEmpty()) {
            return new byte[0];
        }
        final String[] parts = hex.split(" ");
        final byte[] result = new byte[parts.length];
        for (int i = 0; i < parts.length; i++) {
            result[i] = (byte) Integer.parseInt(parts[i], 16);
        }
        return result;
    }
}
