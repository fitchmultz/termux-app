package com.termux.shared.file;

import com.termux.shared.errors.Error;
import com.termux.shared.shell.command.result.ResultConfig;
import com.termux.shared.shell.command.result.ResultData;
import com.termux.shared.shell.command.result.ResultSender;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.RuntimeEnvironment;

import java.io.IOException;
import java.io.ObjectOutputStream;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, shadows = HostFileStat.class)
public class FilePublicationTest {
    @Rule public final TemporaryFolder files = TemporaryFolder.builder().assureDeletion().build();

    @After public void clearStatOverride() {
        HostFileStat.clear();
    }

    @Test public void textReadAndAppendRefuseALinkSubstitutedAfterStat() throws IOException {
        Path root = files.getRoot().toPath().toRealPath();
        Path victim = Files.writeString(root.resolve("keep"), "untouched");
        Path path = Files.createFile(root.resolve("text"));
        HostFileStat.StatAction swap = checked -> {
            Files.delete(checked);
            Files.createSymbolicLink(checked, victim);
        };
        HostFileStat.afterLstat(path, swap);
        StringBuilder data = new StringBuilder();
        assertNotNull(FileUtils.readTextFromFile(null, path.toString(), StandardCharsets.UTF_8, data, false));
        assertEquals("", data.toString());

        Files.delete(path);
        Files.createFile(path);
        HostFileStat.afterLstat(path, swap);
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
        HostFileStat.afterLstat(staged, Files::delete);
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
}
