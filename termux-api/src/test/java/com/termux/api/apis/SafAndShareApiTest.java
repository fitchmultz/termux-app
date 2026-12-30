package com.termux.api.apis;

import android.app.Activity;
import android.app.Application;
import android.content.ActivityNotFoundException;
import android.content.ContentProvider;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.MediaStore;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.api.TermuxApiReceiver;
import com.termux.api.util.ResultReturner;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowActivity;
import org.robolectric.shadows.ShadowContentResolver;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.RandomAccessFile;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = SafAndShareApiTest.CapturingResultReturner.class)
public class SafAndShareApiTest {

    private static final String TEST_DOC_AUTHORITY = "com.termux.api.test.documents";
    private static final long THREE_GIB = 3L * 1024L * 1024L * 1024L;

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    private Application app;
    private TermuxApiReceiver receiver;

    @Implements(value = ResultReturner.class, isInAndroidSdk = false)
    public static class CapturingResultReturner {
        static final List<String> outputs = new ArrayList<>();
        static String stdin = "";
        static Throwable lastException;

        static void reset() {
            outputs.clear();
            stdin = "";
            lastException = null;
        }

        @Implementation
        protected static void returnData(Object context, Intent intent, ResultReturner.ResultWriter writer) {
            returnData(context, intent, writer, null);
        }

        @Implementation
        protected static void returnData(Object context, Intent intent,
                                         ResultReturner.ResultWriter writer, Runnable onFinished) {
            try {
                if (writer instanceof ResultReturner.WithInput input) {
                    input.setInput(new ByteArrayInputStream(stdin.getBytes(StandardCharsets.UTF_8)));
                }
                if (writer instanceof ResultReturner.BinaryOutput binaryOutput) {
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    binaryOutput.setOutput(baos);
                    binaryOutput.writeResult(new PrintWriter(new StringWriter()));
                    outputs.add(baos.toString(StandardCharsets.UTF_8));
                } else {
                    StringWriter sw = new StringWriter();
                    if (writer != null) {
                        writer.writeResult(new PrintWriter(sw));
                    }
                    outputs.add(sw.toString());
                }
            } catch (Throwable t) {
                lastException = t;
            } finally {
                if (onFinished != null) {
                    onFinished.run();
                }
            }
        }
    }

    public static class FakeDocumentsProvider extends ContentProvider {
        static boolean returnNullQueryCursor = false;
        static boolean returnNullCreatedUri = false;
        static boolean returnNullOpenFile = false;
        static boolean emitNullStatColumns = false;
        static long statSize = THREE_GIB;
        static long statLastModified = 1_700_000_000_000L;
        static String createdMime;
        static RuntimeException providerFailure;

        static void reset() {
            returnNullQueryCursor = false;
            returnNullCreatedUri = false;
            returnNullOpenFile = false;
            emitNullStatColumns = false;
            statSize = THREE_GIB;
            statLastModified = 1_700_000_000_000L;
            createdMime = null;
            providerFailure = null;
        }

        @Override
        public boolean onCreate() {
            return true;
        }

        @Nullable
        @Override
        public Cursor query(@NonNull Uri uri, @Nullable String[] projection, @Nullable String selection,
                            @Nullable String[] selectionArgs, @Nullable String sortOrder) {
            if (providerFailure != null && !"children".equals(uri.getLastPathSegment())) {
                throw providerFailure;
            }
            if (returnNullQueryCursor) {
                return null;
            }
            MatrixCursor cursor = new MatrixCursor(new String[]{
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                DocumentsContract.Document.COLUMN_SIZE
            });
            cursor.addRow(new Object[]{
                "doc-1",
                "huge.bin",
                "application/octet-stream",
                emitNullStatColumns ? null : statLastModified,
                emitNullStatColumns ? null : statSize
            });
            return cursor;
        }

        @Nullable
        @Override
        public Bundle call(@NonNull String method, @Nullable String arg, @Nullable Bundle extras) {
            if (providerFailure != null) throw providerFailure;
            if ("android:createDocument".equals(method)) {
                createdMime = extras.getString(DocumentsContract.Document.COLUMN_MIME_TYPE);
                Bundle out = new Bundle();
                if (!returnNullCreatedUri) {
                    out.putParcelable("uri", DocumentsContract.buildDocumentUri(TEST_DOC_AUTHORITY, "created-1"));
                }
                return out;
            }
            return super.call(method, arg, extras);
        }

        @Nullable
        @Override
        public ParcelFileDescriptor openFile(@NonNull Uri uri, @NonNull String mode) throws FileNotFoundException {
            if (providerFailure != null) throw providerFailure;
            if (returnNullOpenFile) {
                return null;
            }
            throw new FileNotFoundException("not configured");
        }

        @Nullable
        @Override
        public String getType(@NonNull Uri uri) {
            return "application/octet-stream";
        }

        @Nullable
        @Override
        public Uri insert(@NonNull Uri uri, @Nullable ContentValues values) {
            return null;
        }

        @Override
        public int delete(@NonNull Uri uri, @Nullable String selection, @Nullable String[] selectionArgs) {
            return 0;
        }

        @Override
        public int update(@NonNull Uri uri, @Nullable ContentValues values, @Nullable String selection,
                          @Nullable String[] selectionArgs) {
            return 0;
        }
    }

    public static class TestableSAFActivity extends SAFAPI.SAFActivity {
        boolean simulateChangingConfigurations = false;
        boolean simulateFinishing = false;
        boolean finishAndRemoveTaskCalled = false;

        @Override
        public boolean isChangingConfigurations() {
            return simulateChangingConfigurations;
        }

        @Override
        public boolean isFinishing() {
            return simulateFinishing || super.isFinishing();
        }

        @Override
        public void finishAndRemoveTask() {
            finishAndRemoveTaskCalled = true;
            super.finishAndRemoveTask();
        }
    }

    @Before
    public void setUp() {
        app = RuntimeEnvironment.getApplication();
        receiver = new TermuxApiReceiver();
        CapturingResultReturner.reset();
        FakeDocumentsProvider.reset();
        Robolectric.buildContentProvider(FakeDocumentsProvider.class).create(TEST_DOC_AUTHORITY);
    }

    @After
    public void tearDown() {
        CapturingResultReturner.reset();
        FakeDocumentsProvider.reset();
    }

    // -------------------------------------------------------------------------
    // S24-8: SAFAPI null checks & error return paths
    // -------------------------------------------------------------------------

    @Test
    public void safApiMissingAndUnrecognizedMethodReturnErrorInsteadOfHanging() {
        SAFAPI.onReceive(receiver, app, new Intent());
        assertEquals("Missing safmethod must return an error instead of hanging",
            1, CapturingResultReturner.outputs.size());
        assertTrue(CapturingResultReturner.outputs.get(0).contains("ERROR"));

        SAFAPI.onReceive(receiver, app, new Intent().putExtra("safmethod", "doesNotExist"));
        assertEquals("Unrecognized safmethod must return an error instead of hanging",
            2, CapturingResultReturner.outputs.size());
        assertTrue(CapturingResultReturner.outputs.get(1).contains("ERROR"));
    }

    @Test
    public void safApiMissingExtrasAndMalformedTreeUriReturnErrors() {
        String[] methodsRequiringExtras = {
            "writeDocument",
            "readDocument",
            "createDocument",
            "listDirectory",
            "statURI",
            "removeDocument"
        };
        for (String method : methodsRequiringExtras) {
            CapturingResultReturner.reset();
            SAFAPI.onReceive(receiver, app, new Intent().putExtra("safmethod", method));
            assertEquals("Missing extras for " + method + " must call ResultReturner",
                1, CapturingResultReturner.outputs.size());
            assertTrue("Missing extras for " + method + " must emit error",
                CapturingResultReturner.outputs.get(0).contains("ERROR"));
        }

        // createDocument with treeuri but missing filename
        CapturingResultReturner.reset();
        Uri treeUri = DocumentsContract.buildTreeDocumentUri(TEST_DOC_AUTHORITY, "root");
        SAFAPI.onReceive(receiver, app, new Intent()
            .putExtra("safmethod", "createDocument")
            .putExtra("treeuri", treeUri.toString()));
        assertEquals(1, CapturingResultReturner.outputs.size());
        assertTrue(CapturingResultReturner.outputs.get(0).contains("ERROR"));

        // Malformed non-tree URI passed to statURI -> caught exception must still return an error
        CapturingResultReturner.reset();
        SAFAPI.onReceive(receiver, app, new Intent()
            .putExtra("safmethod", "statURI")
            .putExtra("uri", "content://" + TEST_DOC_AUTHORITY + "/not-a-tree"));
        assertEquals("Caught exception in SAFAPI must return an error instead of hanging",
            1, CapturingResultReturner.outputs.size());
        assertTrue(CapturingResultReturner.outputs.get(0).contains("ERROR"));
    }

    @Test
    public void safApiListDirectoryHandlesNullCursorWithoutNpeOrTruncatedJson() throws Exception {
        FakeDocumentsProvider.returnNullQueryCursor = true;
        Uri treeUri = DocumentsContract.buildTreeDocumentUri(TEST_DOC_AUTHORITY, "root");

        SAFAPI.onReceive(receiver, app, new Intent()
            .putExtra("safmethod", "listDirectory")
            .putExtra("treeuri", treeUri.toString()));

        assertNull("listDirectory must not throw NPE on null Cursor", CapturingResultReturner.lastException);
        assertEquals(1, CapturingResultReturner.outputs.size());
        JSONArray parsed = new JSONArray(CapturingResultReturner.outputs.get(0));
        assertEquals(0, parsed.length());
    }

    @Test
    public void safApiCreateDocumentHandlesNullReturnedUri() {
        FakeDocumentsProvider.returnNullCreatedUri = true;
        Uri treeUri = DocumentsContract.buildTreeDocumentUri(TEST_DOC_AUTHORITY, "root");

        SAFAPI.onReceive(receiver, app, new Intent()
            .putExtra("safmethod", "createDocument")
            .putExtra("treeuri", treeUri.toString())
            .putExtra("filename", "notes.txt"));

        assertNull("createDocument must not throw NPE when provider returns null URI",
            CapturingResultReturner.lastException);
        assertEquals(1, CapturingResultReturner.outputs.size());
        assertTrue(CapturingResultReturner.outputs.get(0).contains("ERROR"));
    }

    @Test
    public void safApiCreateDocumentDefaultsBlankMimeType() {
        var tree = DocumentsContract.buildTreeDocumentUri(TEST_DOC_AUTHORITY, "root");
        for (String mime : new String[]{ null, "", " \t ", "text/plain" }) {
            SAFAPI.onReceive(receiver, app, new Intent()
                .putExtra("safmethod", "createDocument")
                .putExtra("treeuri", tree.toString())
                .putExtra("filename", "notes.txt")
                .putExtra("mimetype", mime));
            assertEquals(mime == null || mime.isBlank() ? "application/octet-stream" : mime,
                FakeDocumentsProvider.createdMime);
            assertEquals("content://" + TEST_DOC_AUTHORITY + "/document/created-1\n",
                CapturingResultReturner.outputs.getFirst());
            CapturingResultReturner.reset();
        }
    }

    @Test
    public void safApiProviderFailuresReturnAnErrorInsteadOfEscapingOrTruncatingJson() {
        var tree = DocumentsContract.buildTreeDocumentUri(TEST_DOC_AUTHORITY, "root");
        var document = DocumentsContract.buildDocumentUri(TEST_DOC_AUTHORITY, "doc-1");
        for (String method : List.of("createDocument", "listDirectory", "statURI", "writeDocument")) {
            FakeDocumentsProvider.providerFailure = "listDirectory".equals(method)
                ? new IllegalStateException("provider disconnected")
                : new SecurityException("document access revoked");
            SAFAPI.onReceive(receiver, app, new Intent()
                .putExtra("safmethod", method)
                .putExtra("treeuri", tree.toString())
                .putExtra("uri", ("statURI".equals(method) ? tree : document).toString())
                .putExtra("filename", "notes.txt"));
            assertNull(method, CapturingResultReturner.lastException);
            assertEquals(method, 1, CapturingResultReturner.outputs.size());
            String output = CapturingResultReturner.outputs.getFirst();
            assertTrue(method + ": " + output, output.startsWith("ERROR: "));
            assertEquals(method, 1, output.lines().count());
            CapturingResultReturner.reset();
        }

        // Binary readDocument must fail transport with IOException rather than injecting ERROR text into binary stdout.
        FakeDocumentsProvider.providerFailure = new SecurityException("document access revoked");
        SAFAPI.onReceive(receiver, app, new Intent()
            .putExtra("safmethod", "readDocument")
            .putExtra("uri", document.toString()));
        assertTrue("Expected IOException for binary read failure, got: " + CapturingResultReturner.lastException,
            CapturingResultReturner.lastException instanceof java.io.IOException);
        assertTrue("Binary read failure must not inject error text into output",
            CapturingResultReturner.outputs.isEmpty() || CapturingResultReturner.outputs.getFirst().isEmpty());
        CapturingResultReturner.reset();
    }

    @Test
    public void safApiRemoveDocumentPreservesInvalidDocumentExitCode() {
        var document = DocumentsContract.buildDocumentUri(TEST_DOC_AUTHORITY, "doc-1");
        var request = new Intent().putExtra("safmethod", "removeDocument").putExtra("uri", document.toString());

        FakeDocumentsProvider.providerFailure = new IllegalArgumentException("No such document");
        SAFAPI.onReceive(receiver, app, new Intent(request));
        assertNull(CapturingResultReturner.lastException);
        assertEquals(List.of("2\n"), CapturingResultReturner.outputs);

        CapturingResultReturner.reset();
        FakeDocumentsProvider.providerFailure = new SecurityException("document access revoked");
        SAFAPI.onReceive(receiver, app, new Intent(request));
        assertNull(CapturingResultReturner.lastException);
        assertEquals(List.of("ERROR: Failed to remove document: document access revoked\n"),
            CapturingResultReturner.outputs);
    }

    @Test
    public void safApiReadAndWriteDocumentHandleNullStreamsWithoutNpe() {
        FakeDocumentsProvider.returnNullOpenFile = true;
        Uri docUri = DocumentsContract.buildDocumentUri(TEST_DOC_AUTHORITY, "doc-1");

        // readDocument: openInputStream returns null -> must throw FileNotFoundException, NOT NullPointerException
        SAFAPI.onReceive(receiver, app, new Intent()
            .putExtra("safmethod", "readDocument")
            .putExtra("uri", docUri.toString()));
        assertTrue("readDocument must fail with FileNotFoundException rather than NullPointerException, got: "
                + CapturingResultReturner.lastException,
            CapturingResultReturner.lastException instanceof FileNotFoundException);

        // writeDocument: openOutputStream returns null -> must return error cleanly, NOT NullPointerException
        CapturingResultReturner.reset();
        CapturingResultReturner.stdin = "payload";
        SAFAPI.onReceive(receiver, app, new Intent()
            .putExtra("safmethod", "writeDocument")
            .putExtra("uri", docUri.toString()));
        assertNull("writeDocument must not throw NPE when openOutputStream returns null",
            CapturingResultReturner.lastException);
        assertEquals(1, CapturingResultReturner.outputs.size());
        assertTrue(CapturingResultReturner.outputs.get(0).contains("ERROR"));
    }

    // -------------------------------------------------------------------------
    // S24-9: SAFActivity lifecycle & persistable flag masking
    // -------------------------------------------------------------------------

    @Test
    public void safActivityGuardsRecreationAndConfigChangeDestroy() {
        // Recreating with savedInstanceState != null must NOT relaunch ACTION_OPEN_DOCUMENT_TREE.
        Bundle savedState = new Bundle();
        ActivityController<TestableSAFActivity> recreatedController =
            Robolectric.buildActivity(TestableSAFActivity.class, new Intent());
        TestableSAFActivity recreated = recreatedController.create(savedState).get();
        assertNull("SAFActivity must not relaunch picker when savedInstanceState != null",
            shadowOf(recreated).getNextStartedActivityForResult());

        // Destroying due to configuration change must NOT call finishAndRemoveTask() or return "".
        recreated.simulateFinishing = false;
        recreated.simulateChangingConfigurations = true;
        recreatedController.destroy();
        assertFalse("Config change destroy must not call finishAndRemoveTask()",
            recreated.finishAndRemoveTaskCalled);
        assertTrue("Config change destroy must not prematurely return empty result",
            CapturingResultReturner.outputs.isEmpty());

        // Real user cancel (isFinishing && !isChangingConfigurations && !resultReturned) MUST return "".
        CapturingResultReturner.reset();
        ActivityController<TestableSAFActivity> cancelController =
            Robolectric.buildActivity(TestableSAFActivity.class, new Intent());
        TestableSAFActivity cancelled = cancelController.create().get();
        ShadowActivity.IntentForResult pickerLaunch = shadowOf(cancelled).getNextStartedActivityForResult();
        assertNotNull("Fresh SAFActivity must launch ACTION_OPEN_DOCUMENT_TREE", pickerLaunch);
        assertEquals(Intent.ACTION_OPEN_DOCUMENT_TREE, pickerLaunch.intent.getAction());

        cancelled.simulateFinishing = true;
        cancelled.simulateChangingConfigurations = false;
        cancelController.destroy();
        assertTrue("Normal finishing destroy without result must call finishAndRemoveTask()",
            cancelled.finishAndRemoveTaskCalled);
        assertEquals("Normal finishing destroy without result must return empty string",
            1, CapturingResultReturner.outputs.size());
        assertEquals("", CapturingResultReturner.outputs.get(0));
    }

    @Test
    public void safActivityMasksPersistableFlagsAndSkipsZeroFlags() {
        Uri readOnlyTree = DocumentsContract.buildTreeDocumentUri(TEST_DOC_AUTHORITY, "readonly");
        ActivityController<TestableSAFActivity> readOnlyController =
            Robolectric.buildActivity(TestableSAFActivity.class, new Intent());
        TestableSAFActivity readOnlyActivity = readOnlyController.create().get();

        Intent readOnlyResult = new Intent()
            .setData(readOnlyTree)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        readOnlyActivity.onActivityResult(0, Activity.RESULT_OK, readOnlyResult);

        var persisted = app.getContentResolver().getPersistedUriPermissions();
        assertEquals(1, persisted.size());
        assertEquals(readOnlyTree, persisted.get(0).getUri());
        assertTrue(persisted.get(0).isReadPermission());
        assertFalse("Must not request write permission when intent only granted read",
            persisted.get(0).isWritePermission());
        assertEquals(1, CapturingResultReturner.outputs.size());
        assertEquals(readOnlyTree.toString() + "\n", CapturingResultReturner.outputs.get(0));

        // Zero persistable flags -> must NOT call takePersistableUriPermission, still returns URI
        CapturingResultReturner.reset();
        Uri zeroFlagTree = DocumentsContract.buildTreeDocumentUri(TEST_DOC_AUTHORITY, "noflags");
        ActivityController<TestableSAFActivity> zeroFlagController =
            Robolectric.buildActivity(TestableSAFActivity.class, new Intent());
        TestableSAFActivity zeroFlagActivity = zeroFlagController.create().get();

        Intent zeroFlagResult = new Intent()
            .setData(zeroFlagTree)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        zeroFlagActivity.onActivityResult(0, Activity.RESULT_OK, zeroFlagResult);

        assertEquals("Must skip takePersistableUriPermission when persistable flags mask to 0",
            1, app.getContentResolver().getPersistedUriPermissions().size());
        assertEquals(1, CapturingResultReturner.outputs.size());
        assertEquals(zeroFlagTree.toString() + "\n", CapturingResultReturner.outputs.get(0));
    }

    @Test
    @Config(shadows = RejectingGrantResolver.class)
    public void safActivityReturnsSelectedUriWhenProviderDeniesPersistingGrant() {
        var uri = DocumentsContract.buildTreeDocumentUri(TEST_DOC_AUTHORITY, "transient");
        try (var controller = Robolectric.buildActivity(TestableSAFActivity.class, new Intent()).create()) {
            var activity = controller.get();
            var result = new Intent().setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            activity.onActivityResult(0, Activity.RESULT_OK, result);
            assertTrue(activity.isFinishing());
            RejectingGrantResolver resolver = org.robolectric.shadow.api.Shadow.extract(activity.getContentResolver());
            assertEquals(1, resolver.attempts);
        }
        assertEquals(List.of(uri + "\n"), CapturingResultReturner.outputs);
    }

    @Implements(ContentResolver.class)
    public static class RejectingGrantResolver extends ShadowContentResolver {
        int attempts;

        @Implementation @Override protected void takePersistableUriPermission(Uri uri, int flags) {
            attempts++;
            throw new SecurityException("No persistable grant");
        }
    }

    // -------------------------------------------------------------------------
    // S24-10: SAFAPI.statDocument null column guards & 64-bit size
    // -------------------------------------------------------------------------

    @Test
    public void safApiStatDocumentHandles64BitSizeAndNullColumns() throws Exception {
        Uri treeUri = DocumentsContract.buildTreeDocumentUri(TEST_DOC_AUTHORITY, "doc-1");

        // 3 GiB file size must not overflow 32-bit int
        FakeDocumentsProvider.emitNullStatColumns = false;
        FakeDocumentsProvider.statSize = THREE_GIB;
        SAFAPI.onReceive(receiver, app, new Intent()
            .putExtra("safmethod", "statURI")
            .putExtra("uri", treeUri.toString()));

        assertEquals(1, CapturingResultReturner.outputs.size());
        JSONObject largeStat = new JSONObject(CapturingResultReturner.outputs.get(0));
        assertEquals("COLUMN_SIZE must use getLong() without 32-bit overflow",
            THREE_GIB, largeStat.getLong("length"));
        assertEquals(FakeDocumentsProvider.statLastModified, largeStat.getLong("last_modified"));

        // NULL COLUMN_LAST_MODIFIED and COLUMN_SIZE must be omitted rather than emitted as 0
        CapturingResultReturner.reset();
        FakeDocumentsProvider.emitNullStatColumns = true;
        SAFAPI.onReceive(receiver, app, new Intent()
            .putExtra("safmethod", "statURI")
            .putExtra("uri", treeUri.toString()));

        assertEquals(1, CapturingResultReturner.outputs.size());
        JSONObject nullStat = new JSONObject(CapturingResultReturner.outputs.get(0));
        assertFalse("Null COLUMN_LAST_MODIFIED must be omitted", nullStat.has("last_modified"));
        assertFalse("Null COLUMN_SIZE must be omitted", nullStat.has("length"));
    }

    // -------------------------------------------------------------------------
    // S24-11: ShareAPI.ContentProvider 64-bit SIZE & null URI/path guards
    // -------------------------------------------------------------------------

    @Test
    public void shareContentProviderReturns64BitSizeAndGuardsNullUriOrPath() throws Exception {
        ShareAPI.ContentProvider provider = Robolectric.buildContentProvider(ShareAPI.ContentProvider.class).get();

        // Null URI and opaque URI (getPath() == null)
        assertNull("query(null) must return null", provider.query(null, null, null, null, null));
        Uri opaqueUri = Uri.parse("mailto:test@example.com");
        assertNull(opaqueUri.getPath());
        assertNull("query(opaqueUri) with null path must return null",
            provider.query(opaqueUri, null, null, null, null));

        assertThrows(FileNotFoundException.class, () -> provider.openFile(null, "r"));
        assertThrows(FileNotFoundException.class, () -> provider.openFile(opaqueUri, "r"));

        // Sparse 3 GiB file verifies SIZE is returned as long without 32-bit truncation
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

    // -------------------------------------------------------------------------
    // S24-12: ShareAPI default action, extensionless MIME & ActivityNotFoundException
    // -------------------------------------------------------------------------

    @Test
    public void shareApiInvalidActionDefaultsToActionView() {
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
    public void shareApiPreservesTextWhitespaceButDoesNotShareEmptyInput() {
        for (String text : List.of("  first line\nsecond line  \n", " \t\n")) {
            CapturingResultReturner.stdin = text;
            ShareAPI.onReceive(receiver, app, new Intent().putExtra("action", "send"));
            Intent chooser = shadowOf(app).getNextStartedActivity();
            assertNotNull(chooser);
            assertEquals(Intent.ACTION_CHOOSER, chooser.getAction());
            Intent target = chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class);
            assertEquals(text, target.getStringExtra(Intent.EXTRA_TEXT));
        }

        CapturingResultReturner.reset();
        ShareAPI.onReceive(receiver, app, new Intent().putExtra("action", "send"));
        assertNull(shadowOf(app).getNextStartedActivity());
        assertTrue(CapturingResultReturner.outputs.getFirst().contains("Nothing to share"));
    }

    @Test
    public void shareApiSendsTextDirectlyWhenDefaultReceiverIsRequested() {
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
    public void shareApiExtensionlessFilenameDoesNotMatchMimeExtension() throws Exception {
        File extensionlessPng = tempFolder.newFile("png");
        try (FileOutputStream out = new FileOutputStream(extensionlessPng)) {
            out.write("not an image".getBytes(StandardCharsets.UTF_8));
        }
        File trailingDot = tempFolder.newFile("archive.");
        try (FileOutputStream out = new FileOutputStream(trailingDot)) {
            out.write("data".getBytes(StandardCharsets.UTF_8));
        }

        ShareAPI.onReceive(receiver, app, new Intent()
            .putExtra("file", extensionlessPng.getAbsolutePath())
            .putExtra("default-receiver", true));
        Intent extensionlessIntent = shadowOf(app).getNextStartedActivity();
        assertNotNull(extensionlessIntent);
        assertEquals("Extensionless file named 'png' must not resolve to image/png",
            "application/octet-stream", extensionlessIntent.getType());

        ShareAPI.onReceive(receiver, app, new Intent()
            .putExtra("file", trailingDot.getAbsolutePath())
            .putExtra("default-receiver", true));
        Intent trailingDotIntent = shadowOf(app).getNextStartedActivity();
        assertNotNull(trailingDotIntent);
        assertEquals("Trailing-dot filename must resolve to application/octet-stream",
            "application/octet-stream", trailingDotIntent.getType());
    }

    @Test
    public void shareApiCatchesActivityNotFoundExceptionAndReportsError() throws Exception {
        AtomicBoolean startAttempted = new AtomicBoolean(false);
        Context throwingContext = new ContextWrapper(app) {
            @Override
            public void startActivity(Intent intent) {
                startAttempted.set(true);
                throw new ActivityNotFoundException("No handler installed");
            }
        };

        // Text share branch
        CapturingResultReturner.stdin = "hello text";
        ShareAPI.onReceive(receiver, throwingContext, new Intent());
        assertTrue(startAttempted.get());
        assertNull("ActivityNotFoundException must be caught, not propagated", CapturingResultReturner.lastException);
        assertEquals(1, CapturingResultReturner.outputs.size());
        assertTrue(CapturingResultReturner.outputs.get(0).contains("ERROR"));

        // File share branch
        CapturingResultReturner.reset();
        startAttempted.set(false);
        File file = tempFolder.newFile("sample.txt");
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write("hello file".getBytes(StandardCharsets.UTF_8));
        }
        ShareAPI.onReceive(receiver, throwingContext, new Intent()
            .putExtra("file", file.getAbsolutePath())
            .putExtra("default-receiver", true));
        assertTrue(startAttempted.get());
        assertNull("ActivityNotFoundException must be caught on file share", CapturingResultReturner.lastException);
        assertEquals(1, CapturingResultReturner.outputs.size());
        assertTrue(CapturingResultReturner.outputs.get(0).contains("ERROR"));
    }
}
