package com.termux.api.apis;

import android.app.Application;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.provider.MediaStore;

import com.termux.api.TermuxApiReceiver;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = CapturingResultReturner.class)
public class ShareApiTest {

    private static final long THREE_GIB = 3L * 1024L * 1024L * 1024L;

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    private Application app;
    private TermuxApiReceiver receiver;

    @Before
    public void setUp() {
        app = RuntimeEnvironment.getApplication();
        receiver = new TermuxApiReceiver();
        CapturingResultReturner.reset();
    }

    @After
    public void tearDown() {
        CapturingResultReturner.reset();
    }

    @Test
    public void contentProviderReturns64BitSizeAndGuardsNullUriOrPath() throws Exception {
        ShareAPI.ContentProvider provider = Robolectric.buildContentProvider(ShareAPI.ContentProvider.class).get();

        assertNull("query(null) must return null", provider.query(null, null, null, null, null));
        Uri opaqueUri = Uri.parse("mailto:test@example.com");
        assertNull(opaqueUri.getPath());
        assertNull("query(opaqueUri) with null path must return null",
            provider.query(opaqueUri, null, null, null, null));

        assertThrows(FileNotFoundException.class, () -> provider.openFile(null, "r"));
        assertThrows(FileNotFoundException.class, () -> provider.openFile(opaqueUri, "r"));

        // Sparse 3 GiB file verifies SIZE is returned as long without 32-bit truncation.
        File sparseFile = tempFolder.newFile("sparse-3gib.bin");
        try (RandomAccessFile raf = new RandomAccessFile(sparseFile, "rw")) {
            raf.setLength(THREE_GIB);
        }
        assertEquals(THREE_GIB, sparseFile.length());

        Uri fileUri = new Uri.Builder()
            .scheme("content")
            .authority("com.termux.sharedfiles")
            .path(sparseFile.getAbsolutePath())
            .build();
        try (Cursor cursor = provider.query(fileUri, new String[]{MediaStore.MediaColumns.SIZE}, null, null, null)) {
            assertNotNull(cursor);
            assertTrue(cursor.moveToFirst());
            assertEquals("ShareAPI.ContentProvider SIZE must not cast file.length() to int",
                THREE_GIB, cursor.getLong(0));
        }
    }

    @Test
    public void invalidActionDefaultsToActionView() {
        CapturingResultReturner.stdin = "hello share";
        ShareAPI.onReceive(receiver, app, new Intent().putExtra("action", "unsupported-action"));

        Intent chooser = shadowOf(app).getNextStartedActivity();
        assertNotNull("Chooser intent must be started", chooser);
        assertEquals(Intent.ACTION_CHOOSER, chooser.getAction());
        Intent target = chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class);
        assertNotNull(target);
        assertEquals("Invalid action must fall back to Intent.ACTION_VIEW",
            Intent.ACTION_VIEW, target.getAction());
    }

    @Test
    public void preservesTextWhitespaceButDoesNotShareEmptyInput() {
        for (String text : List.of("  first line\nsecond line  \n", " \t\n")) {
            CapturingResultReturner.stdin = text;
            ShareAPI.onReceive(receiver, app, new Intent().putExtra("action", "send"));
            Intent chooser = shadowOf(app).getNextStartedActivity();
            assertNotNull(chooser);
            assertEquals(Intent.ACTION_CHOOSER, chooser.getAction());
            Intent target = chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class);
            assertNotNull(target);
            assertEquals(text, target.getStringExtra(Intent.EXTRA_TEXT));
        }

        CapturingResultReturner.reset();
        ShareAPI.onReceive(receiver, app, new Intent().putExtra("action", "send"));
        assertNull(shadowOf(app).getNextStartedActivity());
        assertTrue(CapturingResultReturner.singleOutput().contains("Nothing to share"));
    }

    @Test
    public void sendsTextDirectlyWhenDefaultReceiverIsRequested() {
        CapturingResultReturner.stdin = "hello";
        ShareAPI.onReceive(receiver, app, new Intent().putExtra("action", "send")
            .putExtra("default-receiver", true));
        Intent target = shadowOf(app).getNextStartedActivity();
        assertNotNull(target);
        assertEquals(Intent.ACTION_SEND, target.getAction());
        assertEquals("hello", target.getStringExtra(Intent.EXTRA_TEXT));
        assertEquals("text/plain", target.getType());
    }

    @Test
    public void extensionlessFilenameDoesNotMatchMimeExtension() throws Exception {
        for (String name : List.of("png", "archive.")) {
            File file = tempFolder.newFile(name);
            Files.writeString(file.toPath(), "data");
            ShareAPI.onReceive(receiver, app, new Intent()
                .putExtra("file", file.getAbsolutePath())
                .putExtra("default-receiver", true));
            Intent started = shadowOf(app).getNextStartedActivity();
            assertNotNull(started);
            assertEquals("Filename '" + name + "' must resolve to application/octet-stream",
                "application/octet-stream", started.getType());
        }
    }

    @Test
    public void catchesActivityNotFoundExceptionAndReportsError() throws Exception {
        AtomicBoolean startAttempted = new AtomicBoolean(false);
        Context throwingContext = new ContextWrapper(app) {
            @Override
            public void startActivity(Intent intent) {
                startAttempted.set(true);
                throw new ActivityNotFoundException("No handler installed");
            }
        };

        // Text share branch.
        CapturingResultReturner.stdin = "hello text";
        ShareAPI.onReceive(receiver, throwingContext, new Intent());
        assertTrue(startAttempted.get());
        assertTrue(CapturingResultReturner.singleOutput().contains("ERROR"));

        // File share branch.
        CapturingResultReturner.reset();
        startAttempted.set(false);
        File file = tempFolder.newFile("sample.txt");
        Files.writeString(file.toPath(), "hello file");
        ShareAPI.onReceive(receiver, throwingContext, new Intent()
            .putExtra("file", file.getAbsolutePath())
            .putExtra("default-receiver", true));
        assertTrue(startAttempted.get());
        assertTrue(CapturingResultReturner.singleOutput().contains("ERROR"));
    }
}
