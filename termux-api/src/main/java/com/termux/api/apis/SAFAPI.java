package com.termux.api.apis;

import android.content.Context;
import android.content.Intent;
import android.content.UriPermission;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.FileUtils;
import android.provider.DocumentsContract;
import android.util.JsonWriter;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.documentfile.provider.DocumentFile;

import com.termux.api.TermuxApiReceiver;
import com.termux.api.util.ResultReturner;
import com.termux.shared.data.IntentUtils;
import com.termux.shared.logger.Logger;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;

public class SAFAPI {

    private static final String LOG_TAG = "SAFAPI";

    public static class SAFActivity extends AppCompatActivity {

        private static final String STATE_RESULT_RETURNED = "result_returned";

        private boolean resultReturned = false;

        private static final String LOG_TAG = "SAFActivity";

        private ActivityResultLauncher<Intent> openTreeLauncher;

        @Override
        protected void onCreate(@Nullable Bundle savedInstanceState) {
            Logger.logDebug(LOG_TAG, "onCreate");

            super.onCreate(savedInstanceState);
            openTreeLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> handleTreeResult(result.getResultCode(), result.getData()));
            if (savedInstanceState != null) {
                resultReturned = savedInstanceState.getBoolean(STATE_RESULT_RETURNED, false);
            } else {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                openTreeLauncher.launch(i);
            }
        }

        @Override
        protected void onSaveInstanceState(@NonNull Bundle outState) {
            super.onSaveInstanceState(outState);
            outState.putBoolean(STATE_RESULT_RETURNED, resultReturned);
        }

        @Override
        protected void onDestroy() {
            Logger.logDebug(LOG_TAG, "onDestroy");

            super.onDestroy();
            if (isFinishing() && !isChangingConfigurations() && !resultReturned) {
                finishAndRemoveTask();
                ResultReturner.returnData(this, getIntent(), out -> out.write(""));
                resultReturned = true;
            }
        }

        void handleTreeResult(int resultCode, @Nullable Intent data) {
            Logger.logVerbose(LOG_TAG, "handleTreeResult: resultCode: " + resultCode + ", data: " + IntentUtils.getIntentString(data));

            if (resultCode == RESULT_OK && data != null) {
                Uri uri = data.getData();
                if (uri != null) {
                    int rawFlags = data.getFlags();
                    int persistableFlags = 0;
                    if ((rawFlags & Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0) {
                        persistableFlags |= Intent.FLAG_GRANT_READ_URI_PERMISSION;
                    }
                    if ((rawFlags & Intent.FLAG_GRANT_WRITE_URI_PERMISSION) != 0) {
                        persistableFlags |= Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
                    }
                    if (persistableFlags != 0) {
                        try {
                            getContentResolver().takePersistableUriPermission(uri, persistableFlags);
                        } catch (SecurityException e) {
                            Logger.logStackTraceWithMessage(LOG_TAG, "Could not persist document tree access", e);
                        }
                    }
                    resultReturned = true;
                    ResultReturner.returnData(this, getIntent(), out -> out.println(uri));
                }
            }
            finish();
        }
    }

    private static void returnError(TermuxApiReceiver apiReceiver, Context context, Intent intent, String message) {
        Logger.logError(LOG_TAG, message);
        ResultReturner.returnData(apiReceiver, context, intent, out -> out.println("ERROR: " + message));
    }

    public static void onReceive(TermuxApiReceiver apiReceiver, Context context, Intent intent) {
        Logger.logDebug(LOG_TAG, "onReceive");

        String method = intent.getStringExtra("safmethod");
        if (method == null) {
            returnError(apiReceiver, context, intent, "safmethod extra null");
            return;
        }
        try {
            switch (method) {
                case "getManagedDocumentTrees":
                    getManagedDocumentTrees(apiReceiver, context, intent);
                    break;
                case "manageDocumentTree":
                    manageDocumentTree(context, intent);
                    break;
                case "writeDocument":
                    writeDocument(apiReceiver, context, intent);
                    break;
                case "createDocument":
                    createDocument(apiReceiver, context, intent);
                    break;
                case "readDocument":
                    readDocument(apiReceiver, context, intent);
                    break;
                case "listDirectory":
                    listDirectory(apiReceiver, context, intent);
                    break;
                case "removeDocument":
                    removeDocument(apiReceiver, context, intent);
                    break;
                case "statURI":
                    statURI(apiReceiver, context, intent);
                    break;
                default:
                    returnError(apiReceiver, context, intent, "Unrecognized safmethod: '" + method + "'");
            }
        } catch (Exception e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Error in SAFAPI", e);
            String message = e.getMessage() != null && !e.getMessage().isEmpty()
                ? e.getMessage()
                : e.getClass().getSimpleName();
            ResultReturner.returnData(apiReceiver, context, intent, out -> out.println("ERROR: " + message));
        }
    }

    private static void getManagedDocumentTrees(TermuxApiReceiver apiReceiver, Context context, Intent intent) {
        returnProviderJson(apiReceiver, context, intent, "Failed to list managed document trees", new ResultReturner.ResultJsonWriter()
        {
            @Override
            public void writeJson(JsonWriter out) throws Exception {
                out.beginArray();
                for (UriPermission p : context.getContentResolver().getPersistedUriPermissions()) {
                    statDocument(out, context, treeUriToDocumentUri(p.getUri()));
                }
                out.endArray();
            }
        });
    }

    private static void manageDocumentTree(Context context, Intent intent) {
        Intent i = new Intent(context, SAFActivity.class);
        i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ResultReturner.copyIntentExtras(intent, i);
        context.startActivity(i);
    }

    private static void writeDocument(TermuxApiReceiver apiReceiver, Context context, Intent intent) {
        String uri = intent.getStringExtra("uri");
        if (uri == null) {
            returnError(apiReceiver, context, intent, "uri extra null");
            return;
        }
        DocumentFile f = DocumentFile.fromSingleUri(context, Uri.parse(uri));
        if (f == null) {
            returnError(apiReceiver, context, intent, "Invalid URI: " + uri);
            return;
        }
        writeDocumentFile(apiReceiver, context, intent, f);
    }

    private static void createDocument(TermuxApiReceiver apiReceiver, Context context, Intent intent) {
        String treeURIString = intent.getStringExtra("treeuri");
        if (treeURIString == null) {
            returnError(apiReceiver, context, intent, "treeuri extra null");
            return;
        }
        String name = intent.getStringExtra("filename");
        if (name == null) {
            returnError(apiReceiver, context, intent, "filename extra null");
            return;
        }
        String requestedMime = intent.getStringExtra("mimetype");
        String mime = requestedMime == null || requestedMime.isBlank() ? "application/octet-stream" : requestedMime;
        Uri treeURI = Uri.parse(treeURIString);
        String id = DocumentsContract.getTreeDocumentId(treeURI);
        try {
            id = DocumentsContract.getDocumentId(treeURI);
        } catch (IllegalArgumentException ignored) {}
        final String finalId = id;
        ResultReturner.returnData(apiReceiver, context, intent, out -> {
            try {
                Uri createdUri = DocumentsContract.createDocument(
                    context.getContentResolver(),
                    DocumentsContract.buildDocumentUriUsingTree(treeURI, finalId),
                    mime,
                    name
                );
                if (createdUri == null) {
                    Logger.logError(LOG_TAG, "Failed to create document: " + name);
                    out.println("ERROR: Failed to create document");
                    return;
                }
                out.println(createdUri);
            } catch (FileNotFoundException | RuntimeException e) {
                out.println(providerError("Failed to create document", e));
            }
        });
    }

    private static void readDocument(TermuxApiReceiver apiReceiver, Context context, Intent intent) {
        String uri = intent.getStringExtra("uri");
        if (uri == null) {
            returnError(apiReceiver, context, intent, "uri extra null");
            return;
        }
        DocumentFile f = DocumentFile.fromSingleUri(context, Uri.parse(uri));
        if (f == null) {
            returnError(apiReceiver, context, intent, "Invalid URI: " + uri);
            return;
        }
        returnDocumentFile(apiReceiver, context, intent, f);
    }

    private static void listDirectory(TermuxApiReceiver apiReceiver, Context context, Intent intent) {
        String treeURIString = intent.getStringExtra("treeuri");
        if (treeURIString == null) {
            returnError(apiReceiver, context, intent, "treeuri extra null");
            return;
        }
        Uri treeURI = Uri.parse(treeURIString);
        String id = DocumentsContract.getTreeDocumentId(treeURI);
        try {
            id = DocumentsContract.getDocumentId(treeURI);
        } catch (IllegalArgumentException ignored) {}
        Uri childDocumentsUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeURI, id);
        returnStagedProviderJson(apiReceiver, context, intent, "Failed to list directory", new ResultReturner.ResultJsonWriter()
        {
            @Override
            public void writeJson(JsonWriter out) throws Exception {
                out.beginArray();
                try (Cursor c = context.getContentResolver().query(childDocumentsUri, new String[] {
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID }, null, null, null)) {
                    if (c != null) {
                        while (c.moveToNext()) {
                            String documentId = c.getString(0);
                            Uri documentUri = DocumentsContract.buildDocumentUriUsingTree(treeURI, documentId);
                            statDocument(out, context, documentUri);
                        }
                    }
                }
                out.endArray();
            }
        });
    }

    private static void statURI(TermuxApiReceiver apiReceiver, Context context, Intent intent) {
        String uriString = intent.getStringExtra("uri");
        if (uriString == null) {
            returnError(apiReceiver, context, intent, "uri extra null");
            return;
        }
        Uri docUri = treeUriToDocumentUri(Uri.parse(uriString));
        returnProviderJson(apiReceiver, context, intent, "Failed to stat document", new ResultReturner.ResultJsonWriter()
        {
            @Override
            public void writeJson(JsonWriter out) throws Exception {
                statDocument(out, context, docUri);
            }
        });
    }


    private static void removeDocument(TermuxApiReceiver apiReceiver, Context context, Intent intent) {
        String uri = intent.getStringExtra("uri");
        if (uri == null) {
            returnError(apiReceiver, context, intent, "uri extra null");
            return;
        }
        ResultReturner.returnData(apiReceiver, context, intent, out -> {
            try {
                if (DocumentsContract.deleteDocument(context.getContentResolver(), Uri.parse(uri))) {
                    out.println(0);
                } else {
                    out.println(1);
                }
            } catch (FileNotFoundException | IllegalArgumentException e) {
                out.println(2);
            } catch (RuntimeException e) {
                out.println(providerError("Failed to remove document", e));
            }
        });
    }

    private static void returnStagedProviderJson(TermuxApiReceiver apiReceiver, Context context, Intent intent,
                                                 String error, ResultReturner.ResultJsonWriter writer) {
        ResultReturner.returnData(apiReceiver, context, intent, out -> {
            // Stage potentially large directory listings in a cache file so heap stays bounded
            // while still avoiding partial JSON output if the provider fails mid-iteration.
            File tempFile = File.createTempFile("termux-saf-list-", ".json", context.getCacheDir());
            try {
                try (PrintWriter staged = new PrintWriter(new BufferedWriter(
                        new OutputStreamWriter(new FileOutputStream(tempFile), StandardCharsets.UTF_8)))) {
                    writer.writeResult(staged);
                    staged.flush();
                    if (staged.checkError()) {
                        throw new IOException("Failed to stage SAF directory listing");
                    }
                } catch (RuntimeException e) {
                    out.println(providerError(error, e));
                    return;
                }
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(new FileInputStream(tempFile), StandardCharsets.UTF_8))) {
                    char[] buf = new char[8192];
                    int read;
                    while ((read = reader.read(buf)) != -1) {
                        out.write(buf, 0, read);
                    }
                }
            } finally {
                if (!tempFile.delete() && tempFile.exists()) {
                    Logger.logWarn(LOG_TAG, "Failed to delete temp SAF staging file: " + tempFile.getName());
                }
            }
        });
    }

    private static void returnProviderJson(TermuxApiReceiver apiReceiver, Context context, Intent intent, String error,
                                           ResultReturner.ResultJsonWriter writer) {
        ResultReturner.returnData(apiReceiver, context, intent, out -> {
            // A provider can fail midway through a query. Do not send partial JSON before the error.
            StringWriter json = new StringWriter();
            try {
                writer.writeResult(new PrintWriter(json));
            } catch (RuntimeException e) {
                out.println(providerError(error, e));
                return;
            }
            out.print(json);
        });
    }

    private static String providerError(String message, Exception e) {
        Logger.logStackTraceWithMessage(LOG_TAG, message, e);
        String detail = e.getMessage();
        return "ERROR: " + message + (detail == null || detail.isBlank() ? "" : ": " + detail);
    }

    private static Uri treeUriToDocumentUri(Uri tree) {
        String id = DocumentsContract.getTreeDocumentId(tree);
        try {
            id = DocumentsContract.getDocumentId(tree);
        } catch (IllegalArgumentException ignored) {}
        return DocumentsContract.buildDocumentUriUsingTree(tree, id);
    }

    private static void statDocument(JsonWriter out, Context context, Uri uri) throws Exception {
        try (Cursor c = context.getContentResolver().query(uri, null, null, null, null)) {
            if (c == null || !c.moveToFirst()) {
                return;
            }
            int index;
            String mime = null;
            out.beginObject();

            index = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME);
            if (index >= 0) {
                out.name("name");
                out.value(c.getString(index));
            }

            index = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE);
            if (index >= 0) {
                out.name("type");
                mime = c.getString(index);
                out.value(mime);
            }

            out.name("uri");
            out.value(uri.toString());

            index = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED);
            if (index >= 0 && !c.isNull(index)) {
                out.name("last_modified");
                out.value(c.getLong(index));
            }

            if (mime != null && !DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                index = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE);
                if (index >= 0 && !c.isNull(index)) {
                    out.name("length");
                    out.value(c.getLong(index));
                }
            }

            out.endObject();
        }
    }

    private static void returnDocumentFile(TermuxApiReceiver apiReceiver, Context context, Intent intent, DocumentFile f) {
        ResultReturner.returnData(apiReceiver, context, intent, new ResultReturner.BinaryOutput()
        {
            @Override
            public void writeResult(OutputStream out) throws Exception {
                try (InputStream in = context.getContentResolver().openInputStream(f.getUri())) {
                    if (in == null) {
                        Logger.logError(LOG_TAG, "Failed to open input stream for URI: " + f.getUri());
                        throw new FileNotFoundException("Failed to open input stream for URI: " + f.getUri());
                    }
                    FileUtils.copy(in, out);
                } catch (RuntimeException e) {
                    Logger.logStackTraceWithMessage(LOG_TAG, "Failed to read document", e);
                    throw new IOException("Failed to read document: " + e.getMessage(), e);
                }
            }
        });
    }

    private static void writeDocumentFile(TermuxApiReceiver apiReceiver, Context context, Intent intent, DocumentFile f) {
        ResultReturner.returnData(apiReceiver, context, intent, new ResultReturner.WithInput()
        {
            @Override
            public void writeResult(PrintWriter out) throws Exception {
                try (OutputStream fileOut = context.getContentResolver().openOutputStream(f.getUri(), "rwt")) {
                    if (fileOut == null) {
                        Logger.logError(LOG_TAG, "Failed to open output stream for URI: " + f.getUri());
                        out.println("ERROR: Failed to open output stream for URI: " + f.getUri());
                        return;
                    }
                    FileUtils.copy(in, fileOut);
                } catch (RuntimeException e) {
                    out.println(providerError("Failed to write document", e));
                }
            }
        });
    }

}
