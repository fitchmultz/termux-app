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
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, manifest = Config.NONE, shadows = FilePublicationTest.HostStat.class)
public class FilePublicationTest {
    @Rule public final TemporaryFolder files = new TemporaryFolder();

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

    // Robolectric's ShadowLinux.lstat delegates to stat and does not throw ENOENT.
    @Implements(Os.class)
    public static class HostStat {
        static Path removeAfterStat;

        @Implementation protected static StructStat stat(String path) throws ErrnoException {
            return read(Path.of(path));
        }

        @Implementation protected static StructStat lstat(String path) throws ErrnoException {
            return read(Path.of(path), LinkOption.NOFOLLOW_LINKS);
        }

        private static StructStat read(Path path, LinkOption... options) throws ErrnoException {
            try {
                int mode = (int) Files.getAttribute(path, "unix:mode", options);
                if (path.equals(removeAfterStat)) {
                    removeAfterStat = null;
                    Files.delete(path);
                }
                return new StructStat(0, 0, mode, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);
            } catch (IOException e) {
                throw new ErrnoException("stat", OsConstants.ENOENT, e);
            }
        }
    }
}
