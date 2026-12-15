// SPDX-License-Identifier: Apache-2.0
package org.hiero.base.file;

import static java.nio.file.Files.delete;
import static java.nio.file.Files.exists;
import static java.nio.file.Files.isDirectory;
import static org.hiero.base.concurrent.interrupt.Uninterruptable.abortAndThrowIfInterrupted;
import static org.hiero.base.file.FileUtils.cleanDirectory;
import static org.hiero.base.file.FileUtils.deleteDirectoryAndLog;
import static org.hiero.base.file.FileUtils.executeAndRename;
import static org.hiero.base.file.FileUtils.getAbsolutePath;
import static org.hiero.base.file.FileUtils.hardLinkTree;
import static org.hiero.base.file.FileUtils.throwIfFileExists;
import static org.hiero.base.file.FileUtils.writeAndFlush;
import static org.hiero.base.utility.test.fixtures.assertions.AssertionUtils.assertEventuallyDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileVisitOption;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.stream.Stream;
import org.hiero.base.io.streams.SerializableDataInputStream;
import org.hiero.base.io.streams.SerializableDataOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@DisplayName("FileUtils Tests")
class FileUtilsTests {

    /**
     * Temporary directory provided by JUnit
     */
    @TempDir
    Path testDirectory;

    @AfterEach
    void cleanup() {
        deleteDirContents(testDirectory.toFile().listFiles());
    }

    /**
     * Recursive delete method to delete all files and directories listed. Java is not able to delete a directory if it
     * has files in it, so recurse into the directory and delete all files there first before deleting the directory.
     */
    private void deleteDirContents(final File[] files) {
        if (files == null) {
            return;
        }
        for (final File file : files) {
            if (file.isDirectory()) {
                deleteDirContents(file.listFiles());
            }
            file.delete();
        }
    }

    @Test
    @DisplayName("absolutePath() From Start Test")
    void absolutePathFromStartTest() throws IOException {
        final File start = new File("start");

        assertEquals(start.getCanonicalFile().toPath(), getAbsolutePath("start"), "invalid path");

        final File expected = new File(start.getCanonicalFile() + "/foo/bar/baz.txt");
        assertEquals(
                expected.toPath(),
                getAbsolutePath("start").resolve("foo").resolve("bar").resolve("baz.txt"),
                "file does not match expected");
    }

    @Test
    @DisplayName("absolutePath() From Current Working Directory Test")
    void absolutePathFromCurrentWorkingDirectoryTest() throws IOException {

        assertEquals(new File(".").getCanonicalFile().toPath(), getAbsolutePath(), "invalid path");

        final File expected = new File(new File(".").getCanonicalFile() + "/foo/bar/baz.txt");
        assertEquals(
                expected.toPath(),
                getAbsolutePath().resolve("foo").resolve("bar").resolve("baz.txt"),
                "invalid path");
    }

    /**
     * Create a directory.
     *
     * @param parent
     * 		the parent directory
     * @param directoryName
     * 		the name of the directory
     * @return a File that points to the directory created
     */
    private static Path createTestDirectory(final Path parent, final String directoryName) throws IOException {
        final Path directory = parent.resolve(directoryName);
        Files.createDirectories(directory);
        assertTrue(exists(directory), "directory should exist");
        assertTrue(isDirectory(directory), "directory is the wrong type of file");

        return directory;
    }

    /**
     * Create a file.
     *
     * @param parent
     * 		the parent directory
     * @param fileName
     * 		the name of the file
     * @param fileContents
     * 		that that is written into the file
     * @return the File created
     */
    private static Path createTestFile(final Path parent, final String fileName, final String fileContents)
            throws IOException {

        final Path file = parent.resolve(fileName);
        final SerializableDataOutputStream out = new SerializableDataOutputStream(new FileOutputStream(file.toFile()));
        out.writeNormalisedString(fileContents);
        out.close();

        assertTrue(exists(file), "data file should exist");
        assertFalse(isDirectory(file), "data should not be a directory");
        return file;
    }

    /**
     * Make sure two files contain the same data
     */
    private static void assertFileEquality(final Path fileA, final Path fileB) {

        try (final FileInputStream inA = new FileInputStream(fileA.toFile());
                final FileInputStream inB = new FileInputStream(fileB.toFile())) {

            final byte[] dataA = inA.readAllBytes();
            final byte[] dataB = inB.readAllBytes();

            assertArrayEquals(dataA, dataB, "files contain different data");

        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Make sure two directory trees are exactly the same. The root directory is permitted to have a different name.
     */
    private static void assertDirectoryTreeEquality(final Path treeA, final Path treeB) throws IOException {
        assertTrue(exists(treeA), "directory " + treeA + " does not exist");
        assertTrue(exists(treeB), "directory " + treeB + " does not exist");

        assertEquals(isDirectory(treeA), isDirectory(treeB), "files should be the same type");

        if (isDirectory(treeA)) {
            final List<Path> childrenA;
            final List<Path> childrenB;
            try (Stream<Path> list = Files.list(treeA)) {
                childrenA = list.toList();
            }
            try (Stream<Path> list = Files.list(treeB)) {
                childrenB = list.toList();
            }
            assertEquals(childrenA.size(), childrenB.size(), "directories have a different number of files¬");

            final Map<String, Path> mapA = new HashMap<>();
            for (final Path path : childrenA) {
                mapA.put(path.getFileName().toString(), path);
            }

            final Map<String, Path> mapB = new HashMap<>();
            for (final Path file : childrenB) {
                assertTrue(mapA.containsKey(file.getFileName().toString()), "file " + file + " is not in both trees");
                mapB.put(file.getFileName().toString(), file);
            }

            for (final String child : mapA.keySet()) {
                assertDirectoryTreeEquality(mapA.get(child), mapB.get(child));
            }
        } else {
            // Files should contain the same data
            assertFileEquality(treeA, treeB);
        }
    }

    @Test
    @DisplayName("Delete Non-Existent Directory Test")
    void deleteNonExistentDirectoryTest() {
        assertDoesNotThrow(
                () -> deleteDirectoryAndLog(new File("foo/bar/baz").toPath()),
                "deleting a non-existent directory should not throw an exception");
    }

    @Test
    @DisplayName("Delete Empty Directory Test")
    void deleteEmptyDirectoryTest() throws IOException {
        final Path dir = createTestDirectory(testDirectory, "emptyDirectory");

        deleteDirectoryAndLog(dir);
        assertFalse(exists(dir), "directory should be deleted");
    }

    @Test
    @DisplayName("Delete Full Directory Test")
    void deleteFullDirectoryTest() throws IOException {
        final Path foo = createTestDirectory(testDirectory, "foo");
        final Path bar = createTestDirectory(foo, "bar");
        final Path data = createTestFile(bar, "data.txt", "this is a test of the emergency testing system");
        final Path baz = createTestDirectory(bar, "baz");

        deleteDirectoryAndLog(foo);
        assertFalse(exists(foo), "directory should be deleted");
        assertFalse(exists(bar), "directory should be deleted");
        assertFalse(exists(baz), "directory should be deleted");
        assertFalse(exists(data), "data file should be deleted");
    }

    @Test
    @DisplayName("hardLinkTree() Empty Directory Test")
    void hardLinkTreeEmptyDirectoryTest() throws IOException {
        final Path foo = createTestDirectory(testDirectory, "foo");
        final Path foo2 = testDirectory.resolve("foo2");

        assertFalse(exists(foo2), "directory should not yet exist");

        hardLinkTree(foo, foo2);

        assertTrue(exists(foo2), "directory should now exist");
        assertDirectoryTreeEquality(foo, foo2);
    }

    @Test
    @DisplayName("hardLinkTree() No Files Test")
    void hardLinkTreeNoFilesTest() throws IOException {
        final Path foo = createTestDirectory(testDirectory, "foo");
        final Path bar = createTestDirectory(foo, "bar");
        createTestDirectory(bar, "baz");

        final Path foo2 = testDirectory.resolve("foo2");

        hardLinkTree(foo, foo2);
        assertTrue(exists(foo2), "directory should now exist");
        assertDirectoryTreeEquality(foo, foo2);
    }

    @Test
    @DisplayName("hardLinkTree() Test")
    void hardLinkTreeTest() throws IOException {
        final Path foo = createTestDirectory(testDirectory, "foo");
        final Path fooData = createTestFile(foo, "fooData.txt", "foo");
        final Path bar = createTestDirectory(foo, "bar");
        final Path barData = createTestFile(bar, "barData.txt", "bar");
        final Path baz = createTestDirectory(bar, "baz");
        final Path bazData = createTestFile(baz, "bazData.txt", "baz");

        final Path foo2 = testDirectory.resolve("foo2");

        hardLinkTree(foo, foo2);
        assertTrue(exists(foo2), "directory should now exist");
        assertDirectoryTreeEquality(foo, foo2);

        // Since the data is hard linked, appending to files should update both trees

        final SerializableDataOutputStream fooOut =
                new SerializableDataOutputStream(new FileOutputStream(fooData.toFile(), true));
        fooOut.writeNormalisedString("FOO");
        fooOut.close();

        final SerializableDataOutputStream barOut =
                new SerializableDataOutputStream(new FileOutputStream(barData.toFile(), true));
        barOut.writeNormalisedString("BAR");
        barOut.close();

        final SerializableDataOutputStream bazOut =
                new SerializableDataOutputStream(new FileOutputStream(bazData.toFile(), true));
        bazOut.writeNormalisedString("BAZ");
        bazOut.close();

        assertDirectoryTreeEquality(foo, foo2);

        // Deleting a file in one should not delete it in the other.
        delete(bazData);
        final Path bazData2 = foo2.resolve("bar").resolve("baz").resolve("bazData.txt");
        assertTrue(exists(bazData2), "file should still exist");

        // Sanity check, utility function should no longer find these trees equal
        assertThrows(
                AssertionError.class,
                () -> assertDirectoryTreeEquality(foo, foo2),
                "directories should not be reported as equal");
    }

    @Test
    @DisplayName("throwIfFileExists() Test")
    void throwIfFileExistsTest() throws IOException {

        // should not crash
        throwIfFileExists();

        // these files do not exist
        throwIfFileExists(new File("foo").toPath());
        throwIfFileExists(new File("foo").toPath());
        throwIfFileExists(new File("foo").toPath(), new File("bar").toPath());
        throwIfFileExists(new File("foo").toPath(), new File("bar").toPath(), new File("baz").toPath());

        final Path foo = createTestDirectory(testDirectory, "foo");
        final Path bar = createTestDirectory(testDirectory, "bar");
        final Path baz = createTestFile(testDirectory, "baz", "blah blah blah");

        // one file exists
        assertThrows(IOException.class, () -> throwIfFileExists(foo), "should have thrown for existing file");
        assertThrows(IOException.class, () -> throwIfFileExists(baz), "should have thrown for existing file");
        assertThrows(
                IOException.class,
                () -> throwIfFileExists(foo, new File("bar").toPath()),
                "should have thrown for existing file");
        assertThrows(
                IOException.class,
                () -> throwIfFileExists(new File("bar").toPath(), bar),
                "should have thrown for existing file");
        assertThrows(
                IOException.class,
                () -> throwIfFileExists(baz, new File("baz").toPath()),
                "should have thrown for existing file");
        assertThrows(
                IOException.class,
                () -> throwIfFileExists(new File("baz").toPath(), baz),
                "should have thrown for existing file");

        // multiple files exist
        assertThrows(IOException.class, () -> throwIfFileExists(foo, bar), "should have thrown for existing file");
        assertThrows(IOException.class, () -> throwIfFileExists(foo, bar, baz), "should have thrown for existing file");
        assertThrows(IOException.class, () -> throwIfFileExists(baz, foo, bar), "should have thrown for existing file");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("executeAndRename() Test")
    void executeAndRenameTest(final boolean createTmpDirectory) throws InterruptedException, IOException {

        final Path foo = testDirectory.resolve("foo");
        final Path data = foo.resolve("data.txt");
        final Path fooTmp = testDirectory.resolve("fooTmp");
        if (createTmpDirectory) {
            // It shouldn't matter if this directory already exists or not
            Files.createDirectories(fooTmp);
        }

        final CountDownLatch startedLatch = new CountDownLatch(1);
        final CountDownLatch pauseLatch = new CountDownLatch(1);

        final Thread thread = new Thread(() -> {
            try {
                executeAndRename(foo, fooTmp, (final Path directory) -> {
                    final Path dataTmp = directory.resolve("data.txt");

                    writeAndFlush(dataTmp, out -> {
                        out.writeNormalisedString("foo");
                        out.flush();
                        startedLatch.countDown();

                        abortAndThrowIfInterrupted(pauseLatch::await, "interrupted when waiting on latch");

                        out.writeNormalisedString("bar");
                    });
                });
            } catch (final IOException e) {
                throw new UncheckedIOException(e);
            }
        });
        thread.setDaemon(true);
        thread.start();

        // Wait until writing has started
        startedLatch.await();

        assertFalse(exists(foo), "directory should not yet exist");
        assertTrue(exists(fooTmp.resolve("data.txt")), "temporary file should exist");

        pauseLatch.countDown();

        assertEventuallyDoesNotThrow(
                () -> {
                    assertTrue(exists(foo), "final directory does not exist");
                    assertTrue(exists(data), "final file does not exist");
                    assertFalse(exists(fooTmp), "temporary file should no longer be present");

                    try (final SerializableDataInputStream in =
                            new SerializableDataInputStream(new FileInputStream(data.toFile()))) {
                        assertEquals("foo", in.readNormalisedString(100), "invalid data in file");
                        assertEquals("bar", in.readNormalisedString(100), "invalid data in file");
                    } catch (final IOException e) {
                        throw new UncheckedIOException(e);
                    }
                },
                Duration.ofSeconds(1),
                "file should have eventually been written");
    }

    @Test
    @DisplayName("executeAndRename() Crash Test")
    void executeAndRenameCrashTest() throws InterruptedException, IOException {
        final Path foo = testDirectory.resolve("foo");
        final Path fooTmp = testDirectory.resolve("fooTmp");
        Files.createDirectories(fooTmp);

        final CountDownLatch startedLatch = new CountDownLatch(1);
        final CountDownLatch pauseLatch = new CountDownLatch(1);

        final Thread thread = new Thread(() -> {
            try {
                executeAndRename(foo, fooTmp, (final Path directory) -> {
                    final Path dataTmp = directory.resolve("data.txt");

                    writeAndFlush(dataTmp, out -> {
                        out.writeNormalisedString("foo");
                        out.flush();
                        startedLatch.countDown();

                        abortAndThrowIfInterrupted(pauseLatch::await, "interrupted when waiting on latch");

                        throw new RuntimeException("this is intentionally thrown");
                    });
                });
            } catch (final IOException e) {
                throw new UncheckedIOException(e);
            }
        });
        thread.setDaemon(true);
        thread.start();

        // Wait until writing has started
        startedLatch.await();

        assertFalse(exists(foo), "directory should not yet exist");
        assertTrue(exists(fooTmp.resolve("data.txt")), "temporary file should exist");

        pauseLatch.countDown();

        assertEventuallyDoesNotThrow(
                () -> {
                    assertFalse(exists(foo), "final should not exist");
                    assertFalse(exists(fooTmp), "temporary file should no longer be present");
                },
                Duration.ofSeconds(1),
                "files should eventually be cleaned up");
    }

    @Test
    @DisplayName("writeAndFlush() Existing File Test")
    void writeAndFlushExistingFileTest() throws IOException {

        final Path foo = testDirectory.resolve("foo");
        Files.createDirectories(foo);

        assertThrows(IOException.class, () -> writeAndFlush(foo, null), "should abort if file does not exist");
    }

    @Test
    @DisplayName("writeAndFlush() Test")
    void writeAndFlushTest() throws IOException {
        final Path foo = testDirectory.resolve("foo");
        throwIfFileExists(foo);

        writeAndFlush(foo, out -> out.writeNormalisedString("foobarbaz"));

        assertTrue(exists(foo), "file should exist");

        try (final SerializableDataInputStream in =
                new SerializableDataInputStream(new FileInputStream(foo.toFile()))) {
            assertEquals("foobarbaz", in.readNormalisedString(1000), "invalid data in file");
        }
    }

    @Test
    @DisplayName("findFiles() Test")
    void findFilesTest() throws IOException {
        final Path dir = testDirectory.resolve("findfiles");
        final Path subdir = dir.resolve("subdir");
        Files.createDirectories(subdir);
        final Path first = dir.resolve("first.foo");
        final Path second = dir.resolve("second.bar");
        final Path third = subdir.resolve("third.foo");
        Files.createFile(first);
        Files.createFile(second);
        Files.createFile(third);

        final List<Path> files = FileUtils.findFiles(dir, ".foo");
        assertEquals(2, files.size(), "incorrect number of files found");
        assertTrue(files.contains(first), "first.foo not found");
        assertTrue(files.contains(third), "third.foo not found");
    }

    /*
     Directory layout before:
     srcTree/
     ├─ sub1/
     │  └─ file1.txt ("hello")
     ├─ sub2/
     │  └─ file2.txt ("world")
     └─ file3.txt ("root")
     destTree/ (does not exist)

     After moveDirectory(srcTree, destTree):
     destTree/
     ├─ sub1/file1.txt ("hello")
     ├─ sub2/file2.txt ("world")
     └─ file3.txt ("root")
     srcTree/ (deleted)
    */
    @Test
    @DisplayName("moveDirectory() moves nested structure and deletes source")
    void moveDirectoryMovesNestedStructureAndDeletesSource() throws IOException {
        final Path source = testDirectory.resolve("srcTree");
        final Path target = testDirectory.resolve("destTree");

        final Path srcSub1 = source.resolve("sub1");
        final Path srcSub2 = source.resolve("sub2");
        Files.createDirectories(srcSub1);
        Files.createDirectories(srcSub2);

        final Path file1 = srcSub1.resolve("file1.txt");
        final Path file2 = srcSub2.resolve("file2.txt");
        final Path file3 = source.resolve("file3.txt");
        Files.writeString(file1, "hello");
        Files.writeString(file2, "world");
        Files.writeString(file3, "root");

        FileUtils.moveDirectory(source, target);

        assertFalse(Files.exists(source), "source directory should be deleted after move");
        assertTrue(Files.exists(target), "target directory should exist after move");
        assertEquals("hello", Files.readString(target.resolve("sub1").resolve("file1.txt")));
        assertEquals("world", Files.readString(target.resolve("sub2").resolve("file2.txt")));
        assertEquals("root", Files.readString(target.resolve("file3.txt")));
    }

    /*
     Before:
     srcExistingTarget/
     └─ sub/shared.txt ("from-source")

     destExistingTarget/
     ├─ sub/shared.txt ("from-target-before")  <-- will be replaced
     └─ targetOnly.txt ("keep-me")             <-- should remain

     After moveDirectory(srcExistingTarget, destExistingTarget):
     destExistingTarget/
     ├─ sub/shared.txt ("from-source")  <-- replaced
     └─ targetOnly.txt ("keep-me")      <-- preserved
     srcExistingTarget/ (deleted)
    */
    @Test
    @DisplayName("moveDirectory() replaces conflicting files in existing target and preserves others")
    void moveDirectoryReplacesConflictsAndPreservesOtherTargetFiles() throws IOException {
        final Path source = testDirectory.resolve("srcExistingTarget");
        final Path target = testDirectory.resolve("destExistingTarget");

        final Path srcSub = source.resolve("sub");
        Files.createDirectories(srcSub);
        final Path srcFile = srcSub.resolve("shared.txt");
        Files.writeString(srcFile, "from-source");

        // Prepare target with a conflicting file and an extra file that should remain
        final Path targetSub = target.resolve("sub");
        Files.createDirectories(targetSub);
        final Path conflicting = targetSub.resolve("shared.txt");
        Files.writeString(conflicting, "from-target-before");
        final Path targetOnly = target.resolve("targetOnly.txt");
        Files.writeString(targetOnly, "keep-me");

        FileUtils.moveDirectory(source, target);

        // Source should be deleted
        assertFalse(Files.exists(source), "source directory should be deleted after move");
        // Conflicting file should be replaced with source content
        assertEquals("from-source", Files.readString(target.resolve("sub").resolve("shared.txt")));
        // Unrelated file in target should still exist
        assertTrue(Files.exists(targetOnly), "unrelated pre-existing target file should remain");
        assertEquals("keep-me", Files.readString(targetOnly));
    }

    /*
     Before:
     no_such_source/ (missing)
     should_not_be_created/ (missing)

     Expectation:
     - moveDirectory throws IOException
     - target directory is not created
    */
    @Test
    @DisplayName("moveDirectory() throws when source does not exist and does not create target")
    void moveDirectoryThrowsWhenSourceMissing() {
        final Path source = testDirectory.resolve("no_such_source");
        final Path target = testDirectory.resolve("should_not_be_created");

        assertThrows(IOException.class, () -> FileUtils.moveDirectory(source, target));
        assertFalse(Files.exists(target), "target directory should not be created on failure");
    }

    @Test
    @DisplayName("cleanDirectory() deletes contents but keeps the directory")
    void cleanDirectoryDeletesContentsTest() throws IOException {
        final Path dir = testDirectory.resolve("clean");
        Files.createDirectories(dir.resolve("a/b"));
        Files.writeString(dir.resolve("top.txt"), "top");
        Files.writeString(dir.resolve("a/b/nested.txt"), "nested");

        cleanDirectory(dir);

        assertTrue(isDirectory(dir));
        try (final Stream<Path> children = Files.list(dir)) {
            assertEquals(0, children.count());
        }
    }

    @Test
    @DisplayName("cleanDirectory() does not follow symbolic links")
    void cleanDirectoryDoesNotFollowLinksTest() throws IOException {
        final Path outside = testDirectory.resolve("outside");
        Files.createDirectories(outside);
        final Path keep = Files.writeString(outside.resolve("keep.txt"), "keep");
        final Path dir = testDirectory.resolve("cleanWithLink");
        Files.createDirectories(dir);
        try {
            Files.createSymbolicLink(dir.resolve("link"), outside);
        } catch (final UnsupportedOperationException | IOException e) {
            return; // symbolic links not supported on this file system
        }

        cleanDirectory(dir);

        assertFalse(exists(dir.resolve("link"), java.nio.file.LinkOption.NOFOLLOW_LINKS));
        assertTrue(exists(keep));
    }

    @Test
    @DisplayName("cleanDirectory() rejects a regular file")
    void cleanDirectoryRejectsFileTest() throws IOException {
        final Path file = Files.writeString(testDirectory.resolve("notADir.txt"), "x");
        assertThrows(IOException.class, () -> cleanDirectory(file));
    }

    @Test
    @DisplayName("cleanDirectory() cleans the target of a symlinked root and keeps the link")
    void cleanDirectoryWithSymlinkedRootTest() throws IOException {
        final Path target = testDirectory.resolve("realDir");
        Files.createDirectories(target.resolve("sub"));
        Files.writeString(target.resolve("file.txt"), "x");
        Files.writeString(target.resolve("sub/nested.txt"), "y");
        final Path link = testDirectory.resolve("linkToRealDir");
        try {
            Files.createSymbolicLink(link, target);
        } catch (final UnsupportedOperationException | IOException e) {
            return; // symbolic links not supported on this file system
        }

        cleanDirectory(link);

        assertTrue(Files.isSymbolicLink(link));
        assertTrue(isDirectory(target));
        try (final Stream<Path> children = Files.list(target)) {
            assertEquals(0, children.count());
        }
    }

    @Test
    @DisplayName("cleanDirectory() empties directories without owner write permission, like Commons IO")
    void cleanDirectoryReadOnlyDirectoriesTest() throws IOException {
        final Path dir = testDirectory.resolve("cleanReadOnly");
        final Path readOnly = dir.resolve("readOnly");
        Files.createDirectories(readOnly.resolve("nested"));
        Files.writeString(readOnly.resolve("file.txt"), "x");
        Files.writeString(readOnly.resolve("nested/deep.txt"), "y");
        Files.writeString(dir.resolve("top.txt"), "top");
        try {
            Files.setPosixFilePermissions(readOnly.resolve("nested"), PosixFilePermissions.fromString("r-x------"));
            Files.setPosixFilePermissions(readOnly, PosixFilePermissions.fromString("r-x------"));
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("r-x------"));
        } catch (final UnsupportedOperationException e) {
            return; // POSIX permissions not supported on this file system
        }

        try {
            cleanDirectory(dir);

            assertTrue(isDirectory(dir));
            try (final Stream<Path> children = Files.list(dir)) {
                assertEquals(0, children.count());
            }
        } finally {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
        }
    }

    @Test
    @DisplayName("cleanDirectory() attempts every entry and reports all failures at the end")
    void cleanDirectoryContinuesAfterFailureTest() throws IOException {
        final Path dir = testDirectory.resolve("cleanWithFailure");
        final Path locked = dir.resolve("locked");
        Files.createDirectories(locked);
        Files.writeString(locked.resolve("stuck.txt"), "stuck");
        Files.writeString(dir.resolve("a.txt"), "a");
        Files.writeString(dir.resolve("z.txt"), "z");
        // Without read permission on "locked", its contents cannot be listed, so they cannot be deleted
        try {
            Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("---------"));
        } catch (final UnsupportedOperationException e) {
            return; // POSIX permissions not supported on this file system
        }
        try {
            if (Files.isReadable(locked)) {
                return; // running with privileges that ignore permissions, e.g. as root
            }
            final IOException e = assertThrows(IOException.class, () -> cleanDirectory(dir));
            assertTrue(e.getSuppressed().length > 0);
            assertFalse(exists(dir.resolve("a.txt")));
            assertFalse(exists(dir.resolve("z.txt")));
            assertTrue(exists(locked));
            assertEquals("---------", PosixFilePermissions.toString(Files.getPosixFilePermissions(locked)));
        } finally {
            Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rwx------"));
        }
    }

    @Test
    @DisplayName("copyDirectory() follows directory links only when asked to")
    void copyDirectoryFollowLinksTest() throws IOException {
        final Path real = testDirectory.resolve("realContents");
        Files.createDirectories(real);
        Files.writeString(real.resolve("inner.txt"), "inner");
        final Path source = testDirectory.resolve("copySource");
        Files.createDirectories(source);
        Files.writeString(source.resolve("top.txt"), "top");
        try {
            Files.createSymbolicLink(source.resolve("linked"), real);
        } catch (final UnsupportedOperationException | IOException e) {
            return; // symbolic links not supported on this file system
        }

        final Path plainCopy = testDirectory.resolve("plainCopy");
        FileUtils.copyDirectory(source, plainCopy);
        assertEquals("top", Files.readString(plainCopy.resolve("top.txt")));
        assertFalse(exists(plainCopy.resolve("linked/inner.txt")));

        final Path followedCopy = testDirectory.resolve("followedCopy");
        FileUtils.copyDirectory(source, followedCopy, FileVisitOption.FOLLOW_LINKS);
        assertEquals("top", Files.readString(followedCopy.resolve("top.txt")));
        assertEquals("inner", Files.readString(followedCopy.resolve("linked/inner.txt")));
        assertFalse(Files.isSymbolicLink(followedCopy.resolve("linked")));
    }
}
