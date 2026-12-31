package com.termux.api.apis;

import android.app.Activity;
import android.app.Application;
import android.content.ContentProvider;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.api.TermuxApiReceiver;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowActivity;
import org.robolectric.shadows.ShadowContentResolver;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.List;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = CapturingResultReturner.class)
public class SafApiTest {

    private static final String TEST_DOC_AUTHORITY = "com.termux.api.test.documents";
    private static final long THREE_GIB = 3L * 1024L * 1024L * 1024L;

    private Application app;
    private TermuxApiReceiver receiver;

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

    @Implements(ContentResolver.class)
    public static class RejectingGrantResolver extends ShadowContentResolver {
        int attempts;

        @Implementation
        @Override
        protected void takePersistableUriPermission(Uri uri, int flags) {
            attempts++;
            throw new SecurityException("No persistable grant");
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

    @Test
    public void invalidRequestsReturnErrorsInsteadOfHanging() {
        Uri treeUri = DocumentsContract.buildTreeDocumentUri(TEST_DOC_AUTHORITY, "root");
        List<Intent> invalidIntents = List.of(
            new Intent(),
            new Intent().putExtra("safmethod", "doesNotExist"),
            new Intent().putExtra("safmethod", "writeDocument"),
            new Intent().putExtra("safmethod", "readDocument"),
            new Intent().putExtra("safmethod", "createDocument"),
            new Intent().putExtra("safmethod", "listDirectory"),
            new Intent().putExtra("safmethod", "statURI"),
            new Intent().putExtra("safmethod", "removeDocument"),
            new Intent().putExtra("safmethod", "createDocument").putExtra("treeuri", treeUri.toString()),
            new Intent().putExtra("safmethod", "statURI")
                .putExtra("uri", "content://" + TEST_DOC_AUTHORITY + "/not-a-tree")
        );
        for (Intent intent : invalidIntents) {
            CapturingResultReturner.reset();
            SAFAPI.onReceive(receiver, app, intent);
            String output = CapturingResultReturner.singleOutput();
            assertTrue("Expected ERROR for " + intent.getStringExtra("safmethod") + ", got: " + output,
                output.contains("ERROR"));
        }
    }

    @Test
    public void listDirectoryHandlesNullCursorWithoutNpeOrTruncatedJson() throws Exception {
        FakeDocumentsProvider.returnNullQueryCursor = true;
        Uri treeUri = DocumentsContract.buildTreeDocumentUri(TEST_DOC_AUTHORITY, "root");

        SAFAPI.onReceive(receiver, app, new Intent()
            .putExtra("safmethod", "listDirectory")
            .putExtra("treeuri", treeUri.toString()));

        JSONArray parsed = new JSONArray(CapturingResultReturner.singleOutput());
        assertEquals(0, parsed.length());
    }

    @Test
    public void createDocumentHandlesNullReturnedUri() {
        FakeDocumentsProvider.returnNullCreatedUri = true;
        Uri treeUri = DocumentsContract.buildTreeDocumentUri(TEST_DOC_AUTHORITY, "root");

        SAFAPI.onReceive(receiver, app, new Intent()
            .putExtra("safmethod", "createDocument")
            .putExtra("treeuri", treeUri.toString())
            .putExtra("filename", "notes.txt"));

        assertTrue(CapturingResultReturner.singleOutput().contains("ERROR"));
    }

    @Test
    public void createDocumentDefaultsBlankMimeType() {
        Uri tree = DocumentsContract.buildTreeDocumentUri(TEST_DOC_AUTHORITY, "root");
        for (String mime : new String[]{ null, "", " \t ", "text/plain" }) {
            CapturingResultReturner.reset();
            SAFAPI.onReceive(receiver, app, new Intent()
                .putExtra("safmethod", "createDocument")
                .putExtra("treeuri", tree.toString())
                .putExtra("filename", "notes.txt")
                .putExtra("mimetype", mime));
            assertEquals(mime == null || mime.isBlank() ? "application/octet-stream" : mime,
                FakeDocumentsProvider.createdMime);
            assertEquals("content://" + TEST_DOC_AUTHORITY + "/document/created-1\n",
                CapturingResultReturner.singleOutput());
        }
    }

    @Test
    public void providerFailuresReturnAnErrorInsteadOfEscapingOrTruncatingJson() {
        Uri tree = DocumentsContract.buildTreeDocumentUri(TEST_DOC_AUTHORITY, "root");
        Uri document = DocumentsContract.buildDocumentUri(TEST_DOC_AUTHORITY, "doc-1");
        for (String method : List.of("createDocument", "listDirectory", "statURI", "writeDocument")) {
            CapturingResultReturner.reset();
            FakeDocumentsProvider.providerFailure = "listDirectory".equals(method)
                ? new IllegalStateException("provider disconnected")
                : new SecurityException("document access revoked");
            SAFAPI.onReceive(receiver, app, new Intent()
                .putExtra("safmethod", method)
                .putExtra("treeuri", tree.toString())
                .putExtra("uri", ("statURI".equals(method) ? tree : document).toString())
                .putExtra("filename", "notes.txt"));
            String output = CapturingResultReturner.singleOutput();
            assertTrue(method + ": " + output, output.startsWith("ERROR: "));
            assertEquals(method, 1, output.lines().count());
        }

        // Binary readDocument must fail transport with IOException rather than injecting ERROR text into stdout.
        CapturingResultReturner.reset();
        CapturingResultReturner.captureExceptions = true;
        FakeDocumentsProvider.providerFailure = new SecurityException("document access revoked");
        SAFAPI.onReceive(receiver, app, new Intent()
            .putExtra("safmethod", "readDocument")
            .putExtra("uri", document.toString()));
        assertTrue("Expected IOException for binary read failure, got: " + CapturingResultReturner.lastException,
            CapturingResultReturner.lastException instanceof IOException);
        assertTrue("Binary read failure must not inject error text into output",
            CapturingResultReturner.outputs.isEmpty() || CapturingResultReturner.outputs.getFirst().isEmpty());
    }

    @Test
    public void removeDocumentPreservesInvalidDocumentExitCode() {
        Uri document = DocumentsContract.buildDocumentUri(TEST_DOC_AUTHORITY, "doc-1");
        Intent request = new Intent().putExtra("safmethod", "removeDocument").putExtra("uri", document.toString());

        FakeDocumentsProvider.providerFailure = new IllegalArgumentException("No such document");
        SAFAPI.onReceive(receiver, app, new Intent(request));
        assertEquals("2\n", CapturingResultReturner.singleOutput());

        CapturingResultReturner.reset();
        FakeDocumentsProvider.providerFailure = new SecurityException("document access revoked");
        SAFAPI.onReceive(receiver, app, new Intent(request));
        assertEquals("ERROR: Failed to remove document: document access revoked\n",
            CapturingResultReturner.singleOutput());
    }

    @Test
    public void readAndWriteDocumentHandleNullStreamsWithoutNpe() {
        FakeDocumentsProvider.returnNullOpenFile = true;
        Uri docUri = DocumentsContract.buildDocumentUri(TEST_DOC_AUTHORITY, "doc-1");

        // readDocument: openInputStream returns null -> must throw FileNotFoundException, NOT NPE.
        CapturingResultReturner.captureExceptions = true;
        SAFAPI.onReceive(receiver, app, new Intent()
            .putExtra("safmethod", "readDocument")
            .putExtra("uri", docUri.toString()));
        assertTrue("readDocument must fail with FileNotFoundException rather than NullPointerException, got: "
                + CapturingResultReturner.lastException,
            CapturingResultReturner.lastException instanceof FileNotFoundException);

        // writeDocument: openOutputStream returns null -> must return error cleanly, NOT NPE.
        CapturingResultReturner.reset();
        CapturingResultReturner.stdin = "payload";
        SAFAPI.onReceive(receiver, app, new Intent()
            .putExtra("safmethod", "writeDocument")
            .putExtra("uri", docUri.toString()));
        assertTrue(CapturingResultReturner.singleOutput().contains("ERROR"));
    }

    @Test
    public void safActivityGuardsRecreationAndConfigChangeDestroy() {
        // Recreating with savedInstanceState != null must NOT relaunch ACTION_OPEN_DOCUMENT_TREE.
        ActivityController<TestableSAFActivity> recreatedController =
            Robolectric.buildActivity(TestableSAFActivity.class, new Intent());
        TestableSAFActivity recreated = recreatedController.create(new Bundle()).get();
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
        assertEquals("", CapturingResultReturner.singleOutput());
    }

    @Test
    public void safActivityMasksPersistableFlagsAndSkipsZeroFlags() {
        Uri readOnlyTree = DocumentsContract.buildTreeDocumentUri(TEST_DOC_AUTHORITY, "readonly");
        TestableSAFActivity readOnlyActivity = Robolectric.buildActivity(TestableSAFActivity.class, new Intent())
            .create().get();

        Intent readOnlyResult = new Intent()
            .setData(readOnlyTree)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        readOnlyActivity.handleTreeResult(Activity.RESULT_OK, readOnlyResult);

        var persisted = app.getContentResolver().getPersistedUriPermissions();
        assertEquals(1, persisted.size());
        assertEquals(readOnlyTree, persisted.getFirst().getUri());
        assertTrue(persisted.getFirst().isReadPermission());
        assertFalse("Must not request write permission when intent only granted read",
            persisted.getFirst().isWritePermission());
        assertEquals(readOnlyTree + "\n", CapturingResultReturner.singleOutput());

        // Zero persistable flags -> must NOT call takePersistableUriPermission, still returns URI.
        CapturingResultReturner.reset();
        Uri zeroFlagTree = DocumentsContract.buildTreeDocumentUri(TEST_DOC_AUTHORITY, "noflags");
        TestableSAFActivity zeroFlagActivity = Robolectric.buildActivity(TestableSAFActivity.class, new Intent())
            .create().get();
        zeroFlagActivity.handleTreeResult(Activity.RESULT_OK,
            new Intent().setData(zeroFlagTree).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));

        assertEquals("Must skip takePersistableUriPermission when persistable flags mask to 0",
            1, app.getContentResolver().getPersistedUriPermissions().size());
        assertEquals(zeroFlagTree + "\n", CapturingResultReturner.singleOutput());
    }

    @Test
    @Config(shadows = { CapturingResultReturner.class, RejectingGrantResolver.class })
    public void safActivityReturnsSelectedUriWhenProviderDeniesPersistingGrant() {
        Uri uri = DocumentsContract.buildTreeDocumentUri(TEST_DOC_AUTHORITY, "transient");
        try (var controller = Robolectric.buildActivity(TestableSAFActivity.class, new Intent()).create()) {
            TestableSAFActivity activity = controller.get();
            Intent result = new Intent().setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            activity.handleTreeResult(Activity.RESULT_OK, result);
            assertTrue(activity.isFinishing());
            RejectingGrantResolver resolver = Shadow.extract(activity.getContentResolver());
            assertEquals(1, resolver.attempts);
        }
        assertEquals(uri + "\n", CapturingResultReturner.singleOutput());
    }

    @Test
    public void statDocumentHandles64BitSizeAndNullColumns() throws Exception {
        Uri treeUri = DocumentsContract.buildTreeDocumentUri(TEST_DOC_AUTHORITY, "doc-1");

        // 3 GiB file size must not overflow 32-bit int.
        FakeDocumentsProvider.emitNullStatColumns = false;
        FakeDocumentsProvider.statSize = THREE_GIB;
        SAFAPI.onReceive(receiver, app, new Intent()
            .putExtra("safmethod", "statURI")
            .putExtra("uri", treeUri.toString()));

        JSONObject largeStat = new JSONObject(CapturingResultReturner.singleOutput());
        assertEquals("COLUMN_SIZE must use getLong() without 32-bit overflow",
            THREE_GIB, largeStat.getLong("length"));
        assertEquals(FakeDocumentsProvider.statLastModified, largeStat.getLong("last_modified"));

        // NULL COLUMN_LAST_MODIFIED and COLUMN_SIZE must be omitted rather than emitted as 0.
        CapturingResultReturner.reset();
        FakeDocumentsProvider.emitNullStatColumns = true;
        SAFAPI.onReceive(receiver, app, new Intent()
            .putExtra("safmethod", "statURI")
            .putExtra("uri", treeUri.toString()));

        JSONObject nullStat = new JSONObject(CapturingResultReturner.singleOutput());
        assertFalse("Null COLUMN_LAST_MODIFIED must be omitted", nullStat.has("last_modified"));
        assertFalse("Null COLUMN_SIZE must be omitted", nullStat.has("length"));
    }
}
