package com.termux.app.api.file;

import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.util.Patterns;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;

import com.termux.R;
import com.termux.shared.android.PackageUtils;
import com.termux.shared.data.DataUtils;
import com.termux.shared.data.IntentUtils;
import com.termux.shared.net.uri.UriUtils;
import com.termux.shared.interact.MessageDialogUtils;
import com.termux.shared.net.uri.UriScheme;
import com.termux.shared.termux.interact.TextInputDialogUtils;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.TermuxConstants.TERMUX_APP;
import com.termux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_SERVICE;
import com.termux.app.TermuxService;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.settings.properties.TermuxAppSharedProperties;
import com.termux.shared.termux.settings.properties.TermuxPropertyConstants;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

public class FileReceiverActivity extends AppCompatActivity {

    static final String TERMUX_RECEIVEDIR = TermuxConstants.TERMUX_FILES_DIR_PATH + "/home/downloads";
    static final String EDITOR_PROGRAM = TermuxConstants.TERMUX_HOME_DIR_PATH + "/bin/termux-file-editor";
    static final String URL_OPENER_PROGRAM = TermuxConstants.TERMUX_HOME_DIR_PATH + "/bin/termux-url-opener";

    /** What dismissing the name input dialog does. */
    enum NameDialogDismiss { FINISH_ACTIVITY, KEEP_ACTIVITY }

    /**
     * The name dialog's dismissal is switched to {@link NameDialogDismiss#KEEP_ACTIVITY} before
     * showing an error dialog, since showing it implicitly dismisses the name dialog and the
     * activity must stay open to show the error.
     */
    private NameDialogDismiss mNameDialogDismiss = NameDialogDismiss.FINISH_ACTIVITY;
    private InputStream mPendingInput;
    private AlertDialog mNameDialog;
    private boolean mIntentHandled;

    private static final String API_TAG = TermuxConstants.TERMUX_APP_NAME + "FileReceiver";

    private static final String LOG_TAG = "FileReceiverActivity";

    static boolean isSharedTextAnUrl(String sharedText) {
        if (sharedText == null || sharedText.isEmpty()) return false;

        return Patterns.WEB_URL.matcher(sharedText).matches()
            || Pattern.matches("magnet:\\?xt=urn:btih:.*?", sharedText);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (mIntentHandled) return;
        mIntentHandled = true;

        final Intent intent = getIntent();
        final String action = intent.getAction();
        final String type = intent.getType();
        final String scheme = intent.getScheme();

        if (Logger.getLogLevel() >= Logger.LOG_LEVEL_VERBOSE)
            Logger.logVerbose(LOG_TAG, "Intent Received:\n" + IntentUtils.getIntentString(intent));

        final String sharedTitle = IntentUtils.getStringExtraIfSet(intent, Intent.EXTRA_TITLE, null);

        if (Intent.ACTION_SEND.equals(action) && type != null) {
            final String sharedText = intent.getStringExtra(Intent.EXTRA_TEXT);
            final Uri sharedUri = intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class);

            if (sharedUri != null) {
                handleContentUri(sharedUri, sharedTitle);
            } else if (sharedText != null) {
                if (isSharedTextAnUrl(sharedText)) {
                    handleUrlAndFinish(sharedText);
                } else {
                    String subject = IntentUtils.getStringExtraIfSet(intent, Intent.EXTRA_SUBJECT, null);
                    if (subject == null) subject = sharedTitle;
                    if (subject != null) subject += ".txt";
                    promptNameAndSave(new ByteArrayInputStream(sharedText.getBytes(StandardCharsets.UTF_8)), subject);
                }
            } else {
                showErrorDialogAndQuit("Send action without content - nothing to save.");
            }
        } else {
            Uri dataUri = intent.getData();

            if (dataUri == null) {
                showErrorDialogAndQuit("Data uri not passed.");
                return;
            }

            if (UriScheme.SCHEME_CONTENT.equals(scheme)) {
                handleContentUri(dataUri, sharedTitle);
            } else if (UriScheme.SCHEME_FILE.equals(scheme)) {
                Logger.logVerbose(LOG_TAG, "uri: \"" + dataUri + "\", path: \"" + dataUri.getPath() + "\", fragment: \"" + dataUri.getFragment() + "\"");

                // Get full path including fragment (anything after last "#")
                String path = UriUtils.getUriFilePathWithFragment(dataUri);
                if (DataUtils.isNullOrEmpty(path)) {
                    showErrorDialogAndQuit("File path from data uri is null, empty or invalid.");
                    return;
                }

                File file = new File(path);
                try {
                    FileInputStream in = new FileInputStream(file);
                    promptNameAndSave(in, file.getName());
                } catch (FileNotFoundException e) {
                    showErrorDialogAndQuit("Cannot open file: " + e.getMessage() + ".");
                }
            } else {
                showErrorDialogAndQuit("Unable to receive any file or URL.");
            }
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        dismissNameDialog();
        closePendingInput(mPendingInput);
        setIntent(intent);
        mIntentHandled = false;
    }

    void showErrorDialogAndQuit(String message) {
        mNameDialogDismiss = NameDialogDismiss.KEEP_ACTIVITY;
        MessageDialogUtils.showMessage(this,
            API_TAG, message,
            null, (dialog, which) -> finish(),
            null, null,
            dialog -> finish());
    }

    void handleContentUri(@NonNull final Uri uri, String subjectFromIntent) {
        try {
            Logger.logVerbose(LOG_TAG, "uri: \"" + uri + "\", path: \"" + uri.getPath() + "\", fragment: \"" + uri.getFragment() + "\"");

            String attachmentFileName = null;

            String[] projection = new String[]{OpenableColumns.DISPLAY_NAME};
            try (Cursor c = getContentResolver().query(uri, projection, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    final int fileNameColumnId = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    if (fileNameColumnId >= 0) attachmentFileName = c.getString(fileNameColumnId);
                }
            }

            if (attachmentFileName == null) attachmentFileName = subjectFromIntent;
            if (attachmentFileName == null) attachmentFileName = UriUtils.getUriFileBasename(uri, true);

            InputStream in = getContentResolver().openInputStream(uri);
            promptNameAndSave(in, attachmentFileName);
        } catch (Exception e) {
            showErrorDialogAndQuit("Unable to handle shared content:\n\n" + e.getMessage());
            Logger.logStackTraceWithMessage(LOG_TAG, "handleContentUri(uri=" + uri + ") failed", e);
        }
    }

    void promptNameAndSave(final InputStream in, final String attachmentFileName) {
        dismissNameDialog();
        closePendingInput(mPendingInput);
        mPendingInput = in;
        mNameDialogDismiss = NameDialogDismiss.FINISH_ACTIVITY;
        try {
            mNameDialog = TextInputDialogUtils.textInputDialog(this, R.string.title_file_received, attachmentFileName,
                R.string.action_file_received_edit, text -> {
                    if (in != mPendingInput) return;
                    File outFile = saveStreamWithName(in, text);
                    if (outFile == null) return;

                    final File editorProgramFile = new File(EDITOR_PROGRAM);
                    if (!editorProgramFile.isFile()) {
                        showErrorDialogAndQuit("The following file does not exist:\n$HOME/bin/termux-file-editor\n\n"
                            + "Create this file as a script or a symlink - it will be called with the received file as only argument.");
                        return;
                    }

                    // Do this for the user if necessary:
                    //noinspection ResultOfMethodCallIgnored
                    editorProgramFile.setExecutable(true);

                    final Uri scriptUri = UriUtils.getFileUri(EDITOR_PROGRAM);

                    Intent executeIntent = new Intent(TERMUX_SERVICE.ACTION_SERVICE_EXECUTE, scriptUri);
                    executeIntent.setClass(FileReceiverActivity.this, TermuxService.class);
                    executeIntent.putExtra(TERMUX_SERVICE.EXTRA_ARGUMENTS, new String[]{outFile.getAbsolutePath()});
                    startService(executeIntent);
                    finish();
                },
                R.string.action_file_received_open_directory, text -> {
                    if (in != mPendingInput) return;
                    if (saveStreamWithName(in, text) == null) return;

                    Intent executeIntent = new Intent(TERMUX_SERVICE.ACTION_SERVICE_EXECUTE);
                    executeIntent.putExtra(TERMUX_SERVICE.EXTRA_WORKDIR, TERMUX_RECEIVEDIR);
                    executeIntent.setClass(FileReceiverActivity.this, TermuxService.class);
                    startService(executeIntent);
                    finish();
                },
                android.R.string.cancel, text -> { if (in == mPendingInput) finish(); }, dialog -> {
                    closePendingInput(in);
                    if (dialog != mNameDialog) return;
                    mNameDialog = null;
                    if (mNameDialogDismiss == NameDialogDismiss.FINISH_ACTIVITY) finish();
                });
        } catch (RuntimeException e) {
            closePendingInput(in);
            throw e;
        }
    }

    @Override
    protected void onDestroy() {
        dismissNameDialog();
        closePendingInput(mPendingInput);
        super.onDestroy();
    }

    private void dismissNameDialog() {
        AlertDialog dialog = mNameDialog;
        mNameDialog = null;
        if (dialog != null) dialog.dismiss();
    }

    private void closePendingInput(InputStream input) {
        if (input == null || input != mPendingInput) return;
        mPendingInput = null;
        try {
            input.close();
        } catch (IOException e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Error closing received input", e);
        }
    }

    File receiveDirectory() {
        return new File(TERMUX_RECEIVEDIR);
    }

    static boolean isSafeAttachmentFileName(String attachmentFileName) {
        if (DataUtils.isNullOrEmpty(attachmentFileName)) return false;
        if (".".equals(attachmentFileName) || "..".equals(attachmentFileName)) return false;
        for (int i = 0; i < attachmentFileName.length(); i++) {
            char c = attachmentFileName.charAt(i);
            if (c == '/' || c == '\\' || c == '\0') return false;
        }
        return true;
    }

    /** Consumes and closes the input, including when validation or saving fails. */
    public File saveStreamWithName(InputStream in, String attachmentFileName) {
        if (mPendingInput == in) mPendingInput = null;
        try (InputStream input = in) {
            File receiveDir = receiveDirectory();

            if (DataUtils.isNullOrEmpty(attachmentFileName)) {
                showErrorDialogAndQuit("File name cannot be null or empty");
                return null;
            }

            if (!isSafeAttachmentFileName(attachmentFileName)) {
                showErrorDialogAndQuit("Invalid file name: " + attachmentFileName);
                return null;
            }

            if (!receiveDir.isDirectory() && !receiveDir.mkdirs()) {
                showErrorDialogAndQuit("Cannot create directory: " + receiveDir.getAbsolutePath());
                return null;
            }

            final File outFile = new File(receiveDir, attachmentFileName);
            File canonicalReceiveDir = receiveDir.getCanonicalFile();
            File canonicalOutFile = outFile.getCanonicalFile();
            if (!canonicalReceiveDir.equals(canonicalOutFile.getParentFile())) {
                showErrorDialogAndQuit("Invalid file name: " + attachmentFileName);
                return null;
            }
            try (FileOutputStream f = new FileOutputStream(outFile)) {
                byte[] buffer = new byte[4096];
                int readBytes;
                while ((readBytes = input.read(buffer)) > 0) {
                    f.write(buffer, 0, readBytes);
                }
            }
            return outFile;
        } catch (IOException e) {
            showErrorDialogAndQuit("Error saving file:\n\n" + e);
            Logger.logStackTraceWithMessage(LOG_TAG, "Error saving file", e);
            return null;
        }
    }

    void handleUrlAndFinish(final String url) {
        final File urlOpenerProgramFile = new File(URL_OPENER_PROGRAM);
        if (!urlOpenerProgramFile.isFile()) {
            showErrorDialogAndQuit("The following file does not exist:\n$HOME/bin/termux-url-opener\n\n"
                + "Create this file as a script or a symlink - it will be called with the shared URL as the first argument.");
            return;
        }

        // Do this for the user if necessary:
        //noinspection ResultOfMethodCallIgnored
        urlOpenerProgramFile.setExecutable(true);

        final Uri urlOpenerProgramUri = UriUtils.getFileUri(URL_OPENER_PROGRAM);

        Intent executeIntent = new Intent(TERMUX_SERVICE.ACTION_SERVICE_EXECUTE, urlOpenerProgramUri);
        executeIntent.setClass(FileReceiverActivity.this, TermuxService.class);
        executeIntent.putExtra(TERMUX_SERVICE.EXTRA_ARGUMENTS, new String[]{url});
        startService(executeIntent);
        finish();
    }

    /**
     * Update {@link TERMUX_APP#FILE_SHARE_RECEIVER_ACTIVITY_CLASS_NAME} component state depending on
     * {@link TermuxPropertyConstants#KEY_DISABLE_FILE_SHARE_RECEIVER} value and
     * {@link TERMUX_APP#FILE_VIEW_RECEIVER_ACTIVITY_CLASS_NAME} component state depending on
     * {@link TermuxPropertyConstants#KEY_DISABLE_FILE_VIEW_RECEIVER} value.
     */
    public static void updateFileReceiverActivityComponentsState(@NonNull Context context) {
        new Thread() {
            @Override
            public void run() {
                TermuxAppSharedProperties properties = TermuxAppSharedProperties.getProperties();

                String errmsg;
                boolean state;

                state = !properties.isFileShareReceiverDisabled();
                Logger.logVerbose(LOG_TAG, "Setting " + TERMUX_APP.FILE_SHARE_RECEIVER_ACTIVITY_CLASS_NAME + " component state to " + state);
                errmsg = PackageUtils.setComponentState(context,TermuxConstants.TERMUX_PACKAGE_NAME,
                    TERMUX_APP.FILE_SHARE_RECEIVER_ACTIVITY_CLASS_NAME,
                    state, null, false, false);
                if (errmsg != null)
                    Logger.logError(LOG_TAG, errmsg);

                state = !properties.isFileViewReceiverDisabled();
                Logger.logVerbose(LOG_TAG, "Setting " + TERMUX_APP.FILE_VIEW_RECEIVER_ACTIVITY_CLASS_NAME + " component state to " + state);
                errmsg = PackageUtils.setComponentState(context,TermuxConstants.TERMUX_PACKAGE_NAME,
                    TERMUX_APP.FILE_VIEW_RECEIVER_ACTIVITY_CLASS_NAME,
                    state, null, false, false);
                if (errmsg != null)
                    Logger.logError(LOG_TAG, errmsg);

            }
        }.start();
    }

}
