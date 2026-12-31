package com.termux.shared.file;

import android.system.OsConstants;

import com.termux.shared.file.filesystem.FileType;
import com.termux.shared.file.filesystem.FileTypes;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, shadows = HostFileStat.class)
public class FileTreeSafetyTest {
    @Rule public final TemporaryFolder files = TemporaryFolder.builder().assureDeletion().build();

    @After public void clearStatOverride() {
        HostFileStat.clear();
    }

    @Test public void onlyMissingOrNotADirectoryErrnosCountAsAbsent() throws IOException {
        Path path = Files.createFile(files.getRoot().toPath().resolve("existing"));
        for (int errno : new int[]{OsConstants.ENOENT, OsConstants.ENOTDIR}) {
            HostFileStat.failStat(path, errno);
            assertEquals(FileType.NO_EXIST, FileTypes.getFileType(path.toString(), false));
            assertNull(FileUtils.deleteFile(null, path.toString(), true));
        }
        for (int errno : new int[]{OsConstants.EACCES, OsConstants.ELOOP, OsConstants.EIO, OsConstants.ENAMETOOLONG}) {
            HostFileStat.failStat(path, errno);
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
        HostFileStat.afterLstat(dir, Files::delete);
        assertEquals(FileUtilsErrno.ERRNO_VALIDATE_DIRECTORY_EMPTY_OR_ONLY_CONTAINS_SPECIFIC_FILES_FAILED_WITH_EXCEPTION.getCode(),
            FileUtils.validateDirectoryFileEmptyOrOnlyContainsSpecificFiles(null, dir.toString(), null, true).getCode().intValue());
    }

    @Test public void allowlistCannotHideUnlistedEntriesOrAFailedNestedListing() throws IOException {
        Path root = files.getRoot().toPath().toRealPath();
        Path tree = Files.createDirectory(root.resolve("tree"));
        Path nested = Files.createDirectory(tree.resolve("nested"));
        List<String> allowed = List.of(nested.toString());
        assertNull(FileUtils.validateDirectoryFileEmptyOrOnlyContainsSpecificFiles(null, tree.toString(), allowed, false));

        Files.createFile(nested.resolve("unlisted"));
        assertEquals(FileUtilsErrno.ERRNO_NON_EMPTY_DIRECTORY_FILE.getCode(),
            FileUtils.validateDirectoryFileEmptyOrOnlyContainsSpecificFiles(null, tree.toString(), allowed, false).getCode().intValue());

        HostFileStat.afterLstat(nested, path -> Files.move(path, root.resolve("moved")));
        assertEquals(FileUtilsErrno.ERRNO_NON_EMPTY_DIRECTORY_FILE.getCode(),
            FileUtils.validateDirectoryFileEmptyOrOnlyContainsSpecificFiles(null, tree.toString(), allowed, false).getCode().intValue());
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
        HostFileStat.afterLstat(path, checked -> {
            Files.delete(checked);
            Files.createDirectory(checked);
            Files.writeString(checked.resolve("keep"), "untouched");
        });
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
        HostFileStat.afterLstat(dir, checked -> {
            Files.delete(checked);
            Files.createSymbolicLink(checked, outside);
        });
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
}
