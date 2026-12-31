package com.termux.shared.file;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.*;

public class FilePathTest {
    @Rule public final TemporaryFolder files = TemporaryFolder.builder().assureDeletion().build();

    @Test public void normalizesWholeDotSegmentsWithoutConsumingParentOrDottedNames() {
        String[][] cases = {
            {"//a/./../b///.", "/a/../b"},
            {"../x", "../x"},
            {"./.hidden/name./.../x/", ".hidden/name./.../x"},
            {"///./", "/"},
            {"./.", ""}
        };
        for (String[] row : cases) {
            assertEquals(row[0], row[1], FileUtils.normalizePath(row[0]));
        }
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
}
