// SPDX-License-Identifier: Apache-2.0
package com.swirlds.logging.io;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.swirlds.base.test.fixtures.io.WithSystemError;
import com.swirlds.logging.api.internal.emergency.EmergencyLoggerImpl;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.CleanupMode;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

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
            assertEquals(2, reportedFor(logFile).size());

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
    @WithSystemError // the failed roll is reported on System.err
    void testFailedRollWithSeveralRolledFilesMovesNoFile() throws IOException {
        // given: all rolled files exist, and the oldest cannot be replaced, because it is a directory that is not empty
        final Path logFile = testFolder.resolve(FILE_BASE_NAME);
        final Path blocker = rolledFile(0);
        Files.createDirectory(blocker);
        Files.createFile(blocker.resolve("content"));
        Files.writeString(rolledFile(1), "B");
        EmergencyLoggerImpl.getInstance().publishLoggedEvents();

        try (OutputStream stream = new RolloverFileOutputStream(logFile, MAX_FILE_SIZE, true, 2)) {
            // when: one file is filled
            stream.write(block('C'));

            // then: the roll failed, no file was moved, and the content is still in the log file
            assertEquals(1, reportedFor(logFile).size());
            assertTrue(Files.isDirectory(blocker));
            assertEquals("B", Files.readString(rolledFile(1)));
            assertEquals(new String(block('C')), Files.readString(logFile));

            // when: the obstacle is gone and one more file is filled
            Files.delete(blocker.resolve("content"));
            Files.delete(blocker);
            stream.write(block('D'));

            // then: rolling works again
            assertEquals("B", Files.readString(rolledFile(0)));
            assertEquals(new String(block('C')) + new String(block('D')), Files.readString(rolledFile(1)));
            assertEquals(0, Files.size(logFile));
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS) // an open file cannot be deleted there
    @WithSystemError // the failed roll is reported on System.err
    void testRollWithoutLogFileDropsNoRolledFile() throws IOException {
        // given: all rolled files exist
        Files.writeString(rolledFile(0), "A");
        Files.writeString(rolledFile(1), "B");
        final Path logFile = testFolder.resolve(FILE_BASE_NAME);
        EmergencyLoggerImpl.getInstance().publishLoggedEvents();

        try (OutputStream stream = new RolloverFileOutputStream(logFile, MAX_FILE_SIZE, true, 2)) {
            // when: the log file is deleted from outside, and one file is filled
            Files.delete(logFile);
            stream.write(block('C'));

            // then: the roll failed, and it dropped no rolled file
            assertEquals(1, reportedFor(logFile).size());
            assertEquals("A", Files.readString(rolledFile(0)));
            assertEquals("B", Files.readString(rolledFile(1)));

            // when: one more file is filled
            stream.write(block('D'));

            // then: the stream wrote to a new log file, and rolling works again
            assertEquals("B", Files.readString(rolledFile(0)));
            assertEquals(new String(block('D')), Files.readString(rolledFile(1)));
            assertEquals(0, Files.size(logFile));
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS) // a directory with an open file cannot be moved there
    @WithSystemError // the failures are reported on System.err
    void testWriteOpensTheLogFileThatARollCouldNotOpen() throws IOException {
        // given: a stream whose directory is moved away
        final Path directory = Files.createDirectory(testFolder.resolve("logs"));
        final Path movedDirectory = testFolder.resolve("moved");
        final Path logFile = directory.resolve(FILE_BASE_NAME);
        EmergencyLoggerImpl.getInstance().publishLoggedEvents();

        try (OutputStream stream = new RolloverFileOutputStream(logFile, MAX_FILE_SIZE, true, 1)) {
            Files.move(directory, movedDirectory);

            // when: one file is filled
            stream.write(block('A'));

            // then: the roll failed and the log file could not be opened. The report of the roll does not claim
            // that logging continues
            final List<String> reported = reportedFor(logFile);
            assertEquals(2, reported.size());
            assertTrue(reported.get(0).startsWith("Unable to roll log file"));
            assertFalse(reported.get(0).contains("Logging continues"));
            assertTrue(reported.get(1).startsWith("Unable to open log file"));

            // then: the next write fails, because there is still no log file
            assertThrows(IOException.class, () -> stream.write(block('B')));

            // when: the directory is back and one more file is filled
            Files.move(movedDirectory, directory);
            stream.write(block('C'));

            // then: the write opened the log file again, and rolling works
            assertEquals(
                    new String(block('A')) + new String(block('C')),
                    Files.readString(directory.resolve(FILE_BASE_NAME + ".0")));
            assertEquals(0, Files.size(logFile));
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS) // creating a link needs a privilege there
    @WithSystemError // a failed roll would be reported on System.err
    void testLinkWithoutTargetUsesItsIndex() throws IOException {
        // given: the oldest rolled file is a link whose target is missing, the next one is a file
        Files.createSymbolicLink(rolledFile(0), testFolder.resolve("missing"));
        Files.writeString(rolledFile(1), "B");
        final Path logFile = testFolder.resolve(FILE_BASE_NAME);
        EmergencyLoggerImpl.getInstance().publishLoggedEvents();

        try (OutputStream stream = new RolloverFileOutputStream(logFile, MAX_FILE_SIZE, true, 3)) {
            // when: one file is filled
            stream.write(block('C'));

            // then: the roll succeeded, and the link kept its index
            assertEquals(List.of(), reportedFor(logFile));
            assertTrue(Files.isSymbolicLink(rolledFile(0)));
            assertEquals("B", Files.readString(rolledFile(1)));
            assertEquals(new String(block('C')), Files.readString(rolledFile(2)));

            // when: one more file is filled
            stream.write(block('D'));

            // then: the link was the oldest rolled file and is dropped
            assertEquals(List.of(), reportedFor(logFile));
            assertEquals("B", Files.readString(rolledFile(0)));
            assertEquals(new String(block('C')), Files.readString(rolledFile(1)));
            assertEquals(new String(block('D')), Files.readString(rolledFile(2)));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1, Integer.MIN_VALUE})
    @WithSystemError // the replaced number is reported on System.err
    void testNumberOfRolledFilesBelowOneIsTreatedAsOne(final int maxFiles) throws IOException {
        // given: a stream that asks for less than one rolled file
        final Path logFile = testFolder.resolve(FILE_BASE_NAME);
        EmergencyLoggerImpl.getInstance().publishLoggedEvents();

        // when: 2 files are filled
        try (OutputStream stream = new RolloverFileOutputStream(logFile, MAX_FILE_SIZE, true, maxFiles)) {
            stream.write(block('A'));
            stream.write(block('B'));
        }

        // then: one rolled file is kept, and the replaced number was reported
        assertEquals(new String(block('B')), Files.readString(rolledFile(0)));
        assertFalse(Files.exists(rolledFile(1)));
        assertEquals(1, reportedFor(logFile).size());
    }

    @Test
    @WithSystemError // the replaced number is reported on System.err
    void testNumberOfRolledFilesAboveTheLimitIsTreatedAsTheLimit() throws IOException {
        // given: as many rolled files of an earlier run as the limit allows
        final int limit = RolloverFileOutputStream.MAX_ROLLED_FILES;
        for (int i = 0; i < limit; i++) {
            Files.writeString(rolledFileOfTheLimit(i), String.valueOf(i));
        }
        final Path logFile = testFolder.resolve(FILE_BASE_NAME);
        EmergencyLoggerImpl.getInstance().publishLoggedEvents();

        // when: a stream that asks for one rolled file more fills one file
        try (OutputStream stream = new RolloverFileOutputStream(logFile, MAX_FILE_SIZE, true, limit + 1)) {
            stream.write(block('A'));
        }

        // then: the oldest file is gone, the others moved down, and the replaced number was reported
        assertEquals("1", Files.readString(rolledFileOfTheLimit(0)));
        assertEquals(String.valueOf(limit - 1), Files.readString(rolledFileOfTheLimit(limit - 2)));
        assertEquals(new String(block('A')), Files.readString(rolledFileOfTheLimit(limit - 1)));
        assertFalse(Files.exists(rolledFileOfTheLimit(limit)));
        assertEquals(1, reportedFor(logFile).size());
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
    void testNoAppendWithEmptyFileCreatesNoRolledFile() throws IOException {
        // given: an empty log file
        final Path logFile = testFolder.resolve(FILE_BASE_NAME);
        Files.createFile(logFile);

        // when: the stream is opened without append
        try (OutputStream stream = new RolloverFileOutputStream(logFile, MAX_FILE_SIZE, false, 2)) {
            // then: there is nothing to roll
            assertTrue(Files.exists(logFile));
            assertFalse(Files.exists(rolledFile(0)));
        }
    }

    @Test
    void testNoAppendDropsTheOldestFileWhenAllSlotsAreUsed() throws IOException {
        // given: a log file and all rolled files of an earlier run
        Files.writeString(rolledFile(0), "A");
        Files.writeString(rolledFile(1), "B");
        final Path logFile = testFolder.resolve(FILE_BASE_NAME);
        Files.writeString(logFile, "earlier run");

        // when: the stream is opened without append
        try (OutputStream stream = new RolloverFileOutputStream(logFile, MAX_FILE_SIZE, false, 2)) {
            stream.write("new run".getBytes(StandardCharsets.UTF_8));
        }

        // then: the oldest file is gone, and the earlier content is the newest rolled file
        assertEquals("B", Files.readString(rolledFile(0)));
        assertEquals("earlier run", Files.readString(rolledFile(1)));
        assertEquals("new run", Files.readString(logFile));
        assertFalse(Files.exists(rolledFile(2)));
    }

    @Test
    @WithSystemError // the failed roll is reported on System.err
    void testNoAppendKeepsTheContentWhenTheRollFails() throws IOException {
        // given: a log file of an earlier run, and the only rolled file cannot be replaced, because it is a
        // directory that is not empty
        final Path logFile = testFolder.resolve(FILE_BASE_NAME);
        Files.writeString(logFile, "earlier run");
        final Path blocker = rolledFile(0);
        Files.createDirectory(blocker);
        Files.createFile(blocker.resolve("content"));
        EmergencyLoggerImpl.getInstance().publishLoggedEvents();

        // when: the stream is opened without append
        try (OutputStream stream = new RolloverFileOutputStream(logFile, MAX_FILE_SIZE, false, 1)) {
            stream.write("new run".getBytes(StandardCharsets.UTF_8));
        }

        // then: the failed roll was reported, and the earlier content is still in the log file
        final List<String> reported = reportedFor(logFile);
        assertEquals(1, reported.size());
        assertTrue(reported.get(0).contains("Logging continues in the same file"));
        assertEquals("earlier run" + "new run", Files.readString(logFile));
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
     * Returns the path of the rolled file with the given index, for a stream that keeps as many rolled files as the
     * limit allows. The index has as many digits as the limit.
     */
    private Path rolledFileOfTheLimit(final int index) {
        final int digits =
                String.valueOf(RolloverFileOutputStream.MAX_ROLLED_FILES).length();
        return testFolder.resolve(FILE_BASE_NAME + "." + ("%0" + digits + "d").formatted(index));
    }

    /**
     * Returns the messages that were reported to the emergency logger for the given log file since the last call,
     * oldest first.
     */
    private static List<String> reportedFor(final Path logFile) {
        return EmergencyLoggerImpl.getInstance().publishLoggedEvents().stream()
                .map(event -> event.message().getMessage())
                .filter(message -> message.contains(logFile.toString()))
                .toList();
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
