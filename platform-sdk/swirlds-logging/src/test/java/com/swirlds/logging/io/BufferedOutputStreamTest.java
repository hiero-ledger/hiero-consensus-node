// SPDX-License-Identifier: Apache-2.0
package com.swirlds.logging.io;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

public class BufferedOutputStreamTest {

    @Test
    void testWriteSingleByte() throws IOException {
        // Given
        ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
        try (BufferedOutputStream bufferedOutputStream = new BufferedOutputStream(outputStream, 10)) {
            // When
            bufferedOutputStream.write('A');
        }

        // Then
        assertThat(outputStream.toString()).isEqualTo("A");
    }

    @Test
    void testWriteByteArray() throws IOException {
        // Given
        ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
        byte[] bytes = "Hello, Swirlds!".getBytes(StandardCharsets.UTF_8);
        try (BufferedOutputStream bufferedOutputStream = new BufferedOutputStream(outputStream, 10)) {
            // When
            bufferedOutputStream.write(bytes);
        }

        // Then
        assertThat(outputStream.toString()).isEqualTo("Hello, Swirlds!");
    }

    @Test
    void testWriteByteArrayWithOffsetAndLength() throws IOException {
        // Given
        ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
        byte[] bytes = "Hello, Swirlds!".getBytes(StandardCharsets.UTF_8);
        try (BufferedOutputStream bufferedOutputStream = new BufferedOutputStream(outputStream, 10)) {
            // When
            bufferedOutputStream.write(bytes, 7, 7);
        }

        // Then
        assertThat(outputStream.toString()).isEqualTo("Swirlds");
    }

    @Test
    void testFlush() throws IOException {
        // Given
        ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
        try (BufferedOutputStream bufferedOutputStream = new BufferedOutputStream(outputStream, 10)) {

            // When
            bufferedOutputStream.write('A');
            bufferedOutputStream.flush();

            // Then
            assertThat(outputStream.toString()).isEqualTo("A");
        }
    }

    @Test
    void testWriteNoFlush() throws IOException {
        // Given
        ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
        try (BufferedOutputStream bufferedOutputStream = new BufferedOutputStream(outputStream, 1); ) {

            // When / Then
            bufferedOutputStream.write('A');
            assertThat(outputStream.size()).isEqualTo(0);
            bufferedOutputStream.write('B');
            assertThat(outputStream.size()).isEqualTo(2);
            assertThat(outputStream.toString()).isEqualTo("AB");
        }
    }

    @Test
    void testWriteNoFlushArray() throws IOException {
        // Given
        ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
        try (BufferedOutputStream bufferedOutputStream = new BufferedOutputStream(outputStream, 7); ) {

            // When / Then
            final byte[] a = "Hello ".getBytes(StandardCharsets.UTF_8);
            final byte[] b = "Swirlds!".getBytes(StandardCharsets.UTF_8);
            bufferedOutputStream.write(a);
            assertThat(outputStream.size()).isEqualTo(0);
            bufferedOutputStream.write(b);
            assertThat(outputStream.size()).isEqualTo(14);
            assertThat(outputStream.toString()).isEqualTo("Hello Swirlds!");
        }
    }

    @Test
    void testClose() throws IOException {
        // Given
        final AtomicBoolean underlyingCloseWasCalled = new AtomicBoolean();
        ByteArrayOutputStream outputStream = new ByteArrayOutputStream() {
            // Small hack so we don't add mockito dependency
            @Override
            public void close() throws IOException {
                super.close();
                underlyingCloseWasCalled.set(true);
            }
        };
        BufferedOutputStream bufferedOutputStream = new BufferedOutputStream(outputStream, 10);

        // When
        bufferedOutputStream.close();

        // Then
        assertThat(outputStream.toString()).isEmpty();
        assertTrue(underlyingCloseWasCalled.get());
    }

    @Test
    void testWriteAfterCloseIsRejected() throws IOException {
        // Given
        final ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
        final BufferedOutputStream bufferedOutputStream = new BufferedOutputStream(outputStream, 10);
        bufferedOutputStream.write("before".getBytes(StandardCharsets.UTF_8));
        bufferedOutputStream.close();

        // When / Then
        final byte[] late = "late".getBytes(StandardCharsets.UTF_8);
        assertThrows(IOException.class, () -> bufferedOutputStream.write(late));
        assertThrows(IOException.class, () -> bufferedOutputStream.write(late, 0, late.length));
        assertThrows(IOException.class, () -> bufferedOutputStream.write('L'));
        bufferedOutputStream.flush();
        assertThat(outputStream.toString()).isEqualTo("before");
    }

    @Test
    void testCloseTwiceClosesUnderlyingStreamOnce() throws IOException {
        // Given
        final AtomicInteger underlyingCloseCalls = new AtomicInteger();
        final ByteArrayOutputStream outputStream = new ByteArrayOutputStream() {
            @Override
            public void close() throws IOException {
                super.close();
                underlyingCloseCalls.incrementAndGet();
            }
        };
        final BufferedOutputStream bufferedOutputStream = new BufferedOutputStream(outputStream, 10);
        bufferedOutputStream.write('A');

        // When
        bufferedOutputStream.close();
        bufferedOutputStream.close();

        // Then
        assertThat(outputStream.toString()).isEqualTo("A");
        assertThat(underlyingCloseCalls).hasValue(1);
    }

    @Test
    void testCloseClosesUnderlyingStreamIfBufferCanNotBeWritten() throws IOException {
        // Given
        final AtomicBoolean underlyingCloseWasCalled = new AtomicBoolean();
        final OutputStream outputStream = new OutputStream() {
            @Override
            public void write(final int b) throws IOException {
                throw new IOException("disk full");
            }

            @Override
            public void close() {
                underlyingCloseWasCalled.set(true);
            }
        };
        final BufferedOutputStream bufferedOutputStream = new BufferedOutputStream(outputStream, 10);
        bufferedOutputStream.write('A');

        // When / Then
        assertThrows(IOException.class, bufferedOutputStream::close);
        assertTrue(underlyingCloseWasCalled.get());
    }

    @Test
    void testWriteDuringCloseIsWrittenOrRejected() throws Exception {
        // Given: an underlying stream that counts its bytes and fails after its close, like a file
        final AtomicLong underlyingBytes = new AtomicLong();
        final AtomicBoolean underlyingClosed = new AtomicBoolean();
        final OutputStream outputStream = new OutputStream() {
            @Override
            public void write(final int b) throws IOException {
                write(new byte[] {(byte) b}, 0, 1);
            }

            @Override
            public void write(final byte[] bytes, final int offset, final int length) throws IOException {
                if (underlyingClosed.get()) {
                    throw new IOException("Stream Closed");
                }
                underlyingBytes.addAndGet(length);
            }

            @Override
            public void close() {
                underlyingClosed.set(true);
            }
        };
        final BufferedOutputStream bufferedOutputStream = new BufferedOutputStream(outputStream, 1024);
        final byte[] line = "a line of a log file\n".getBytes(StandardCharsets.UTF_8);
        final int threadCount = 4;
        final int linesPerThread = 20_000;
        final CountDownLatch halfWritten = new CountDownLatch(threadCount);
        final AtomicLong acceptedLines = new AtomicLong();
        final List<Thread> threads = new ArrayList<>();
        for (int t = 0; t < threadCount; t++) {
            final Thread thread = new Thread(() -> {
                long accepted = 0;
                for (int i = 0; i < linesPerThread; i++) {
                    try {
                        bufferedOutputStream.write(line);
                        accepted++;
                    } catch (final IOException e) {
                        // rejected, because the stream is closed
                    }
                    if (i == linesPerThread / 2) {
                        halfWritten.countDown();
                    }
                }
                acceptedLines.addAndGet(accepted);
            });
            threads.add(thread);
            thread.start();
        }

        // When: the stream is closed while all threads write
        halfWritten.await();
        bufferedOutputStream.close();
        for (final Thread thread : threads) {
            thread.join();
        }

        // Then: every line that the stream accepted reached the underlying stream
        assertThat(acceptedLines.get()).isLessThan((long) threadCount * linesPerThread);
        assertThat(underlyingBytes.get()).isEqualTo(acceptedLines.get() * line.length);
    }

    @Test
    void testInvalidBufferCapacity() {
        // Given
        ByteArrayOutputStream outputStream = new ByteArrayOutputStream();

        // When / Then
        assertThrows(IllegalArgumentException.class, () -> new BufferedOutputStream(outputStream, 0));
    }
}
