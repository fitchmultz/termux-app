package com.termux.shared.termux.shell;

import com.termux.shared.termux.settings.properties.TermuxPropertyConstants;
import com.termux.shared.termux.settings.properties.TermuxSharedProperties;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static org.junit.Assert.*;

public class TermuxTmpdirTest {
    @Rule public TemporaryFolder folder = new TemporaryFolder();
    private final Instant exit = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);

    private void clean(Path root, String value) {
        int days = (int) TermuxSharedProperties.getInternalTermuxPropertyValueFromValue(null,
            TermuxPropertyConstants.KEY_DELETE_TMPDIR_FILES_OLDER_THAN_X_DAYS_ON_EXIT, value);
        assertEquals(Integer.parseInt(value), days);
        TermuxShellUtils.clearTermuxTMPDIR(root, days, exit);
    }

    private void modified(Path path, Instant time) throws IOException {
        Files.setLastModifiedTime(path, FileTime.from(time));
    }

    @Test public void threeDaysUsesStrictModificationCutoffAndNeverFollowsLinks() throws IOException {
        Path tmp = folder.newFolder("tmp").toPath();
        Instant cutoff = exit.minus(Duration.ofDays(3));
        Path old = Files.createFile(Files.createDirectories(tmp.resolve("a/b")).resolve("old"));
        modified(old, cutoff.minusSeconds(1));
        Path boundary = Files.createFile(tmp.resolve("boundary"));
        modified(boundary, cutoff);
        Path recent = Files.createFile(Files.createDirectory(tmp.resolve("live")).resolve("recent"));
        modified(recent, cutoff.plusSeconds(1));
        Path sibling = Files.createFile(recent.resolveSibling("stale"));
        modified(sibling, cutoff.minusSeconds(1));
        Path outside = folder.newFolder("outside").toPath();
        Path target = Files.createFile(outside.resolve("target"));
        modified(target, cutoff.minusSeconds(1));
        Path link = Files.createSymbolicLink(tmp.resolve("link"), outside);
        Path freshLink = Files.createSymbolicLink(tmp.resolve("freshLink"), target);

        clean(tmp, "3");
        assertFalse(Files.exists(tmp.resolve("a")));
        assertTrue(Files.exists(boundary));
        assertTrue(Files.exists(recent));
        assertFalse(Files.exists(sibling));
        assertTrue(Files.isSymbolicLink(link));
        assertTrue(Files.isSymbolicLink(freshLink));
        assertTrue(Files.exists(target));
        assertTrue(Files.isDirectory(tmp));

        TermuxShellUtils.clearTermuxTMPDIR(tmp, 3, exit.plus(Duration.ofDays(4)));
        assertFalse(Files.exists(link, NOFOLLOW_LINKS));
        assertFalse(Files.exists(freshLink, NOFOLLOW_LINKS));
        assertTrue(Files.exists(target));
        assertTrue(Files.isDirectory(tmp));
    }

    @Test public void disabledPreservesEverythingAndZeroClearsOnlyContentsAtExit() throws IOException {
        Path tmp = folder.newFolder("tmp").toPath();
        Path stale = Files.createFile(Files.createDirectory(tmp.resolve("nested")).resolve("old"));
        modified(stale, Instant.EPOCH);
        Path fresh = Files.createFile(tmp.resolve("fresh"));
        modified(fresh, exit.minusSeconds(1));
        clean(tmp, "-1");
        assertTrue(Files.exists(stale));
        assertTrue(Files.exists(fresh));
        Path restarted = Files.createFile(tmp.resolve("restarted"));
        modified(restarted, exit.plusSeconds(1));
        Path restartedDir = Files.createDirectory(tmp.resolve("new"));
        modified(restartedDir, exit.plusSeconds(1));
        clean(tmp, "0");
        assertFalse(Files.exists(stale.getParent()));
        assertFalse(Files.exists(fresh));
        assertTrue(Files.exists(restarted));
        assertTrue(Files.isDirectory(restartedDir));
        assertTrue(Files.isDirectory(tmp));
    }

    @Test public void symlinkRootIsUntouched() throws IOException {
        Path outside = folder.newFolder("outside").toPath();
        Path target = Files.createFile(outside.resolve("target"));
        Path root = Files.createSymbolicLink(folder.getRoot().toPath().resolve("tmp"), outside);
        clean(root, "0");
        assertTrue(Files.isSymbolicLink(root));
        assertTrue(Files.exists(target));
    }

    @Test public void unreadableDirectoryDoesNotAbortSiblingCleanupAndCancellationStopsWalk() throws IOException {
        Path tmp = folder.newFolder("tmp").toPath();
        Path blocked = Files.createDirectory(tmp.resolve("blocked"));
        Path stale = Files.createFile(tmp.resolve("stale"));
        modified(stale, Instant.EPOCH);
        Files.setPosixFilePermissions(blocked, PosixFilePermissions.fromString("---------"));
        boolean permissionsEnforced = !Files.isReadable(blocked);
        try {
            TermuxShellUtils.clearTermuxTMPDIR(tmp, 0, exit, () -> false);
            assertFalse(Files.exists(stale));
            if (permissionsEnforced) assertTrue(Files.isDirectory(blocked));
        } finally {
            if (Files.exists(blocked)) {
                Files.setPosixFilePermissions(blocked, PosixFilePermissions.fromString("rwx------"));
            }
        }

        Path kept = Files.createFile(tmp.resolve("kept"));
        modified(kept, Instant.EPOCH);
        TermuxShellUtils.clearTermuxTMPDIR(tmp, 0, exit, () -> true);
        assertTrue(Files.exists(kept));
    }
}
