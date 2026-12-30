package com.termux.app.api.file;

import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.util.Patterns;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;

import com.termux.R;
import com.termux.app.TermuxExecutors;
import com.termux.shared.android.PackageUtils;
import com.termux.shared.data.DataUtils;
import com.termux.shared.data.IntentUtils;
import com.termux.shared.net.uri.UriUtils;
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
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Callable;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.WRITE;

public class FileReceiverActivity extends AppCompatActivity {

    static final String TERMUX_RECEIVEDIR = TermuxConstants.TERMUX_FILES_DIR_PATH + "/home/downloads";
    static final String EDITOR_PROGRAM = TermuxConstants.TERMUX_HOME_DIR_PATH + "/bin/termux-file-editor";
    static final String URL_OPENER_PROGRAM = TermuxConstants.TERMUX_HOME_DIR_PATH + "/bin/termux-url-opener";

    private static final Executor RECEIVE_EXECUTOR = TermuxExecutors.newSingleDaemonExecutor("TermuxFileReceive");
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private InputStream mPendingInput;
    private AlertDialog mNameDialog;
    private AlertDialog mErrorDialog;
    private boolean mIntentHandled;
    private volatile long mRequestGeneration;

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
            Uri sharedUri = intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class);
            if (sharedUri == null && intent.getClipData() != null && intent.getClipData().getItemCount() > 0)
                sharedUri = intent.getClipData().getItemAt(0).getUri();

            if (sharedUri != null) {
                handleContentUri(sharedUri, sharedTitle);
            } else if (sharedText != null) {
                if (isSharedTextAnUrl(sharedText)) {
                    handleUrlAndFinish(sharedText);
                } else {
                    String subject = sanitizeTextName(IntentUtils.getStringExtraIfSet(intent, Intent.EXTRA_SUBJECT, null));
                    if (subject == null) subject = sanitizeTextName(sharedTitle);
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

                openReceivedFile(() -> {
                    Path file = new File(path).toPath().toRealPath();
                    if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) throw new IOException("Not a regular file.");
                    Path privateData = getDataDir().getCanonicalFile().toPath();
                    Path deviceData = createDeviceProtectedStorageContext().getDataDir().getCanonicalFile().toPath();
                    if ((file.startsWith(privateData) || file.startsWith(deviceData)) &&
                        !file.startsWith(TermuxConstants.TERMUX_HOME_DIR.getCanonicalFile().toPath()))
                        throw new IOException("Cannot receive a private Termux file outside $HOME.");
                    return new IncomingFile(Files.newInputStream(file, NOFOLLOW_LINKS), new File(path).getName());
                }, "Cannot open file: ");
            } else {
                showErrorDialogAndQuit("Unable to receive any file or URL.");
            }
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        mRequestGeneration++;
        dismissNameDialog();
        dismissErrorDialog();
        setIntent(intent);
        mIntentHandled = false;
    }

    void showErrorDialogAndQuit(String message) {
        dismissNameDialog();
        dismissErrorDialog();
        mErrorDialog = new AlertDialog.Builder(this, com.termux.shared.R.style.Theme_MessageDialog_DayNight)
            .setTitle(API_TAG)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .setOnDismissListener(dialog -> {
                if (dialog != mErrorDialog) return;
                mErrorDialog = null;
                finish();
            }).show();
    }

    void handleContentUri(@NonNull final Uri uri, String subjectFromIntent) {
        openReceivedFile(() -> {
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
            if (in == null) throw new IOException("The provider did not return a file stream.");
            return new IncomingFile(in, attachmentFileName);
        }, "Unable to handle shared content:\n\n");
    }

    private record IncomingFile(InputStream stream, String name) {}

    private void openReceivedFile(Callable<IncomingFile> open, String errorPrefix) {
        final long request = mRequestGeneration;
        receiveExecutor().execute(() -> {
            if (request != mRequestGeneration) return;
            try {
                IncomingFile file = open.call();
                mMain.post(() -> {
                    if (isCurrent(request)) promptNameAndSave(file.stream(), file.name());
                    else releaseInput(file.stream());
                });
            } catch (Exception e) {
                postError(request, errorPrefix, e);
            }
        });
    }

    void promptNameAndSave(final InputStream in, final String attachmentFileName) {
        dismissNameDialog();
        dismissErrorDialog();
        if (in == null) {
            showErrorDialogAndQuit("Unable to receive file: no input stream.");
            return;
        }
        mPendingInput = in;
        try {
            mNameDialog = TextInputDialogUtils.textInputDialog(this, R.string.title_file_received, attachmentFileName,
                R.string.action_file_received_edit, text -> saveReceivedFile(in, text, true),
                R.string.action_file_received_open_directory, text -> saveReceivedFile(in, text, false),
                android.R.string.cancel, null, dialog -> {
                    if (dialog != mNameDialog) return;
                    mNameDialog = null;
                    if (mPendingInput == in) {
                        mPendingInput = null;
                        releaseInput(in);
                        finish();
                    }
                });
        } catch (RuntimeException e) {
            dismissNameDialog();
            throw e;
        }
    }

    private void saveReceivedFile(InputStream in, String name, boolean edit) {
        if (in != mPendingInput) return;
        mPendingInput = null; // The worker owns the input from here, even if the dialog is dismissed.
        final long request = mRequestGeneration;
        receiveExecutor().execute(() -> {
            if (request != mRequestGeneration) {
                closeInput(in);
                return;
            }
            final File outFile;
            try {
                outFile = saveStreamWithName(in, name, () -> request != mRequestGeneration);
            } catch (InterruptedIOException e) {
                if (request == mRequestGeneration) postError(request, "Error saving file:\n\n", e);
                return;
            } catch (IOException | RuntimeException e) {
                postError(request, "Error saving file:\n\n", e);
                return;
            }
            if (edit) {
                launchScript(request, EDITOR_PROGRAM, outFile.getAbsolutePath(), "the received file as its only argument.");
            } else {
                postService(request, new Intent(TERMUX_SERVICE.ACTION_SERVICE_EXECUTE)
                    .putExtra(TERMUX_SERVICE.EXTRA_WORKDIR, outFile.getParent()));
            }
        });
    }

    @Override
    protected void onDestroy() {
        mRequestGeneration++;
        dismissNameDialog();
        dismissErrorDialog();
        super.onDestroy();
    }

    private void dismissNameDialog() {
        AlertDialog dialog = mNameDialog;
        mNameDialog = null;
        InputStream input = mPendingInput;
        mPendingInput = null;
        if (dialog != null) dialog.dismiss();
        releaseInput(input);
    }

    private void dismissErrorDialog() {
        AlertDialog dialog = mErrorDialog;
        mErrorDialog = null;
        if (dialog != null) dialog.dismiss();
    }

    private void releaseInput(InputStream input) {
        if (input != null) receiveExecutor().execute(() -> closeInput(input));
    }

    private static void closeInput(InputStream input) {
        try {
            input.close();
        } catch (IOException e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Error closing received input", e);
        }
    }

    File receiveDirectory() {
        return new File(TERMUX_RECEIVEDIR);
    }

    Executor receiveExecutor() {
        return RECEIVE_EXECUTOR;
    }

    private boolean isCurrent(long request) {
        return request == mRequestGeneration && !isFinishing() && !isDestroyed();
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

    private static String sanitizeTextName(String name) {
        if (name == null) return null;
        String safe = name.replace('/', '_').replace('\\', '_').replaceAll("\\p{Cntrl}", "_").strip();
        return isSafeAttachmentFileName(safe) ? safe : null;
    }

    /** Consumes and closes the input, including when validation or saving fails. */
    File saveStreamWithName(InputStream in, String attachmentFileName, BooleanSupplier cancelled) throws IOException {
        Path staging = null;
        try {
            final Path destination;
            try (InputStream input = in) {
                if (input == null) throw new IOException("Unable to receive file: no input stream.");
                if (!isSafeAttachmentFileName(attachmentFileName)) {
                    throw new IOException(DataUtils.isNullOrEmpty(attachmentFileName) ? "File name cannot be null or empty"
                        : "Invalid file name: " + attachmentFileName);
                }
                File receiveDir = receiveDirectory();
                if (!receiveDir.isDirectory()) Files.createDirectories(receiveDir.toPath());
                Path dir = receiveDir.toPath().toRealPath();
                destination = dir.resolve(attachmentFileName);
                staging = Files.createTempFile(dir, ".termux-receive-", ".partial");
                try (var output = Files.newOutputStream(staging, WRITE, NOFOLLOW_LINKS)) {
                    byte[] buffer = new byte[8192];
                    while (!cancelled.getAsBoolean()) {
                        int count = input.read(buffer);
                        if (count == -1) break;
                        if (cancelled.getAsBoolean()) throw new InterruptedIOException("File receive was superseded.");
                        output.write(buffer, 0, count);
                    }
                }
            }
            // Publish the new entry without opening (or following) the previous destination.
            if (cancelled.getAsBoolean()) throw new InterruptedIOException("File receive was superseded.");
            try {
                Files.move(staging, destination, ATOMIC_MOVE, REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(staging, destination, REPLACE_EXISTING);
            }
            staging = null;
            return destination.toFile();
        } finally {
            if (staging != null) {
                try {
                    Files.deleteIfExists(staging);
                } catch (IOException e) {
                    Logger.logStackTraceWithMessage(LOG_TAG, "Error removing incomplete received file", e);
                }
            }
        }
    }

    void handleUrlAndFinish(final String url) {
        final long request = mRequestGeneration;
        receiveExecutor().execute(() -> launchScript(request, URL_OPENER_PROGRAM, url, "the shared URL as its first argument."));
    }

    private void launchScript(long request, String programPath, String argument, String usage) {
        if (request != mRequestGeneration) return;
        try {
            final File program = new File(programPath);
            if (!program.isFile()) {
                throw new IOException("The following file does not exist:\n$HOME/bin/" + program.getName() + "\n\n"
                    + "Create this file as a script or a symlink. It will be called with " + usage);
            }

            // Do this for the user if necessary:
            //noinspection ResultOfMethodCallIgnored
            program.setExecutable(true);
            postService(request, new Intent(TERMUX_SERVICE.ACTION_SERVICE_EXECUTE, UriUtils.getFileUri(programPath))
                .putExtra(TERMUX_SERVICE.EXTRA_ARGUMENTS, new String[]{argument}));
        } catch (IOException | RuntimeException e) {
            postError(request, "", e);
        }
    }

    private void postService(long request, Intent intent) {
        mMain.post(() -> {
            if (!isCurrent(request)) return;
            intent.setClass(this, TermuxService.class);
            startService(intent);
            finish();
        });
    }

    private void postError(long request, String prefix, Exception error) {
        Logger.logStackTraceWithMessage(LOG_TAG, "Error receiving file", error);
        mMain.post(() -> {
            if (isCurrent(request)) showErrorDialogAndQuit(prefix + error.getMessage());
        });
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
