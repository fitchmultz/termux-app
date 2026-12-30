package com.termux.api.apis;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

import androidx.activity.ComponentActivity;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.lifecycle.ViewModel;
import androidx.lifecycle.ViewModelProvider;

import com.termux.api.TermuxApiReceiver;
import com.termux.api.util.ResultReturner;
import com.termux.shared.data.IntentUtils;
import com.termux.shared.errors.Error;
import com.termux.shared.file.FileUtils;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.file.TermuxFileUtils;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

public class StorageGetAPI {

    private static final String FILE_EXTRA = TermuxConstants.TERMUX_API_PACKAGE_NAME + ".storage.file";

    private static final String LOG_TAG = "StorageGetAPI";

    public static void onReceive(TermuxApiReceiver apiReceiver, final Context context, final Intent intent) {
        Logger.logDebug(LOG_TAG, "onReceive");

        ResultReturner.returnData(apiReceiver, context, intent, out -> {
            final String fileExtra = intent.getStringExtra("file");
            if (fileExtra == null || fileExtra.isEmpty()) {
                out.println("ERROR: " + "File path not passed");

                return;
            }

            // Get canonical path of fileExtra
            String filePath = TermuxFileUtils.getCanonicalPath(fileExtra, null, true);
            String fileParentDirPath = FileUtils.getFileDirname(filePath);
            Logger.logVerbose(LOG_TAG, "filePath=\"" + filePath + "\", fileParentDirPath=\"" + fileParentDirPath + "\"");

            Error error = FileUtils.checkMissingFilePermissions("file parent directory", fileParentDirPath, "rw-", true);
            if (error != null) {
                out.println("ERROR: " + error.getErrorLogString());
                return;
            }

            Intent intent1 = new Intent(context, StorageActivity.class);
            intent1.putExtra(FILE_EXTRA, filePath);
            intent1.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent1);
        });
    }

    public static class StorageActivity extends ComponentActivity {

        private static final String STATE_OUTPUT_FILE = "output_file";
        private static final String STATE_COPYING = "copying";
        private static final Set<PosixFilePermission> DEFAULT_NEW_FILE_PERMISSIONS =
            PosixFilePermissions.fromString("rw-r--r--");
        private static final ExecutorService COPY_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, "StorageGetCopy");
            thread.setDaemon(true);
            return thread;
        });

        private ActivityResultLauncher<Intent> openDocumentLauncher;

        private static final class CopyState {
            boolean completed;
            WeakReference<StorageActivity> currentActivity;

            CopyState(StorageActivity activity) {
                this.currentActivity = new WeakReference<>(activity);
            }
        }

        public static final class CopyViewModel extends ViewModel {
            CopyState activeCopy;
        }

        private String outputFile;
        private CopyState activeCopy;
        private CopyViewModel copyViewModel;

        private static final String LOG_TAG = "StorageActivity";

        @Override
        protected void onCreate(@Nullable Bundle savedInstanceState) {
            Logger.logDebug(LOG_TAG, "onCreate");

            super.onCreate(savedInstanceState);
            openDocumentLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> handleDocumentResult(result.getResultCode(), result.getData()));
            copyViewModel = new ViewModelProvider(this).get(CopyViewModel.class);

            if (savedInstanceState != null) {
                outputFile = savedInstanceState.getString(STATE_OUTPUT_FILE);
            }
            if (outputFile == null) {
                Intent launchIntent = getIntent();
                outputFile = launchIntent != null ? launchIntent.getStringExtra(FILE_EXTRA) : null;
            }
            if (outputFile == null || outputFile.isEmpty()) {
                Logger.logError(LOG_TAG, "Missing output file extra");
                finish();
                return;
            }

            if (savedInstanceState == null) {
                // ACTION_OPEN_DOCUMENT is the intent to choose a file via the system's file browser.
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);

                // Filter to only show results that can be "opened", such as a
                // file (as opposed to a list of contacts or timezones)
                intent.addCategory(Intent.CATEGORY_OPENABLE);

                intent.setType("*/*");

                openDocumentLauncher.launch(intent);
            } else {
                CopyState retained = copyViewModel.activeCopy;
                if (retained != null) {
                    reattachInFlightCopy(retained);
                } else if (savedInstanceState.getBoolean(STATE_COPYING, false)) {
                    finish();
                }
            }
        }

        private void reattachInFlightCopy(CopyState state) {
            boolean alreadyCompleted;
            synchronized (state) {
                alreadyCompleted = state.completed;
                if (!alreadyCompleted) {
                    state.currentActivity = new WeakReference<>(this);
                    activeCopy = state;
                }
            }
            if (alreadyCompleted) {
                copyViewModel.activeCopy = null;
                finish();
            }
        }

        @Override
        protected void onSaveInstanceState(@NonNull Bundle outState) {
            super.onSaveInstanceState(outState);
            if (outputFile != null) {
                outState.putString(STATE_OUTPUT_FILE, outputFile);
            }
            if (activeCopy != null) {
                outState.putBoolean(STATE_COPYING, true);
            }
        }

        protected Executor getCopyExecutor() {
            return COPY_EXECUTOR;
        }

        void handleDocumentResult(int resultCode, @Nullable Intent resultData) {
            Logger.logVerbose(LOG_TAG, "handleDocumentResult: resultCode: " + resultCode + ", data: " + IntentUtils.getIntentString(resultData));

            if (resultCode == RESULT_OK && resultData != null) {
                final Uri data = resultData.getData();
                final String targetFile = outputFile;
                if (data != null && targetFile != null && !targetFile.isEmpty()) {
                    final Context appContext = getApplicationContext();
                    final CopyState copyState = new CopyState(this);
                    activeCopy = copyState;
                    copyViewModel.activeCopy = copyState;
                    final Handler mainHandler = new Handler(Looper.getMainLooper());
                    boolean scheduled = false;
                    try {
                        getCopyExecutor().execute(() -> {
                            try {
                                copyDocumentToFile(appContext, data, targetFile);
                            } finally {
                                final StorageActivity activityToFinish;
                                synchronized (copyState) {
                                    copyState.completed = true;
                                    activityToFinish = copyState.currentActivity != null
                                        ? copyState.currentActivity.get() : null;
                                    copyState.currentActivity = null;
                                }
                                mainHandler.post(() -> {
                                    if (activityToFinish != null
                                            && !activityToFinish.isFinishing()
                                            && !activityToFinish.isDestroyed()) {
                                        activityToFinish.activeCopy = null;
                                        activityToFinish.copyViewModel.activeCopy = null;
                                        activityToFinish.finish();
                                    }
                                });
                            }
                        });
                        scheduled = true;
                        return;
                    } catch (RejectedExecutionException e) {
                        Logger.logStackTraceWithMessage(LOG_TAG, "Failed to schedule copy of " + data + " to " + targetFile, e);
                    } finally {
                        if (!scheduled) {
                            activeCopy = null;
                            copyViewModel.activeCopy = null;
                        }
                    }
                }
            }
            finish();
        }

        private static void copyDocumentToFile(Context appContext, Uri data, String targetFilePath) {
            File targetFile = new File(targetFilePath);
            File parentDir = targetFile.getParentFile();
            if (parentDir == null) {
                Logger.logError(LOG_TAG, "Output file has no parent directory: " + targetFilePath);
                return;
            }

            Path tempPath = null;
            boolean moved = false;
            try (InputStream in = appContext.getContentResolver().openInputStream(data)) {
                if (in == null) {
                    Logger.logError(LOG_TAG, "Failed to open input stream for " + data);
                    return;
                }
                tempPath = Files.createTempFile(parentDir.toPath(), ".termux-storage-", ".tmp");
                try (OutputStream out = Files.newOutputStream(tempPath)) {
                    byte[] buffer = new byte[8192];
                    int read;
                    while ((read = in.read(buffer)) != -1) {
                        if (read > 0) {
                            out.write(buffer, 0, read);
                        }
                    }
                    out.flush();
                }
                Path targetPath = targetFile.toPath();
                applyTargetPermissions(tempPath, targetPath);
                try {
                    Files.move(tempPath, targetPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tempPath, targetPath, StandardCopyOption.REPLACE_EXISTING);
                }
                moved = true;
            } catch (IOException | RuntimeException e) {
                Logger.logStackTraceWithMessage(LOG_TAG, "Error copying " + data + " to " + targetFilePath, e);
            } finally {
                if (!moved && tempPath != null) {
                    try {
                        Files.deleteIfExists(tempPath);
                    } catch (IOException e) {
                        Logger.logStackTraceWithMessage(LOG_TAG, "Error deleting temp file " + tempPath, e);
                    }
                }
            }
        }

        private static void applyTargetPermissions(Path tempPath, Path targetPath) {
            try {
                if (Files.isRegularFile(targetPath, LinkOption.NOFOLLOW_LINKS)) {
                    Set<PosixFilePermission> existingPerms = Files.getPosixFilePermissions(targetPath, LinkOption.NOFOLLOW_LINKS);
                    Files.setPosixFilePermissions(tempPath, existingPerms);
                } else if (!Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)) {
                    Files.setPosixFilePermissions(tempPath, DEFAULT_NEW_FILE_PERMISSIONS);
                }
            } catch (UnsupportedOperationException | IOException e) {
                Logger.logVerbose(LOG_TAG, "Skipping POSIX permission sync for " + targetPath + ": " + e.getMessage());
            }
        }

    }

}
