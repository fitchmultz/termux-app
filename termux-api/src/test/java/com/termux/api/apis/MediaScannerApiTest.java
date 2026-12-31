package com.termux.api.apis;

import android.app.Application;
import android.content.Intent;

import com.termux.api.TermuxApiReceiver;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowMediaScannerConnection;

import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = CapturingResultReturner.class)
public class MediaScannerApiTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private final Application app = RuntimeEnvironment.getApplication();

    @After public void clearResults() {
        CapturingResultReturner.reset();
    }

    @Test public void scanReportsMissingPathsAndSkipsNullElements() {
        var receiver = new TermuxApiReceiver();
        for (String[] paths : new String[][] { null, {}, { null, null } }) {
            CapturingResultReturner.reset();
            MediaScannerAPI.onReceive(receiver, app, new Intent().putExtra("paths", paths).putExtra("recursive", true));
            assertSame(receiver, CapturingResultReturner.lastOwner);
            assertTrue(CapturingResultReturner.singleOutput().startsWith("ERROR: "));
            assertEquals(1, CapturingResultReturner.singleOutput().lines().count());
            assertTrue(ShadowMediaScannerConnection.getSavedPaths().isEmpty());
        }

        CapturingResultReturner.reset();
        MediaScannerAPI.onReceive(receiver, app,
            new Intent().putExtra("paths", new String[]{ null, "/photo\\,1.jpg", null }).putExtra("recursive", true));
        assertEquals(1, CapturingResultReturner.singleOutput().lines().filter(line -> line.startsWith("ERROR: ")).count());
        assertTrue(CapturingResultReturner.singleOutput().contains("Finished scanning 1 file(s)"));
        assertTrue(ShadowMediaScannerConnection.getSavedPaths().contains("/photo,1.jpg"));
    }

    @Test public void scanDoesNotRevisitDirectoryThroughSymlink() throws IOException {
        var root = temp.newFolder().toPath();
        var image = Files.createFile(root.resolve("photo.jpg"));
        Files.createSymbolicLink(root.resolve("loop"), root);
        Integer[] scanned = {0};
        MediaScannerAPI.scanFilesRecursively(new PrintWriter(new StringWriter()), app, root.toFile(), scanned, false);
        assertEquals(Integer.valueOf(2), scanned[0]);
        assertTrue(ShadowMediaScannerConnection.getSavedPaths().contains(image.toString()));
    }

    @Test public void scanRecursesIntoRemainingSiblingAfterUnreadableDirectory() throws Exception {
        File root = temp.newFolder();
        File readable = new File(root, "readable");
        File unreadable = new File(root, "unreadable") {
            @Override public boolean canRead() { return false; }
        };
        assertTrue(readable.mkdir());
        assertTrue(unreadable.mkdir());
        File visible = new File(readable, "visible.jpg");
        File hidden = new File(unreadable, "hidden.jpg");
        assertTrue(visible.createNewFile());
        assertTrue(hidden.createNewFile());
        File directory = new File(root.getPath()) {
            // The traversal visits the unreadable sibling first, regardless of filesystem enumeration order.
            @Override public File[] listFiles() { return new File[]{readable, unreadable}; }
        };

        Integer[] scanned = {0};
        MediaScannerAPI.scanFilesRecursively(new PrintWriter(new StringWriter()), app, directory, scanned, false);

        assertTrue(ShadowMediaScannerConnection.getSavedPaths().contains(visible.getPath()));
        assertFalse(ShadowMediaScannerConnection.getSavedPaths().contains(hidden.getPath()));
        assertEquals(Integer.valueOf(3), scanned[0]);
    }
}
