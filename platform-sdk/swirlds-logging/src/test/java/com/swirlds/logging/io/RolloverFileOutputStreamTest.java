// SPDX-License-Identifier: Apache-2.0
package com.swirlds.logging.io;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.swirlds.base.test.fixtures.io.WithSystemError;
import com.swirlds.logging.api.extensions.event.LogEvent;
import com.swirlds.logging.api.internal.emergency.EmergencyLoggerImpl;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.CleanupMode;
import org.junit.jupiter.api.io.TempDir;

class RolloverFileOutputStreamTest {

    private static final String FILE_BASE_NAME = "testFile";
    private static final long MAX_FILE_SIZE = 1000; // 1 KB
    private static final boolean APPEND_TO_EXISTING = false;

    @TempDir(cleanup = CleanupMode.ALWAYS)
    private Path testFolder;

    @Test
    void testOldestFileIsDroppedWhenAllSlotsAreUsed() throws IOException {
        // given: a stream that keeps 3 rolled files
        final Path logFile = testFolder.resolve(FILE_BASE_NAME);
        try (OutputStream stream = new RolloverFileOutputStream(logFile, MAX_FILE_SIZE, true, 3)) {

            // when: 5 files are filled
            for (final char content : "ABCDE".toCharArray()) {
                stream.write(block(content));
            }
        }

        // then: the 3 newest files remain, the higher the index the newer the file
        assertEquals(new String(block('C')), Files.readString(rolledFile(0)));
        assertEquals(new String(block('D')), Files.readString(rolledFile(1)));
        assertEquals(new String(block('E')), Files.readString(rolledFile(2)));
        assertFalse(Files.exists(rolledFile(3)));
        assertEquals(0, Files.size(logFile));
    }

    @Test
    void testOldestFileIsDroppedAfterRestart() throws IOException {
        // given: 3 rolled files of an earlier run, and a stream that keeps 3 rolled files
        Files.writeString(rolledFile(0), "A");
        Files.writeString(rolledFile(1), "B");
        Files.writeString(rolledFile(2), "C");
        final Path logFile = testFolder.resolve(FILE_BASE_NAME);

        // when: one more file is filled
        try (OutputStream stream = new RolloverFileOutputStream(logFile, MAX_FILE_SIZE, true, 3)) {
            stream.write(block('D'));
        }

        // then: the oldest file is gone and the others moved down
        assertEquals("B", Files.readString(rolledFile(0)));
        assertEquals("C", Files.readString(rolledFile(1)));
        assertEquals(new String(block('D')), Files.readString(rolledFile(2)));
        assertFalse(Files.exists(rolledFile(3)));
    }

    @Test
    void testGapBetweenRolledFilesIsClosed() throws IOException {
        // given: the rolled files 0 and 2 of an earlier run, file 1 is missing
        Files.writeString(rolledFile(0), "A");
        Files.writeString(rolledFile(2), "C");
        final Path logFile = testFolder.resolve(FILE_BASE_NAME);

        // when: one more file is filled
        try (OutputStream stream = new RolloverFileOutputStream(logFile, MAX_FILE_SIZE, true, 3)) {
            stream.write(block('D'));
        }

        // then: no file is dropped and the files are in the order of their age
        assertEquals("A", Files.readString(rolledFile(0)));
        assertEquals("C", Files.readString(rolledFile(1)));
        assertEquals(new String(block('D')), Files.readString(rolledFile(2)));
    }

    @Test
    @WithSystemError // the failed rolls are reported on System.err
    void testFailedRollDoesNotStopWriting() throws IOException {
        // given: the only rolled file cannot be replaced, because it is a directory that is not empty
        final Path logFile = testFolder.resolve(FILE_BASE_NAME);
        final Path blocker = rolledFile(0);
        Files.createDirectory(blocker);
        Files.createFile(blocker.resolve("content"));
        EmergencyLoggerImpl.getInstance().publishLoggedEvents();

        try (OutputStream stream = new RolloverFileOutputStream(logFile, MAX_FILE_SIZE, true, 1)) {
            // when: two files are filled
            stream.write(block('A'));
            stream.write(block('B'));

            // then: everything is in the log file, and each failed roll was reported
            assertEquals(new String(block('A')) + new String(block('B')), Files.readString(logFile));
            final List<LogEvent> reported = EmergencyLoggerImpl.getInstance().publishLoggedEvents().stream()
                    .filter(event -> event.message().getMessage().contains(logFile.toString()))
                    .toList();
            assertEquals(2, reported.size());

            // when: the obstacle is gone and one more file is filled
            Files.delete(blocker.resolve("content"));
            Files.delete(blocker);
            stream.write(block('C'));

            // then: rolling works again
            assertEquals(
                    new String(block('A')) + new String(block('B')) + new String(block('C')),
                    Files.readString(rolledFile(0)));
            assertEquals(0, Files.size(logFile));
        }
    }

    @Test
    void testNoAppendKeepsTheExistingFileAsRolledFile() throws IOException {
        // given: a log file of an earlier run
        final Path logFile = testFolder.resolve(FILE_BASE_NAME);
        Files.writeString(logFile, "earlier run");

        // when: the stream is opened without append
        try (OutputStream stream = new RolloverFileOutputStream(logFile, MAX_FILE_SIZE, false, 2)) {
            stream.write("new run".getBytes(StandardCharsets.UTF_8));
        }

        // then: the earlier content is kept as a rolled file
        assertEquals("earlier run", Files.readString(rolledFile(0)));
        assertEquals("new run", Files.readString(logFile));
        assertFalse(Files.exists(rolledFile(1)));
    }

    @Test
    void testNoAppendWithoutExistingFileCreatesNoRolledFile() throws IOException {
        // given: no log file
        final Path logFile = testFolder.resolve(FILE_BASE_NAME);

        // when: the stream is opened without append
        try (OutputStream stream = new RolloverFileOutputStream(logFile, MAX_FILE_SIZE, false, 2)) {
            // then: there is nothing to roll
            assertTrue(Files.exists(logFile));
            assertFalse(Files.exists(rolledFile(0)));
        }
    }

    @Test
    void testWriteAfterCloseFails() throws IOException {
        // given: a closed stream
        final OutputStream stream =
                new RolloverFileOutputStream(testFolder.resolve(FILE_BASE_NAME), MAX_FILE_SIZE, true, 1);
        stream.close();

        // then: it does not open the file again
        assertThrows(IOException.class, () -> stream.write('c'));
        assertThrows(IOException.class, () -> stream.write(block('A')));
    }

    @Test
    public void tesSizeBaseRollingOverriding() throws IOException {
        // given: a RolloverFileOutputStream configure to roll by size with max 1 roll file.
        // when: Writing just enough data to trigger the rolling 3 times
        // then: there should only exist the index 0. The base file should contain the latest under limit write

        // given
        try (OutputStream rolloverOutputStream = new RolloverFileOutputStream(
                testFolder.resolve(FILE_BASE_NAME), MAX_FILE_SIZE, APPEND_TO_EXISTING, 1)) {

            // when
            // Write enough data to fill one file
            writeDataToOutputStream(rolloverOutputStream, "Some data to fill one file.", MAX_FILE_SIZE);
            // Write more data to trigger rolling
            writeDataToOutputStream(rolloverOutputStream, "More data to trigger rolling.", MAX_FILE_SIZE);
            writeDataToOutputStream(rolloverOutputStream, "More data to trigger rolling.", MAX_FILE_SIZE);

            // then
            // Verify the existence of the rolled file
            Path rolledFilePath = testFolder.resolve(FILE_BASE_NAME + ".0");
            assertTrue(Files.exists(rolledFilePath), "no file %s found".formatted(rolledFilePath.toString()));
            assertFalse(Files.exists(testFolder.resolve(FILE_BASE_NAME + ".1")));
            assertEquals(MAX_FILE_SIZE, rolledFilePath.toFile().length());
        }
    }

    @Test
    void testWriteArrayFlushAndClose() throws IOException {
        // Creating an instance of RolloverFileOutputStream
        // Writing data to the stream
        // Flushing the stream
        // Closing the stream
        // Verifying that the log file exists and contains the written data
        // The written data should be in the file

        // given:
        Path logFilePath = testFolder.resolve(FILE_BASE_NAME);
        RolloverFileOutputStream outputStream = new RolloverFileOutputStream(logFilePath, MAX_FILE_SIZE, true, 1);
        // when:
        outputStream.write("Test data".getBytes(), 5, 4);
        outputStream.flush();
        outputStream.close();
        // then:
        assertTrue(Files.exists(logFilePath));
        assertEquals("data", Files.readString(logFilePath));
    }

    @Test
    void testWriteFlushAndClose() throws IOException {
        // Creating an instance of RolloverFileOutputStream
        // Writing data to the stream
        // Flushing the stream
        // Closing the stream
        // Verifying that the log file exists and contains the written data
        // The written data should be in the file

        // given:
        Path logFilePath = testFolder.resolve(FILE_BASE_NAME);
        RolloverFileOutputStream outputStream = new RolloverFileOutputStream(logFilePath, MAX_FILE_SIZE, true, 1);

        // when:
        String testData = "Test data";
        writeDataToOutputStream(outputStream, testData.getBytes());
        outputStream.flush();
        outputStream.close();

        // then:
        assertTrue(Files.exists(logFilePath));
        assertEquals(testData, Files.readString(logFilePath));
    }

    @Test
    void testWriteSingleFlushAndClose() throws IOException {
        // Creating an instance of RolloverFileOutputStream
        // Writing data to the stream
        // Flushing the stream
        // Closing the stream
        // Verifying that the log file exists and contains the written data
        // The written data should be in the file

        // given:
        Path logFilePath = testFolder.resolve(FILE_BASE_NAME);
        RolloverFileOutputStream outputStream = new RolloverFileOutputStream(logFilePath, MAX_FILE_SIZE, true, 1);
        // when:
        outputStream.write('c');
        outputStream.flush();
        outputStream.close();
        // then:
        assertTrue(Files.exists(logFilePath));
        assertEquals("c", Files.readString(logFilePath));
    }

    @Test
    void testAppendWriteSingleFlushAndClose() throws IOException {
        // Creating an instance of RolloverFileOutputStream
        // Writing data to the stream with previously existing content and append mode on
        // Flushing the stream
        // Closing the stream
        // Verifying that the log file exists and contains the written data
        // both the previous data and the new written data should be in the file

        // given:
        Path logFilePath = testFolder.resolve(FILE_BASE_NAME);
        String initialContent = "Initial Content String\n";
        Files.writeString(logFilePath, initialContent);

        RolloverFileOutputStream outputStream =
                new RolloverFileOutputStream(logFilePath, initialContent.length() * 2 + 1, true, 1);

        // when:
        writeDataToOutputStream(outputStream, initialContent.getBytes(StandardCharsets.UTF_8));
        outputStream.flush();
        outputStream.close();

        // then:
        assertTrue(Files.exists(logFilePath));
        assertEquals(initialContent + initialContent, Files.readString(logFilePath));
    }

    @Test
    void testNoAppendWriteSingleFlushAndClose() throws IOException {
        // Creating an instance of RolloverFileOutputStream
        // Writing data to the stream with previously existing content and append mode off
        // Flushing the stream
        // Closing the stream
        // Verifying that the log file exists and contains the written data
        // only the new written data should be in the file

        // given
        Path logFilePath = testFolder.resolve(FILE_BASE_NAME);
        String initialContent = "Initial Content String\n";
        Files.writeString(logFilePath, initialContent);

        RolloverFileOutputStream outputStream =
                new RolloverFileOutputStream(logFilePath, initialContent.length() * 2 + 1, false, 1);

        // when
        writeDataToOutputStream(outputStream, initialContent.getBytes(StandardCharsets.UTF_8));
        outputStream.flush();
        outputStream.close();

        // then
        assertTrue(Files.exists(logFilePath));
        assertEquals(initialContent, Files.readString(logFilePath));
    }

    @Test
    void testUnwritableFile() throws IOException {
        // Creating an non-writable path
        // When used to instantiate a  RolloverFileOutputStream
        // Should throw an IllegalStateException

        Path logFilePath = testFolder.resolve(FILE_BASE_NAME + "_tmp");
        Files.createDirectory(logFilePath);

        // Attempt to write to the file and assert that an IllegalStateException is thrown
        assertThrows(IllegalStateException.class, () -> {
            // Try to write something to the file
            try (RolloverFileOutputStream v = new RolloverFileOutputStream(logFilePath, MAX_FILE_SIZE, true, 1)) {}
        });
    }

    private static void writeDataToOutputStream(final OutputStream outputStream, final String data, long dataSize)
            throws IOException {
        byte[] bytes = new byte[(int) dataSize];
        for (int i = 0; i < dataSize; i++) {
            bytes[i] = (byte) data.charAt(i % data.length());
        }
        outputStream.write(bytes);
        outputStream.flush();
    }

    private static void writeDataToOutputStream(final OutputStream outputStream, final byte[] initialContent)
            throws IOException {
        outputStream.write(initialContent);
    }

    /**
     * Returns the path of the rolled file with the given index.
     */
    private Path rolledFile(final int index) {
        return testFolder.resolve(FILE_BASE_NAME + "." + index);
    }

    /**
     * Returns as many bytes as fit into one file, all with the given content.
     */
    private static byte[] block(final char content) {
        final byte[] bytes = new byte[(int) MAX_FILE_SIZE];
        Arrays.fill(bytes, (byte) content);
        return bytes;
    }
}
