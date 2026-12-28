// SPDX-License-Identifier: Apache-2.0
package org.hiero.base.file;

import static com.swirlds.logging.legacy.LogMarker.EXCEPTION;
import static com.swirlds.logging.legacy.LogMarker.STATE_TO_DISK;
import static java.nio.file.Files.exists;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.util.Objects.requireNonNull;

import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.io.BufferedOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystems;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.hiero.base.io.IOConsumer;
import org.hiero.base.io.IORunnable;
import org.hiero.base.io.IOSupplier;
import org.hiero.base.io.streams.SerializableDataOutputStream;

/**
 * Utility methods for file operations.
 */
public final class FileUtils {

    private static final Logger logger = LogManager.getLogger(FileUtils.class);

    private FileUtils() {}

    /**
     * Syntactic sugar. Runs an operation and rethrows any {@link IOException}s as {@link UncheckedIOException}s.
     *
     * @param runnable an operation to run
     */
    public static void rethrowIO(@NonNull final IORunnable runnable) {
        try {
            runnable.run();
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Syntactic sugar. Runs an operation and rethrows any {@link IOException}s as {@link UncheckedIOException}s.
     *
     * @param supplier an operation that supplies a value
     */
    public static <T> @NonNull T rethrowIO(@NonNull final IOSupplier<T> supplier) {
        try {
            return supplier.get();
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Get an absolute path to the current working directory, i.e. ".".
     */
    public static @NonNull Path getAbsolutePath() {
        return getAbsolutePath(".");
    }

    /**
     * Get an absolute path to a particular location described by a string, starting in the current working directory.
     * For example, if the current execution directory is "/user/home" and this method is invoked with "foo", then a
     * {@link Path} at "/user/home/foo" is returned. Resolves "~".
     *
     * @param pathDescription a description of the path, e.g. "foo", "/foobar", "foo/bar"
     * @return an absolute Path to the requested location
     */
    public static @NonNull Path getAbsolutePath(@NonNull final String pathDescription) {
        final String expandedPath = pathDescription.replaceFirst("^~", System.getProperty("user.home"));
        return FileSystems.getDefault().getPath(expandedPath).toAbsolutePath().normalize();
    }

    /**
     * Get an absolute path to a particular location described by a string, starting in the current working directory.
     * For example, if the current execution directory is "/user/home" and this method is invoked with "foo", then a
     * {@link Path} at "/user/home/foo" is returned. Resolves "~".
     *
     * @param path a non-absolute path
     * @return an absolute Path to the requested location
     */
    public static @NonNull Path getAbsolutePath(@NonNull final Path path) {
        return getAbsolutePath(path.toString());
    }

    /**
     * Deletes a file or directory at the specified path.
     * If the path points to a directory, recursively deletes the directory and all its contents.
     * If the path points to a regular file, deletes the file.
     * If the path does not exist, no action is taken.
     * Directories are deleted with {@link #deleteDirectory(Path)}, see there for how symbolic links and failures are
     * handled.
     *
     * @param pathToDelete the path to the file or directory to be deleted
     * @throws IOException if an I/O error occurs during deletion
     */
    public static void delete(@NonNull final Path pathToDelete) throws IOException {
        if (Files.isDirectory(pathToDelete)) {
            deleteDirectory(pathToDelete);
        } else {
            Files.deleteIfExists(pathToDelete);
        }
    }

    /**
     * Delete a directory and all files contained in this directory. If there is a problem deleting a file
     * or subdirectory, no more files or directories are attempted to be deleted.
     *
     * <p><strong>Symbolic links are followed:</strong> for a symbolic link to a directory, found anywhere in the tree
     * or passed as {@code directoryToBeDeleted}, the contents of the link's target are deleted, even if the target is
     * outside the tree, and then the link itself is deleted. Symbolic links to files are deleted without touching
     * their targets. To delete only what is inside a directory without following links, and to attempt every entry
     * even if some fail, use {@link #cleanDirectory(Path)}.
     *
     * @param directoryToBeDeleted the directory to be deleted
     */
    public static void deleteDirectory(@NonNull final Path directoryToBeDeleted) throws IOException {
        if (Files.isDirectory(directoryToBeDeleted)) {
            try (final Stream<Path> list = Files.list(directoryToBeDeleted)) {
                final Iterator<Path> children = list.iterator();
                while (children.hasNext()) {
                    deleteDirectory(children.next());
                }
            }
            Files.delete(directoryToBeDeleted);
        } else {
            Files.deleteIfExists(directoryToBeDeleted);
        }
    }

    /**
     * Deletes all contents of a directory, but not the directory itself.
     *
     * <p>If {@code directory} is a symbolic link to a directory, the contents of the link's target are deleted and
     * the link itself is kept. Symbolic links found inside {@code directory} are deleted themselves and never
     * followed, so nothing outside {@code directory} is touched. Every entry is attempted even if deleting another
     * entry fails; all failures are reported together once every entry has been attempted.
     *
     * <p>Like Commons IO's {@code FileUtils.cleanDirectory}, on POSIX file systems this method adds the owner write
     * and execute permissions to {@code directory} and to each subdirectory that lacks them, so that their contents
     * can be deleted. Subdirectories that cannot be read are not changed, and are reported as failures.
     *
     * @param directory the directory to clean
     * @throws IOException if {@code directory} is not a directory, or if any entry in it cannot be deleted, in which
     *     case each individual failure is attached as a suppressed exception
     */
    public static void cleanDirectory(@NonNull final Path directory) throws IOException {
        requireNonNull(directory);
        if (!Files.isDirectory(directory)) {
            throw new IOException(directory + " is not a directory");
        }
        final List<IOException> failures = new ArrayList<>();
        allowDeletingChildren(directory);
        // newDirectoryStream follows a symlinked root, so the link's target is cleaned and the link kept
        try (final DirectoryStream<Path> children = Files.newDirectoryStream(directory)) {
            for (final Path child : children) {
                deleteTreeWithoutFollowingLinks(child, failures);
            }
        } catch (final DirectoryIteratorException e) {
            failures.add(e.getCause());
        } catch (final IOException e) {
            // Opening the directory failed, or closing it failed after some entries were attempted
            if (failures.isEmpty()) {
                throw e;
            }
            failures.add(e);
        }
        if (!failures.isEmpty()) {
            final IOException exception =
                    new IOException("Unable to delete " + failures.size() + " entries in " + directory);
            failures.forEach(exception::addSuppressed);
            throw exception;
        }
    }

    /**
     * Deletes a file, a symbolic link, or a directory tree without following symbolic links. Failures are collected
     * instead of thrown, and deletion continues with the remaining entries.
     *
     * @param path the path to delete
     * @param failures the list collecting every failure
     */
    private static void deleteTreeWithoutFollowingLinks(
            @NonNull final Path path, @NonNull final List<IOException> failures) {
        try {
            Files.walkFileTree(path, new SimpleFileVisitor<>() {
                @NonNull
                @Override
                public FileVisitResult preVisitDirectory(
                        @NonNull final Path dir, @NonNull final BasicFileAttributes attrs) {
                    allowDeletingChildren(dir);
                    return FileVisitResult.CONTINUE;
                }

                @NonNull
                @Override
                public FileVisitResult visitFile(@NonNull final Path file, @NonNull final BasicFileAttributes attrs) {
                    deleteAndCollect(file, failures);
                    return FileVisitResult.CONTINUE;
                }

                @NonNull
                @Override
                public FileVisitResult visitFileFailed(@NonNull final Path file, @NonNull final IOException e) {
                    failures.add(e);
                    return FileVisitResult.CONTINUE;
                }

                @NonNull
                @Override
                public FileVisitResult postVisitDirectory(@NonNull final Path dir, @Nullable final IOException e) {
                    if (e != null) {
                        failures.add(e);
                    }
                    deleteAndCollect(dir, failures);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (final IOException e) {
            failures.add(e);
        }
    }

    /**
     * On POSIX file systems, adds the owner write and execute permissions to a directory that lacks them, which are
     * needed to delete the directory's entries. Does nothing on other file systems. If the permissions cannot be
     * changed, the failure is ignored here and shows up when deleting the entries fails.
     *
     * @param dir the directory whose entries will be deleted
     */
    private static void allowDeletingChildren(@NonNull final Path dir) {
        try {
            final Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(dir);
            if (!permissions.contains(PosixFilePermission.OWNER_WRITE)
                    || !permissions.contains(PosixFilePermission.OWNER_EXECUTE)) {
                final Set<PosixFilePermission> updated = EnumSet.copyOf(permissions);
                updated.add(PosixFilePermission.OWNER_WRITE);
                updated.add(PosixFilePermission.OWNER_EXECUTE);
                Files.setPosixFilePermissions(dir, updated);
            }
        } catch (final UnsupportedOperationException | IOException | SecurityException e) {
            // Not a POSIX file system, or not allowed to change the permissions; deleting the entries will report it
        }
    }

    private static void deleteAndCollect(@NonNull final Path path, @NonNull final List<IOException> failures) {
        try {
            Files.delete(path);
        } catch (final IOException e) {
            failures.add(e);
        }
    }

    /**
     * Similar to {@link #deleteDirectory(Path)} but with additional logging. If there is a problem deleting a file or
     * subdirectory, no more files or directories are attempted to be deleted.
     *
     * @param directoryToBeDeleted the directory to be deleted
     */
    public static void deleteDirectoryAndLog(@NonNull final Path directoryToBeDeleted) throws IOException {
        logger.info(STATE_TO_DISK.getMarker(), "deleting directory {}", directoryToBeDeleted);

        try {
            deleteDirectory(directoryToBeDeleted);
        } catch (final Exception e) {
            logger.error(EXCEPTION.getMarker(), "failed to delete directory {}", directoryToBeDeleted);
            throw e;
        }
    }

    /**
     * Create a shallow copy of a directory structure using hard links. Resulting directory structure will contain the
     * same files. Modifying files in the new directory will also modify the corresponding files in the original
     * directory. Deleting files in the new directory has no effect on the old directory. Adding files to the new
     * directory has no effect on the old directory.
     *
     * @param source      the directory structure to copy, is legal for this argument to be a regular file
     * @param destination the location where the directory structure will be placed, assumed that no file or directory
     *                    already exists in this location. Note that the root of the copied directory structure will be
     *                    placed at this destination, and not in this destination.
     * @throws UncheckedIOException if there is a problem hard linking the tree
     */
    public static void hardLinkTree(@NonNull final Path source, @NonNull final Path destination) throws IOException {
        if (!exists(source)) {
            throw new IOException(source + " does not exist or can not be accessed");
        }

        if (exists(destination)) {
            throw new IOException(destination + " already exists");
        }

        // Recreate the directory tree
        try (final Stream<Path> files = Files.walk(source)) {
            files.filter(Files::isDirectory).forEach((final Path originalDirectoryPath) -> {
                final Path relativeDirectoryPath = source.relativize(originalDirectoryPath);
                final Path newDirectoryPath = destination.resolve(relativeDirectoryPath);
                try {
                    Files.createDirectories(newDirectoryPath);
                } catch (final IOException ex) {
                    throw new UncheckedIOException(ex);
                }
            });
        }

        // Hard link files
        try (final Stream<Path> files = Files.walk(source)) {
            files.filter(Files::isRegularFile).forEach((final Path originalFilePath) -> {
                final Path relativeFilePath = source.relativize(originalFilePath);
                final Path newFilePath = destination.resolve(relativeFilePath);
                try {
                    Files.createLink(newFilePath, originalFilePath);
                } catch (final IOException ex) {
                    throw new UncheckedIOException(ex);
                }
            });
        }
    }

    /**
     * Throw an exception if any of an array of files already exists.
     *
     * @param files an array of files
     * @throws IOException if any of the files exist
     */
    public static void throwIfFileExists(@Nullable final Path... files) throws IOException {
        if (files == null) {
            return;
        }
        for (final Path file : files) {
            if (exists(file)) {
                throw new FileAlreadyExistsException("File " + file + " already exists");
            }
        }
    }

    /**
     * Execute an operation that writes to a directory. When the operation is complete, rename the directory. Useful for
     * file operations that need to be atomic.
     *
     * @param directory    the name of directory after it is renamed
     * @param tmpDirectory the name of the temporary directory, if it does not exist then it is created
     * @param operation    an operation that writes to a directory
     */
    public static void executeAndRename(
            @NonNull final Path directory, @NonNull final Path tmpDirectory, @NonNull final IOConsumer<Path> operation)
            throws IOException {

        try {
            throwIfFileExists(directory);
            if (!exists(tmpDirectory)) {
                Files.createDirectories(tmpDirectory);
            }
            if (!Files.exists(directory.getParent())) {
                Files.createDirectories(directory.getParent());
            }

            operation.accept(tmpDirectory);

            // Move needs to be atomic to guarantee that the folder only exists when its contents are complete.
            // Otherwise, it's possible another thread will see a half-completed directory.
            Files.move(tmpDirectory, directory, ATOMIC_MOVE);
        } catch (final Throwable ex) {
            logger.info(STATE_TO_DISK.getMarker(), "deleting temporary file due to exception");
            throw ex;
        } finally {
            try {
                deleteDirectory(tmpDirectory);
            } catch (final Throwable t) {
                logger.warn(
                        STATE_TO_DISK.getMarker(),
                        "unable to delete temporary directory {} due to {}",
                        tmpDirectory,
                        t);
            }
        }
    }

    /**
     * Write to a new file, and make sure it's flushed to disk before returning.
     *
     * @param file        the file to be written to, should not exist prior to this method being called
     * @param writeMethod the method that writes
     */
    public static void writeAndFlush(
            @NonNull final Path file, @NonNull final IOConsumer<SerializableDataOutputStream> writeMethod)
            throws IOException {

        throwIfFileExists(file);

        try (final FileOutputStream fileOut = new FileOutputStream(file.toFile());
                final BufferedOutputStream bufOut = new BufferedOutputStream(fileOut);
                final SerializableDataOutputStream out = new SerializableDataOutputStream(bufOut)) {

            writeMethod.accept(out);

            // flush all the data to the file stream
            out.flush();
            // make sure the data is actually written to disk
            fileOut.getFD().sync();
        }
    }

    /**
     * Find files in the given directory that end with the given suffix.
     * @param dir the directory to search
     * @param suffix the suffix to match
     * @return a list of paths to files that match the given suffix
     * @throws IOException if there is a problem walking the directory
     */
    public static @NonNull List<Path> findFiles(@NonNull final Path dir, @NonNull final String suffix)
            throws IOException {
        try (Stream<Path> files = Files.walk(dir)) {
            return files.filter(Files::isRegularFile)
                    .filter(f -> f.toString().endsWith(suffix))
                    .toList();
        }
    }

    /**
     * Delete files in the given directory that end with the given suffix.
     * @param dir the directory to search
     * @param suffix the suffix to match
     * @throws IOException if there is a problem walking the directory or deleting
     */
    public static void deleteFiles(@NonNull final Path dir, @NonNull final String suffix) throws IOException {
        final List<Path> files = findFiles(dir, suffix);
        for (final Path file : files) {
            Files.delete(file);
        }
    }

    /**
     * Moves a source directory, along with its contents, to a target location.
     * If the target directory does not exist, it will be created.
     * The method preserves the directory structure during the move operation.
     * After all files and subdirectories are moved, the source directory is deleted.
     * <br>
     * <strong>Note:</strong> if a file already exists at the target with the same relative path, it will be overwritten.
     *
     * @param source the path of the directory to be moved, must not be null
     * @param target the path where the directory should be moved, must not be null
     * @throws IOException if the source does not exist or an I/O error occurs during the operation
     */
    public static void moveDirectory(@NonNull final Path source, @NonNull final Path target) throws IOException {
        Objects.requireNonNull(source, "Source path cannot be null");
        Objects.requireNonNull(target, "Target path cannot be null");

        if (!Files.exists(source)) {
            throw new IOException(source + " does not exist");
        }
        if (!Files.exists(target)) {
            Files.createDirectories(target);
        }

        Files.walkFileTree(source, new SimpleFileVisitor<>() {
            @NonNull
            @Override
            public FileVisitResult preVisitDirectory(@NonNull final Path dir, @NonNull final BasicFileAttributes attrs)
                    throws IOException {
                final Path relative = source.relativize(dir);
                final Path targetDir = target.resolve(relative);
                Files.createDirectories(targetDir);
                return FileVisitResult.CONTINUE;
            }

            @NonNull
            @Override
            public FileVisitResult visitFile(@NonNull final Path file, @NonNull final BasicFileAttributes attrs)
                    throws IOException {
                final Path relative = source.relativize(file);
                final Path targetFile = target.resolve(relative);
                Files.move(file, targetFile, StandardCopyOption.REPLACE_EXISTING);
                return FileVisitResult.CONTINUE;
            }

            @NonNull
            @Override
            public FileVisitResult postVisitDirectory(@NonNull final Path dir, @Nullable final IOException exc)
                    throws IOException {
                // Delete the source directory after moving all files
                Files.delete(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /**
     * Copies a source directory, along with its contents, to a target location.
     * If the target directory does not exist, it will be created.
     * The method preserves the directory structure during the copy operation.
     * <br>
     * <strong>Note:</strong> if a file already exists at the target with the same relative path, it will be overwritten.
     * <br>
     * <strong>Note:</strong> symbolic links to directories are not followed: such a link is copied as an empty
     * directory, without the contents of its target. Symbolic links to files are copied as regular files with the
     * contents of their targets. To copy the contents of linked directories, use
     * {@link #copyDirectory(Path, Path, FileVisitOption...)} with {@link FileVisitOption#FOLLOW_LINKS}.
     *
     * @param source the path of the directory to be copied, must not be null
     * @param target the path where the directory should be copied, must not be null
     * @throws IOException if the source does not exist or an I/O error occurs during the operation
     */
    public static void copyDirectory(@NonNull final Path source, @NonNull final Path target) throws IOException {
        copyDirectory(source, target, new FileVisitOption[0]);
    }

    /**
     * Same as {@link #copyDirectory(Path, Path)}, but walks {@code source} with the given options. Pass
     * {@link FileVisitOption#FOLLOW_LINKS} to copy the contents of symbolic links to directories; without it, such a
     * link is copied as an empty directory.
     *
     * @param source the path of the directory to be copied, must not be null
     * @param target the path where the directory should be copied, must not be null
     * @param options the options used to walk {@code source}
     * @throws IOException if the source does not exist or an I/O error occurs during the operation
     */
    public static void copyDirectory(
            @NonNull final Path source, @NonNull final Path target, @NonNull final FileVisitOption... options)
            throws IOException {
        Objects.requireNonNull(source, "Source path cannot be null");
        Objects.requireNonNull(target, "Target path cannot be null");

        if (!Files.exists(source)) {
            throw new IOException(source + " does not exist");
        }
        if (!Files.exists(target)) {
            Files.createDirectories(target);
        }

        Files.walkFileTree(source, Set.copyOf(List.of(options)), Integer.MAX_VALUE, new SimpleFileVisitor<>() {
            @NonNull
            @Override
            public FileVisitResult preVisitDirectory(@NonNull final Path dir, @NonNull final BasicFileAttributes attrs)
                    throws IOException {
                final Path relative = source.relativize(dir);
                final Path targetDir = target.resolve(relative);
                Files.createDirectories(targetDir);
                return FileVisitResult.CONTINUE;
            }

            @NonNull
            @Override
            public FileVisitResult visitFile(@NonNull final Path file, @NonNull final BasicFileAttributes attrs)
                    throws IOException {
                final Path relative = source.relativize(file);
                final Path targetFile = target.resolve(relative);
                Files.copy(file, targetFile, StandardCopyOption.REPLACE_EXISTING);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /**
     * Renames a source file represented by source
     *
     * @param source the path of the file to be renamed, must not be null
     * @param newName the new name to give the file, must not be null
     * @throws IOException if the source does not exist or an I/O error occurs during the operation
     */
    public static void rename(@NonNull final Path source, @NonNull final String newName) throws IOException {
        final Path target = requireNonNull(source).resolveSibling(requireNonNull(newName));

        if (Files.exists(target)) {
            throw new FileAlreadyExistsException(target.toString());
        }

        try {
            Files.move(source, target, ATOMIC_MOVE);
        } catch (final AtomicMoveNotSupportedException e) {
            Files.move(source, target);
        }
    }

    /**
     * Searches for a file starting from the current working directory,
     * moving up parent directories up to maxTries times.
     *
     * @param filename the name of the file to search for
     * @param maxTries maximum number of directories to check (including current)
     * @return Path object of the found file
     * @throws RuntimeException if file is not found within maxTries
     */
    public static Path searchFileUpwards(@NonNull final String filename, final int maxTries) {
        if (maxTries < 1) {
            throw new IllegalArgumentException("maxTries must be at least 1");
        }

        Path currentDir = Paths.get("").toAbsolutePath();

        for (int i = 0; i < maxTries; i++) {
            final Path filePath = currentDir.resolve(filename);

            if (Files.exists(filePath)) {
                return filePath;
            }

            // Move to parent directory
            final Path parent = currentDir.getParent();
            if (parent == null) {
                // Reached root directory, can't go further up
                break;
            }
            currentDir = parent;
        }

        throw new RuntimeException("File '" + filename + "' not found after searching " + maxTries + " director"
                + (maxTries == 1 ? "y" : "ies") + " upwards from current working directory");
    }
}
