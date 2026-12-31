// SPDX-License-Identifier: Apache-2.0
package com.swirlds.logging.io;

import static com.swirlds.logging.utils.StringUtils.toPaddedDigitsString;

import com.swirlds.logging.api.Level;
import com.swirlds.logging.api.extensions.emergency.EmergencyLogger;
import com.swirlds.logging.api.extensions.emergency.EmergencyLoggerProvider;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * {@link RolloverFileOutputStream} is an {@link OutputStream} implementation that supports rollover size  functionality
 * for the underlying file. Note: It's important to manage the lifecycle of the output stream properly by calling
 * {@link #flush()} and {@link #close()} methods when finished using it to ensure proper resource cleanup.
 * <p>
 * When the file reaches its maximum size, it is moved to a rolled file and a new file is started. Rolled files carry
 * an index in their name, for example {@code example.0.log}. The higher the index, the newer the file. When all
 * indexes are in use, the oldest rolled file is dropped and the others move down by one index. A stream keeps at most
 * {@value #MAX_ROLLED_FILES} rolled files.
 * <p>
 * If rolling fails, the stream reports the failure to the {@link EmergencyLogger} and keeps writing to the same file.
 * It tries to roll again once it has written another maximum file size.
 */
public class RolloverFileOutputStream extends OutputStream {

    /**
     * Reports failed rolls. This stream must not throw them, because the data has been written at that point.
     */
    private static final EmergencyLogger EMERGENCY_LOGGER = EmergencyLoggerProvider.getEmergencyLogger();

    /**
     * The highest number of rolled files a stream keeps. A roll looks at every index and, when all are in use, moves
     * every rolled file, while writers wait. The limit keeps that work small.
     */
    static final int MAX_ROLLED_FILES = 100;

    protected final Path logPath;
    private final int maxFiles;
    private final long maxFileSize;
    private long remainingSize;
    private boolean closed;
    /**
     * The stream of the current log file. It is {@code null} when the file could not be opened again after a roll. Then
     * the next write opens it.
     */
    @Nullable
    private FileOutputStream outputStream;

    private final String baseName;
    private final String extension;
    private final int indexLength;

    /**
     * Creates an {@link RolloverFileOutputStream}. Supporting size based rollover. Usage:
     * <pre>
     *     // Example usage with size-based rollover
     *     Path logPath = Paths.get("logs", "example.log");
     *     long maxFileSize = 1024 * 1024; // 1 MB
     *     boolean append = true;
     *     int maxFiles = 5; // Maximum number of rolling files
     *     RolloverFileOutputStream outputStream = new RolloverFileOutputStream(logPath, maxFileSize, append, maxFiles);
     * </pre>
     *
     * @param logPath     path where the logging file is located. Should contain the base dir + the name of the logging
     *                    file.
     * @param maxFileSize maximum size for the file. The limit is checked with best effort
     * @param append      if true and the file exists, appends the content to the file. If false and the file has
     *                    content, the file is rolled first, so that its content is kept as a rolled file.
     * @param maxFiles    how many rolled files are kept besides the current file, from 1 to
     *                    {@value #MAX_ROLLED_FILES}. A value outside this range is replaced by the nearest value
     *                    inside it, and the replacement is reported to the {@link EmergencyLogger}.
     * @throws IllegalStateException if the log file cannot be created
     */
    protected RolloverFileOutputStream(
            final @NonNull Path logPath, final long maxFileSize, final boolean append, final int maxFiles) {
        this.logPath = logPath.toAbsolutePath().getParent();
        this.maxFiles = Math.clamp(maxFiles, 1, MAX_ROLLED_FILES);
        this.maxFileSize = maxFileSize;
        final String baseFile = logPath.getFileName().toString();
        final int lastDotIndex = baseFile.lastIndexOf(".");

        if (lastDotIndex > 0) {
            this.baseName = baseFile.substring(0, lastDotIndex);
            this.extension = baseFile.substring(lastDotIndex + 1);
        } else {
            this.baseName = baseFile;
            this.extension = "";
        }

        this.indexLength = String.valueOf(this.maxFiles).length();

        final Path logFile = logFilePath();
        if (this.maxFiles != maxFiles) {
            EMERGENCY_LOGGER.log(
                    Level.WARN,
                    "Log file '%s' keeps %d rolled files. The configured number %d is not between 1 and %d."
                            .formatted(logFile, this.maxFiles, maxFiles, MAX_ROLLED_FILES));
        }
        IOException failedRoll = null;
        if (!append && Files.isRegularFile(logFile) && logFile.toFile().length() > 0) {
            try {
                moveToRolledFile();
            } catch (final IOException e) {
                failedRoll = e;
            }
        }
        try {
            // Always append: after a roll the file is new, and after a failed roll its content must not be lost.
            this.outputStream = new FileOutputStream(logFile.toFile(), true);
        } catch (final FileNotFoundException e) {
            if (failedRoll != null) {
                reportFailedRoll(failedRoll, false);
            }
            throw new IllegalStateException("Log file cannot be created", e);
        }
        if (failedRoll != null) {
            reportFailedRoll(failedRoll, true);
        }
        this.remainingSize = maxFileSize - logFile.toFile().length();
    }

    /**
     * Writes {@code length} bytes from the specified {@code bytes} array starting at {@code offset} off to this file
     * output stream. Rolls over the file if necessary.
     */
    @Override
    public synchronized void write(@NonNull final byte[] bytes, final int offset, final int length) throws IOException {
        ((OutputStream) openStream()).write(bytes, offset, length);
        this.remainingSize -= length;
        this.rollIfNeeded();
    }

    /**
     * Writes a byte array into the stream. Rolls over the file if necessary
     */
    @Override
    public synchronized void write(@NonNull final byte[] bytes) throws IOException {
        ((OutputStream) openStream()).write(bytes);
        this.remainingSize -= (bytes.length);
        this.rollIfNeeded();
    }

    /**
     * Writes a single byte to the stream. Rolls over the file if necessary
     */
    @Override
    public synchronized void write(final int b) throws IOException {
        ((OutputStream) openStream()).write(b);
        this.remainingSize--;
        this.rollIfNeeded();
    }

    @Override
    public synchronized void flush() throws IOException {
        if (outputStream != null) {
            outputStream.flush();
        }
    }

    @Override
    public synchronized void close() throws IOException {
        closed = true;
        closeStream();
    }

    private String dotExtension() {
        if (extension.isEmpty()) {
            return "";
        }
        return "." + extension;
    }

    private void rollIfNeeded() {
        if (remainingSize <= 0) {
            this.roll();
        }
    }

    private String logFileName() {
        return baseName + this.dotExtension();
    }

    protected Path logFilePath() {
        return logPath.resolve(logFileName());
    }

    /**
     * Returns the stream of the current log file. Opens the file if a roll left it closed.
     */
    @NonNull
    private FileOutputStream openStream() throws IOException {
        if (closed) {
            throw new IOException("Stream Closed");
        }
        if (outputStream == null) {
            outputStream = new FileOutputStream(logFilePath().toFile(), true);
        }
        return outputStream;
    }

    private void closeStream() throws IOException {
        if (outputStream != null) {
            final FileOutputStream stream = outputStream;
            outputStream = null;
            ((OutputStream) stream).close();
        }
    }

    /**
     * Rolls the file. Never throws: the caller has written its data at this point.
     */
    private void roll() {
        // Also after a failure, so that the next attempt follows only after another full file size.
        remainingSize = maxFileSize;
        IOException failedRoll = null;
        try {
            closeStream();
            moveToRolledFile();
        } catch (final IOException e) {
            failedRoll = e;
        }
        IOException failedOpen = null;
        try {
            openStream();
        } catch (final IOException e) {
            failedOpen = e;
        }
        // Reported only now, because the report says whether logging continues.
        if (failedRoll != null) {
            reportFailedRoll(failedRoll, failedOpen == null);
        }
        if (failedOpen != null) {
            // the next write tries again and reports the failure to its caller
            EMERGENCY_LOGGER.log(Level.ERROR, "Unable to open log file '%s'".formatted(logFilePath()), failedOpen);
        }
    }

    /**
     * Moves the current log file to the rolled file with the highest index. The log file must be closed.
     */
    private void moveToRolledFile() throws IOException {
        final Path logFile = logFilePath();
        // Checked first: a roll without the log file fails, and it must not drop a rolled file before it fails.
        if (!Files.exists(logFile, LinkOption.NOFOLLOW_LINKS)) {
            throw new NoSuchFileException(logFile.toString());
        }
        // Close gaps, so that the order of the indexes stays the order of age.
        int usedIndexes = 0;
        for (int i = 0; i < maxFiles; i++) {
            final Path rolledFile = getPathFor(i);
            // A link uses its index even if its target is missing. A move to that index would fail otherwise.
            if (Files.exists(rolledFile, LinkOption.NOFOLLOW_LINKS)) {
                if (i != usedIndexes) {
                    Files.move(rolledFile, getPathFor(usedIndexes));
                }
                usedIndexes++;
            }
        }
        // No index is free: drop the oldest file and move the others down.
        if (usedIndexes == maxFiles) {
            for (int i = 1; i < maxFiles; i++) {
                Files.move(getPathFor(i), getPathFor(i - 1), StandardCopyOption.REPLACE_EXISTING);
            }
            usedIndexes--;
        }
        Files.move(logFile, getPathFor(usedIndexes), StandardCopyOption.REPLACE_EXISTING);
    }

    /**
     * Reports a failed roll to the {@link EmergencyLogger}.
     *
     * @param cause            why the roll failed
     * @param loggingContinues whether the log file is open, so that logging continues in it
     */
    private void reportFailedRoll(@NonNull final IOException cause, final boolean loggingContinues) {
        final String message = loggingContinues
                ? "Unable to roll log file '%s'. Logging continues in the same file."
                : "Unable to roll log file '%s'.";
        EMERGENCY_LOGGER.log(Level.ERROR, message.formatted(logFilePath()), cause);
    }

    private Path getPathFor(int index) {
        return logPath.resolve(baseName + "." + toPaddedDigitsString(index, indexLength) + dotExtension());
    }
}
