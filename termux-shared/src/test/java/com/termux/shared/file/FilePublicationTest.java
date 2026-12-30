package com.termux.shared.file;

import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import com.termux.shared.errors.Error;
import com.termux.shared.file.filesystem.FileType;
import com.termux.shared.file.filesystem.FileTypes;
import com.termux.shared.shell.command.result.ResultConfig;
import com.termux.shared.shell.command.result.ResultData;
import com.termux.shared.shell.command.result.ResultSender;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

import java.io.IOException;
import java.io.ObjectOutputStream;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, shadows = FilePublicationTest.HostStat.class)
public class FilePublicationTest {
    @Rule public final TemporaryFolder files = new TemporaryFolder();

    @After public void resetStatHooks() {
        HostStat.removeAfterStat = null;
        HostStat.observedPath = null;
        HostStat.afterLstat = null;
        HostStat.statErrno = 0;
    }

    @Test public void normalizesWholeDotSegmentsWithoutConsumingParentOrDottedNames() {
        assertEquals("/a/../b", FileUtils.normalizePath("//a/./../b///."));
        assertEquals("../x", FileUtils.normalizePath("../x"));
        assertEquals(".hidden/name./.../x", FileUtils.normalizePath("./.hidden/name./.../x/"));
        assertEquals("/", FileUtils.normalizePath("///./"));
        assertEquals("", FileUtils.normalizePath("./."));
    }

    @Test public void comparesCanonicalChildrenAgainstSymlinkedAllowedDirectories() throws IOException {
        Path root = files.getRoot().toPath();
        Path allowed = Files.createDirectory(root.resolve("allowed"));
        Path alias = Files.createSymbolicLink(root.resolve("alias"), allowed);
        Path child = Files.createFile(allowed.resolve("child"));
        Path sibling = Files.createDirectory(root.resolve("allowed-other"));
        assertTrue(FileUtils.isPathInDirPaths(child.toString(), List.of(sibling.toString(), alias.toString()), true));
        assertFalse(FileUtils.isPathInDirPath(sibling.toString(), alias.toString(), false));
        assertTrue(FileUtils.isPathInDirPath(child.toString(), "/", true));
    }

    @Test public void directoryItselfMatchesOnlyWhenStrictDescendantIsNotRequired() throws IOException {
        Path dir = files.getRoot().toPath().toRealPath();
        assertTrue(FileUtils.isPathInDirPath(dir.toString(), dir.toString(), false));
        assertFalse(FileUtils.isPathInDirPath(dir.toString(), dir.toString(), true));
        assertTrue(FileUtils.isPathInDirPath("/", "/", false));
        assertFalse(FileUtils.isPathInDirPath("/", "/", true));
    }

    @Test public void onlyMissingOrNotADirectoryErrnosCountAsAbsent() throws IOException {
        Path path = Files.createFile(files.getRoot().toPath().resolve("existing"));
        for (int errno : new int[]{OsConstants.ENOENT, OsConstants.ENOTDIR}) {
            HostStat.observedPath = path;
            HostStat.statErrno = errno;
            assertEquals(FileType.NO_EXIST, FileTypes.getFileType(path.toString(), false));
            assertNull(FileUtils.deleteFile(null, path.toString(), true));
        }
        for (int errno : new int[]{OsConstants.EACCES, OsConstants.ELOOP, OsConstants.EIO, OsConstants.ENAMETOOLONG}) {
            HostStat.statErrno = errno;
            assertEquals(FileType.UNKNOWN, FileTypes.getFileType(path.toString(), false));
            assertEquals(FileType.UNKNOWN, FileTypes.getFileType(path.toString(), true));
            assertNotNull(FileUtils.deleteFile(null, path.toString(), true));
        }
        assertTrue(Files.exists(path));
    }

    @Test public void aFailedDirectoryListingNeverCountsAsEmpty() throws IOException {
        Path dir = Files.createDirectory(files.getRoot().toPath().resolve("directory"));
        assertNull(FileUtils.validateDirectoryFileEmptyOrOnlyContainsSpecificFiles(null, dir.toString(), null, false));

        // A directory removed between lstat and readdir yields the same null listing as EACCES.
        HostStat.observedPath = dir;
        HostStat.afterLstat = Files::delete;
        assertEquals(FileUtilsErrno.ERRNO_VALIDATE_DIRECTORY_EMPTY_OR_ONLY_CONTAINS_SPECIFIC_FILES_FAILED_WITH_EXCEPTION.getCode(),
            FileUtils.validateDirectoryFileEmptyOrOnlyContainsSpecificFiles(null, dir.toString(), null, true).getCode().intValue());
        assertTrue(FileUtils.nonIgnoredSubFileExists(null, List.of()));
    }

    @Test public void unreadableNestedDirectoryCannotHideAFileFromTheAllowlistCheck() throws IOException {
        Path root = files.getRoot().toPath();
        Path nested = Files.createDirectory(root.resolve("nested"));
        Files.createFile(nested.resolve("unlisted"));
        Files.setPosixFilePermissions(nested, PosixFilePermissions.fromString("---------"));
        try {
            Error error = FileUtils.validateDirectoryFileEmptyOrOnlyContainsSpecificFiles(null, root.toString(),
                List.of(nested.toString()), false);
            assertNotNull(error);
            assertEquals(FileUtilsErrno.ERRNO_NON_EMPTY_DIRECTORY_FILE.getCode(), error.getCode().intValue());
        } finally {
            Files.setPosixFilePermissions(nested, PosixFilePermissions.fromString("rwx------"));
        }
    }

    @Test public void chmodReplacesOrAddsOwnerBitsIndependentlyOfEffectiveAccess() throws IOException {
        Path path = Files.createFile(files.getRoot().toPath().resolve("permissions"));
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwxrwxrwx"));
        FileUtils.setFilePermissions(path.toString(), "r--");
        assertEquals("r--------", PosixFilePermissions.toString(Files.getPosixFilePermissions(path)));

        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("--xrwx-w-"));
        FileUtils.setMissingFilePermissions(path.toString(), "rw-");
        assertEquals("rwxrwx-w-", PosixFilePermissions.toString(Files.getPosixFilePermissions(path)));
    }

    @Test public void deletingARegularFileNeverRecursesIntoItsDirectoryReplacement() throws IOException {
        Path root = files.getRoot().toPath().toRealPath();
        Path path = Files.createFile(root.resolve("entry"));
        HostStat.observedPath = path;
        HostStat.afterLstat = checked -> {
            Files.delete(checked);
            Files.createDirectory(checked);
            Files.writeString(checked.resolve("keep"), "untouched");
        };
        assertNotNull(FileUtils.deleteRegularFile(null, path.toString(), false));
        assertEquals("untouched", Files.readString(path.resolve("keep")));
        assertNull(FileUtils.deleteDirectoryFile(null, path.toString(), false));
        assertFalse(Files.exists(path));
    }

    @Test public void deleteRejectsSymlinkedAncestorAndUnlinksSymlinkEntriesWithoutFollowingThem() throws IOException {
        Path root = files.getRoot().toPath().toRealPath();
        Path outside = Files.createDirectory(root.resolve("outside"));
        Path keep = Files.writeString(outside.resolve("keep"), "untouched");
        Path tree = Files.createDirectory(root.resolve("tree"));
        Path link = Files.createSymbolicLink(tree.resolve("link"), outside);
        assertNotNull(FileUtils.deleteRegularFile(null, link.resolve("keep").toString(), false));
        assertNull(FileUtils.deleteDirectoryFile(null, tree.toString(), false));
        assertFalse(Files.exists(tree));
        assertEquals("untouched", Files.readString(keep));
    }

    @Test public void clearRejectsRootsSwappedForSymlinksAndSymlinkedAncestors() throws IOException {
        Path root = files.getRoot().toPath().toRealPath();
        Path outside = Files.createDirectory(root.resolve("outside"));
        Path nested = Files.createDirectory(outside.resolve("nested"));
        Path keep = Files.writeString(nested.resolve("keep"), "untouched");
        Path dir = Files.createDirectory(root.resolve("clear"));
        HostStat.observedPath = dir;
        HostStat.afterLstat = checked -> {
            Files.delete(checked);
            Files.createSymbolicLink(checked, outside);
        };
        assertNotNull(FileUtils.clearDirectory(dir.toString()));
        assertNotNull(FileUtils.clearDirectory(dir.resolve("nested").toString()));
        assertNotNull(FileUtils.clearDirectory(dir.resolve("missing").toString()));
        assertEquals("untouched", Files.readString(keep));
        assertFalse(Files.exists(outside.resolve("missing")));
    }

    @Test public void clearKeepsRootAndCreatesMissingDirectories() throws IOException {
        Path root = files.getRoot().toPath().toRealPath();
        Path clear = root.resolve("create").resolve("clear");
        assertNull(FileUtils.clearDirectory(clear.toString()));
        Files.createSymbolicLink(clear.resolve("parent"), clear.getParent());
        Files.createFile(clear.resolve("file"));
        assertNull(FileUtils.clearDirectory(clear.toString()));
        try (var entries = Files.list(clear)) {
            assertEquals(0, entries.count());
        }
    }

    @Test public void textReadAndAppendRefuseALinkSubstitutedAfterStat() throws IOException {
        Path root = files.getRoot().toPath().toRealPath();
        Path victim = Files.writeString(root.resolve("keep"), "untouched");
        Path path = Files.createFile(root.resolve("text"));
        StatAction swap = checked -> {
            Files.delete(checked);
            Files.createSymbolicLink(checked, victim);
        };
        HostStat.observedPath = path;
        HostStat.afterLstat = swap;
        StringBuilder data = new StringBuilder();
        assertNotNull(FileUtils.readTextFromFile(null, path.toString(), StandardCharsets.UTF_8, data, false));
        assertEquals("", data.toString());

        Files.delete(path);
        Files.createFile(path);
        HostStat.afterLstat = swap;
        assertNotNull(FileUtils.writeTextToFile(null, path.toString(), StandardCharsets.UTF_8, "appended", true));
        assertEquals("untouched", Files.readString(victim));
    }

    @Test public void invalidTextNeverTruncatesAndReplacementPublishesACompleteNewInode() throws IOException {
        Path path = Files.writeString(files.getRoot().toPath().resolve("text"), "previous");
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-r-----"));
        assertNotNull(FileUtils.writeTextToFile(null, path.toString(), StandardCharsets.UTF_8, null, false));
        assertEquals("previous", Files.readString(path));
        try (var previous = Files.newInputStream(path)) {
            assertNull(FileUtils.writeTextToFile(null, path.toString(), StandardCharsets.UTF_8, "new text", false));
            assertEquals("previous", new String(previous.readAllBytes(), StandardCharsets.UTF_8));
        }
        assertEquals("new text", Files.readString(path));
        assertEquals("rw-r-----", PosixFilePermissions.toString(Files.getPosixFilePermissions(path)));
    }

    @Test public void serializationFailurePreservesPreviousDataAndRemovesIncompleteStagingFile() throws IOException {
        Path root = files.getRoot().toPath().toRealPath();
        Path live = root.resolve("object");
        assertNull(FileUtils.writeSerializableObjectToFile(null, live.toString(), "previous"));
        assertNotNull(FileUtils.writeSerializableObjectToFile(null, live.toString(), new BrokenSerializable()));
        var result = FileUtils.readSerializableObjectFromFile(null, live.toString(), String.class, false);
        assertNull(result.error);
        assertEquals("previous", result.serializableObject);
        try (var entries = Files.list(root)) {
            assertEquals(List.of(live), entries.toList());
        }
    }

    @Test public void hardLinkedPathsCannotReportASuccessfulMoveWhileBothLinksRemain() throws IOException {
        Path source = Files.writeString(files.getRoot().toPath().resolve("source"), "payload");
        Path destination = Files.createLink(source.resolveSibling("destination"), source);
        Error error = FileUtils.moveRegularFile(null, source.toString(), destination.toString(), false);
        assertNotNull(error);
        assertEquals(FileUtilsErrno.ERRNO_COPYING_OR_MOVING_FILE_TO_SAME_PATH.getCode(), error.getCode().intValue());
        assertTrue(Files.isSameFile(source, destination));
    }

    private static class BrokenSerializable implements Serializable {
        private static final long serialVersionUID = 1L;
        private void writeObject(ObjectOutputStream out) throws IOException {
            out.writeUTF("partial data");
            throw new IOException("Serialization failed after writing part of the object");
        }
    }

    @Test public void statFollowsOnlyWhenRequested() throws Exception {
        Path dir = files.getRoot().toPath();
        Path regular = Files.createFile(dir.resolve("file"));
        Path link = Files.createSymbolicLink(dir.resolve("link"), regular);
        assertEquals(FileType.DIRECTORY, FileTypes.getFileType(dir.toString(), false));
        assertEquals(FileType.REGULAR, FileTypes.getFileType(regular.toString(), false));
        assertEquals(FileType.SYMLINK, FileTypes.getFileType(link.toString(), false));
        assertEquals(FileType.REGULAR, FileTypes.getFileType(link.toString(), true));
        Files.delete(regular);
        assertEquals(FileType.NO_EXIST, FileTypes.getFileType(regular.toString(), false));
        assertEquals(FileType.SYMLINK, FileTypes.getFileType(link.toString(), false));
        assertEquals(FileType.NO_EXIST, FileTypes.getFileType(link.toString(), true));
        assertEquals(FileType.CHARACTER, FileTypes.getFileType("/dev/null", false));
    }

    @Test public void concurrentReaderOnlySeesCompleteGenerations() throws Exception {
        String old = "a".repeat(32768);
        String next = "b".repeat(32768);
        Path live = Files.writeString(files.newFile("termux.env").toPath(), old);
        Path staged = live.resolveSibling("termux.env.tmp");
        CountDownLatch reading = new CountDownLatch(1);
        AtomicBoolean done = new AtomicBoolean();
        FutureTask<Void> reader = new FutureTask<>(() -> {
            while (!done.get()) {
                String value = Files.readString(live);
                assertTrue(value.equals(old) || value.equals(next));
                reading.countDown();
            }
            return null;
        });
        new Thread(reader).start();
        try {
            assertTrue(reading.await(5, TimeUnit.SECONDS));
            for (int i = 0; i < 101; i++) {
                Files.writeString(staged, i % 2 == 0 ? next : old);
                assertNull(FileUtils.moveRegularFile(null, staged.toString(), live.toString(), false));
            }
        } finally {
            done.set(true);
            reader.get(5, TimeUnit.SECONDS);
        }
        assertEquals(next, Files.readString(live));
        assertFalse(Files.exists(staged));
    }

    @Test public void failedRenameAndRejectedLinksLeavePreviousFileIntact() throws Exception {
        Path live = Files.writeString(files.newFile("result").toPath(), "old");
        Path staged = files.newFile("new").toPath();
        Path link = Files.createSymbolicLink(live.resolveSibling("link"), live);
        assertEquals(FileUtilsErrno.ERRNO_CANNOT_OVERWRITE_A_DIFFERENT_FILE_TYPE.getCode(),
            FileUtils.moveRegularFile(null, staged.toString(), link.toString(), false).getCode().intValue());
        assertEquals(FileUtilsErrno.ERRNO_FILE_NOT_AN_ALLOWED_FILE_TYPE.getCode(),
            FileUtils.moveRegularFile(null, link.toString(), staged.toString(), false).getCode().intValue());
        assertTrue(Files.isSymbolicLink(link));

        // Remove the source after lstat so the actual rename, not validation, fails.
        HostStat.removeAfterStat = staged;
        assertEquals(FileUtilsErrno.ERRNO_COPYING_OR_MOVING_FILE_FAILED_WITH_EXCEPTION.getCode(),
            FileUtils.moveRegularFile(null, staged.toString(), live.toString(), false).getCode().intValue());
        assertNull(FileUtils.moveRegularFile(null, staged.toString(), live.toString(), true));
        assertEquals(FileUtilsErrno.ERRNO_FILE_NOT_FOUND_AT_PATH.getCode(),
            FileUtils.moveRegularFile(null, staged.toString(), live.toString(), false).getCode().intValue());
        assertEquals("old", Files.readString(live));
    }

    @Test public void crossDevicePublicationRetainsReadAndExecuteBits() throws Exception {
        Path source = Files.writeString(files.newFile("source").toPath(), "new");
        Path live = Files.writeString(files.newFile("live").toPath(), "old");
        var permissions = PosixFilePermissions.fromString("rwxr-xr-x");
        Files.setPosixFilePermissions(source, permissions);
        FileUtils.moveAcrossDevices(source, live);
        assertEquals(permissions, Files.getPosixFilePermissions(live));
        assertEquals("new", Files.readString(live));
        assertFalse(Files.exists(source));
    }

    @Test public void failedResultPartDoesNotPublishCompletionMarker() throws Exception {
        Path dir = files.getRoot().toPath().toRealPath();
        Path output = Files.createDirectory(dir.resolve("stdout"));
        ResultConfig config = new ResultConfig();
        config.resultDirectoryPath = dir.toString();
        ResultData data = new ResultData();
        data.stdout.append("ready");
        Error failure = ResultSender.sendCommandResultDataToDirectory(RuntimeEnvironment.getApplication(),
            null, "test", config, data, false);
        assertEquals(FileUtilsErrno.ERRNO_NON_REGULAR_FILE_FOUND.getCode(), failure.getCode().intValue());
        assertFalse(Files.exists(dir.resolve("err")));
        Files.delete(output);
        assertNull(ResultSender.sendCommandResultDataToDirectory(RuntimeEnvironment.getApplication(),
            null, "test", config, data, false));
        assertEquals("ready", Files.readString(output));
        assertEquals(String.valueOf(data.getErrCode()), Files.readString(dir.resolve("err")));
        var defaultMode = Files.getPosixFilePermissions(Files.createFile(dir.resolve("normal")));
        assertEquals(defaultMode, Files.getPosixFilePermissions(output));
        assertEquals(defaultMode, Files.getPosixFilePermissions(dir.resolve("err")));

        config.resultSingleFile = true;
        config.resultFileBasename = "result";
        assertNull(ResultSender.sendCommandResultDataToDirectory(RuntimeEnvironment.getApplication(),
            null, "test", config, data, false));
        assertEquals(defaultMode, Files.getPosixFilePermissions(dir.resolve("result")));
    }

    @FunctionalInterface
    interface StatAction {
        void run(Path path) throws IOException;
    }

    // Robolectric's ShadowLinux.lstat delegates to stat and does not throw ENOENT.
    @Implements(Os.class)
    public static class HostStat {
        static Path removeAfterStat;
        static Path observedPath;
        static StatAction afterLstat;
        static int statErrno;

        @Implementation protected static StructStat stat(String path) throws ErrnoException {
            return read(Path.of(path));
        }

        @Implementation protected static StructStat lstat(String path) throws ErrnoException {
            return read(Path.of(path), LinkOption.NOFOLLOW_LINKS);
        }

        @Implementation protected static void chmod(String path, int mode) throws ErrnoException {
            try {
                Files.setAttribute(Path.of(path), "unix:mode", mode);
            } catch (IOException e) {
                throw new ErrnoException("chmod", OsConstants.EIO, e);
            }
        }

        private static StructStat read(Path path, LinkOption... options) throws ErrnoException {
            if (path.equals(observedPath) && statErrno != 0) throw new ErrnoException("stat", statErrno);
            try {
                int mode = (int) Files.getAttribute(path, "unix:mode", options);
                if (options.length > 0 && path.equals(observedPath) && afterLstat != null) {
                    StatAction action = afterLstat;
                    afterLstat = null;
                    action.run(path);
                }
                if (path.equals(removeAfterStat)) {
                    removeAfterStat = null;
                    Files.delete(path);
                }
                return new StructStat(0, 0, mode, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);
            } catch (NoSuchFileException e) {
                throw new ErrnoException("stat", OsConstants.ENOENT, e);
            } catch (NotDirectoryException e) {
                throw new ErrnoException("stat", OsConstants.ENOTDIR, e);
            } catch (IOException e) {
                throw new ErrnoException("stat", OsConstants.EIO, e);
            }
        }
    }
}
