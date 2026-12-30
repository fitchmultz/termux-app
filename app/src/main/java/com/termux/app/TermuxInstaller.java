package com.termux.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.net.Uri;
import android.os.Environment;

import androidx.annotation.MainThread;
import com.termux.BuildConfig;
import com.termux.R;
import com.termux.shared.file.FileUtils;
import com.termux.shared.file.FileUtilsErrno;
import com.termux.shared.termux.crash.TermuxCrashUtils;
import com.termux.shared.termux.file.TermuxFileUtils;
import com.termux.shared.interact.MessageDialogUtils;
import com.termux.shared.logger.Logger;
import com.termux.shared.markdown.MarkdownUtils;
import com.termux.shared.errors.Error;
import com.termux.shared.android.PackageUtils;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.TermuxUtils;
import com.termux.shared.termux.shell.command.environment.TermuxShellEnvironment;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;

import static com.termux.shared.termux.TermuxConstants.TERMUX_PREFIX_DIR;
import static com.termux.shared.termux.TermuxConstants.TERMUX_PREFIX_DIR_PATH;
import static com.termux.shared.termux.TermuxConstants.TERMUX_STAGING_PREFIX_DIR;
import static com.termux.shared.termux.TermuxConstants.TERMUX_STAGING_PREFIX_DIR_PATH;

/**
 * Existing prefixes skip bootstrap entirely. Fresh installs stream the APK asset or
 * verify a private copy of a local or user-selected recovery ZIP before touching staging.
 *
 * One application-owned job writes the prefix. Its activity observer owns only the dialog and
 * completion callback, and detaches on stop/destruction without interrupting extraction.
 */
final class TermuxInstaller {

    private static final String LOG_TAG = "TermuxInstaller";
    private static final String BOOTSTRAP = "bootstrap-aarch64.zip";
    private static final String RECOVERY = "termux-fold-bootstrap-aarch64.zip";
    private static final Executor sStorageExecutor = TermuxExecutors.newSingleDaemonExecutor("TermuxStorageSetup");
    private final Context mContext;
    private final Executor mBootstrapExecutor = TermuxExecutors.newSingleDaemonExecutor("TermuxBootstrap");
    private BootstrapJob mJob;
    // The recovery prompt can outlive the worker and must still detach when the activity stops.
    private Observer mObserver;
    private String mFailure;

    TermuxInstaller(Context context) {
        mContext = context.getApplicationContext();
    }

    /** Performs bootstrap setup if necessary. */
    @MainThread
    static void setupBootstrapIfNeeded(final Activity activity, final Runnable whenDone) {
        setupBootstrapIfNeeded(activity, whenDone, null);
    }

    @MainThread
    static void setupBootstrapIfNeeded(Activity activity, Runnable whenDone, Uri selected) {
        TermuxInstaller installer = ((TermuxApplication) activity.getApplication()).getBootstrapInstaller();
        if (selected != null && installer.mFailure != null) {
            installer.dismissObserver();
            installer.mFailure = null;
        }
        if (installer.mJob != null || installer.mFailure != null) {
            installer.attach(activity, whenDone);
            return;
        }

        String bootstrapErrorMessage;
        Error filesDirectoryAccessibleError;

        // This will also call Context.getFilesDir(), which should ensure that termux files directory
        // is created if it does not already exist
        filesDirectoryAccessibleError = TermuxFileUtils.isTermuxFilesDirectoryAccessible(activity, true, true);
        boolean isFilesDirectoryAccessible = filesDirectoryAccessibleError == null;

        // Termux can only be run as the primary user (device owner) since only that
        // account has the expected file system paths. Verify that:
        if (!PackageUtils.isCurrentUserThePrimaryUser(activity)) {
            bootstrapErrorMessage = activity.getString(R.string.bootstrap_error_not_primary_user_message,
                MarkdownUtils.getMarkdownCodeForString(TERMUX_PREFIX_DIR_PATH, false));
            Logger.logError(LOG_TAG, "isFilesDirectoryAccessible: " + isFilesDirectoryAccessible);
            Logger.logError(LOG_TAG, bootstrapErrorMessage);
            sendBootstrapCrashReportNotification(activity, bootstrapErrorMessage);
            MessageDialogUtils.exitAppWithErrorMessage(activity,
                activity.getString(R.string.bootstrap_error_title),
                bootstrapErrorMessage);
            return;
        }

        if (!isFilesDirectoryAccessible) {
            bootstrapErrorMessage = Error.getMinimalErrorString(filesDirectoryAccessibleError);
            String dataDirParent = new File(TermuxConstants.TERMUX_INTERNAL_PRIVATE_APP_DATA_DIR_PATH).getParent();
            String dataRoot = dataDirParent != null ? new File(dataDirParent).getParent() : null;
            String filesDirPath = activity.getFilesDir().getAbsolutePath();
            String primaryUserPrefix = dataRoot != null ? dataRoot + "/user/0/" : null;
            String normalizedFilesDir = primaryUserPrefix != null && filesDirPath.startsWith(primaryUserPrefix)
                ? dataDirParent + "/" + filesDirPath.substring(primaryUserPrefix.length())
                : filesDirPath;
            if (PackageUtils.isAppInstalledOnExternalStorage(activity) &&
                !TermuxConstants.TERMUX_FILES_DIR_PATH.equals(normalizedFilesDir)) {
                bootstrapErrorMessage += "\n\n" + activity.getString(R.string.bootstrap_error_installed_on_portable_sd,
                    MarkdownUtils.getMarkdownCodeForString(TERMUX_PREFIX_DIR_PATH, false));
            }

            Logger.logError(LOG_TAG, bootstrapErrorMessage);
            sendBootstrapCrashReportNotification(activity, bootstrapErrorMessage);
            MessageDialogUtils.showMessage(activity,
                activity.getString(R.string.bootstrap_error_title),
                bootstrapErrorMessage, null);
            return;
        }

        switch (readBootstrapState()) {
            case INSTALLED:
                whenDone.run();
                return;
            case EMPTY_PREFIX:
                Logger.logInfo(LOG_TAG, "The termux prefix directory \"" + TERMUX_PREFIX_DIR_PATH + "\" exists but is empty or only contains specific unimportant files.");
                break;
            case PATH_NOT_DIRECTORY:
                Logger.logInfo(LOG_TAG, "The termux prefix directory \"" + TERMUX_PREFIX_DIR_PATH + "\" does not exist but another file exists at its destination.");
                break;
            case MISSING:
                break;
        }

        BootstrapJob job = installer.new BootstrapJob();
        installer.mJob = job;
        installer.attach(activity, whenDone);
        installer.mBootstrapExecutor.execute(() -> job.run(selected));
    }

    /** Detaches only this activity; filesystem work belongs to the application. */
    @MainThread
    static void detachBootstrapObserver(Activity activity) {
        TermuxInstaller installer = ((TermuxApplication) activity.getApplication()).getBootstrapInstaller();
        if (installer.mObserver != null && installer.mObserver.activity == activity) installer.dismissObserver();
    }

    private static final class Observer {
        final Activity activity;
        final Runnable whenDone;
        android.app.Dialog dialog;

        Observer(Activity activity, Runnable whenDone) {
            this.activity = activity;
            this.whenDone = whenDone;
        }

        void dismiss() {
            if (dialog != null) {
                dialog.dismiss();
                dialog = null;
            }
        }
    }

    private InputStream openBootstrap(Uri selected) throws IOException, NoSuchAlgorithmException {
        InputStream source;
        if (selected != null) {
            source = mContext.getContentResolver().openInputStream(selected);
        } else {
            try {
                return mContext.getAssets().open(BOOTSTRAP);
            } catch (FileNotFoundException missing) {
                // Thin APK: prefer app-specific storage, which needs no storage permission.
            }
            File external = mContext.getExternalFilesDir(null);
            File file = external == null ? null : new File(external, BOOTSTRAP);
            if (file == null || !file.isFile() || !file.canRead())
                file = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), RECOVERY);
            if (!file.isFile() || !file.canRead()) return null;
            source = new FileInputStream(file);
        }
        if (source == null) throw new IOException("Unable to open the selected ZIP.");
        try (source) {
            return BootstrapArchive.verifiedRecovery(source, mContext.getCacheDir(), BuildConfig.FOLD_BOOTSTRAP_SHA256);
        }
    }

    void attach(Activity activity, Runnable whenDone) {
        dismissObserver();
        mObserver = new Observer(activity, whenDone);
        if (mFailure == null) {
            mObserver.dialog = new AlertDialog.Builder(activity)
                .setView(R.layout.dialog_bootstrap_installing)
                .setCancelable(false)
                .show();
        } else {
            showFailure(mObserver);
        }
    }

    private void dismissObserver() {
        if (mObserver == null) return;
        Observer previous = mObserver;
        mObserver = null;
        previous.dismiss();
    }

    private void showFailure(Observer current) {
        current.dialog = new AlertDialog.Builder(current.activity)
            .setTitle(R.string.bootstrap_error_title).setMessage(mFailure)
            .setCancelable(false)
            .setPositiveButton(R.string.bootstrap_select, (dialog, which) -> {
                if (mObserver == current && current.activity instanceof TermuxActivity termux)
                    termux.selectBootstrap();
            })
            .setNegativeButton(R.string.bootstrap_error_abort, (dialog, which) -> {
                if (mObserver != current) return;
                dismissObserver();
                mFailure = null;
                current.activity.finish();
            })
            .setNeutralButton(R.string.bootstrap_error_try_again, (dialog, which) -> {
                if (mObserver != current) return;
                dismissObserver();
                mFailure = null;
                setupBootstrapIfNeeded(current.activity, current.whenDone);
            }).show();
    }

    final class BootstrapJob {
        private final android.os.Handler handler = new android.os.Handler(android.os.Looper.getMainLooper());

        private void fail(String message) {
            Logger.logErrorExtended(LOG_TAG, "Bootstrap Error:\n" + message);
            sendBootstrapCrashReportNotification(mContext, message);
            prompt(mContext.getString(R.string.bootstrap_error_body));
        }

        private void prompt(String message) {
            handler.post(() -> {
                if (mJob != this) return;
                mJob = null;
                mFailure = message;
                if (mObserver != null) {
                    mObserver.dismiss();
                    showFailure(mObserver);
                }
            });
        }

        void run(Uri selected) {
            try {
                if (install(selected)) handler.post(this::complete);
            } catch (Throwable failure) {
                prompt(mContext.getString(R.string.bootstrap_error_body));
                Logger.logStackTraceWithMessage(LOG_TAG, "Bootstrap failed", failure);
            }
        }

        private boolean install(Uri selected) {
            InputStream archive;
            try {
                archive = openBootstrap(selected);
            } catch (IOException | SecurityException | IllegalArgumentException e) {
                prompt(e.getMessage() + "\n\n" + mContext.getString(R.string.bootstrap_recovery, RECOVERY));
                return false;
            } catch (Exception e) {
                fail(e.toString());
                return false;
            }
            if (archive == null) {
                prompt(mContext.getString(R.string.bootstrap_recovery, RECOVERY));
                return false;
            }

            try (archive) {
                if (isBootstrapInstalled()) return true;
                Error error = FileUtils.deleteFile("termux prefix staging directory", TERMUX_STAGING_PREFIX_DIR_PATH, true);
                if (error != null) { fail(Error.getErrorMarkdownString(error)); return false; }
                error = TermuxFileUtils.isTermuxPrefixStagingDirectoryAccessible(true, true);
                if (error != null) { fail(Error.getErrorMarkdownString(error)); return false; }
                BootstrapArchive.install(archive, TERMUX_STAGING_PREFIX_DIR, TERMUX_PREFIX_DIR, () -> {
                    Error deleteError = FileUtils.deleteFile("termux prefix directory", TERMUX_PREFIX_DIR_PATH, true);
                    if (deleteError != null) throw new PrefixDeleteException(deleteError);
                });

                Logger.logInfo(LOG_TAG, "Bootstrap packages installed successfully.");
                TermuxShellEnvironment.writeEnvironmentToFile(mContext);
                return true;
            } catch (PrefixDeleteException e) {
                fail(Error.getErrorMarkdownString(e.error));
                return false;
            } catch (Exception e) {
                fail(Logger.getStackTracesMarkdownString(null, Logger.getStackTracesStringArray(e)));
                return false;
            }
        }

        private void complete() {
            if (mJob != this) return;
            mJob = null;
            Observer current = mObserver;
            dismissObserver();
            if (current != null) current.whenDone.run();
        }
    }

    private static final class PrefixDeleteException extends IOException {
        private static final long serialVersionUID = 1L;
        final Error error;

        PrefixDeleteException(Error error) {
            super(error.getMessage());
            this.error = error;
        }
    }

    /** What the prefix directory on disk says about the last install. */
    enum BootstrapState {
        /** A usable prefix is installed. */
        INSTALLED,
        /** The prefix directory exists but holds nothing useful, so it must be installed again. */
        EMPTY_PREFIX,
        /** Nothing exists at the prefix path. */
        MISSING,
        /** A regular file occupies the prefix path, so installing must replace it. */
        PATH_NOT_DIRECTORY
    }

    static boolean isBootstrapInstalled() {
        return readBootstrapState() == BootstrapState.INSTALLED;
    }

    static boolean isBootstrapInstalled(String prefixPath) {
        return readBootstrapState(prefixPath) == BootstrapState.INSTALLED;
    }

    private static BootstrapState readBootstrapState() {
        return readBootstrapState(TERMUX_PREFIX_DIR_PATH);
    }

    static BootstrapState readBootstrapState(String prefixPath) {
        // A prefix directory that is a symlink to a valid non-empty directory counts as installed.
        if (FileUtils.directoryFileExists(prefixPath, true))
            return isPrefixDirectoryEmpty(prefixPath) ? BootstrapState.EMPTY_PREFIX : BootstrapState.INSTALLED;
        return Files.exists(Paths.get(prefixPath), LinkOption.NOFOLLOW_LINKS)
            ? BootstrapState.PATH_NOT_DIRECTORY : BootstrapState.MISSING;
    }

    private static boolean isPrefixDirectoryEmpty(String prefixPath) {
        boolean isSymlink = Files.isSymbolicLink(Paths.get(prefixPath));
        if (!isSymlink && TERMUX_PREFIX_DIR_PATH.equals(prefixPath))
            return TermuxFileUtils.isTermuxPrefixDirectoryEmpty();

        String resolvedPath = prefixPath;
        if (isSymlink) {
            try {
                resolvedPath = new File(prefixPath).getCanonicalPath();
            } catch (IOException e) {
                Logger.logStackTraceWithMessage(LOG_TAG, "Failed to resolve symlinked prefix directory", e);
                return false;
            }
        }

        List<String> ignored = new ArrayList<>();
        String basePrefix = TERMUX_PREFIX_DIR_PATH + "/";
        for (String ignoredPath : TermuxConstants.TERMUX_PREFIX_DIR_IGNORED_SUB_FILES_PATHS_TO_CONSIDER_AS_EMPTY) {
            if (ignoredPath.startsWith(basePrefix)) {
                ignored.add(resolvedPath + "/" + ignoredPath.substring(basePrefix.length()));
            }
        }
        Error error = FileUtils.validateDirectoryFileEmptyOrOnlyContainsSpecificFiles(
            "termux prefix", resolvedPath, ignored, true);
        if (error == null) return true;
        if (!FileUtilsErrno.ERRNO_NON_EMPTY_DIRECTORY_FILE.equalsErrorTypeAndCode(error))
            Logger.logErrorExtended(LOG_TAG, "Failed to check if termux prefix directory is empty:\n" + error.getErrorLogString());
        return false;
    }

    private static void sendBootstrapCrashReportNotification(Context context, String message) {
        final String title = TermuxConstants.TERMUX_APP_NAME + " Bootstrap Error";

        // Add info of all install Termux plugin apps as well since their target sdk or installation
        // on external/portable sd card can affect Termux app files directory access or exec.
        TermuxCrashUtils.sendCrashReportNotification(context, LOG_TAG,
            title, null, "## " + title + "\n\n" + message + "\n\n" +
                TermuxUtils.getTermuxDebugMarkdownString(context),
            true, false, TermuxUtils.AppInfoMode.TERMUX_AND_PLUGIN_PACKAGES, true);
    }

    @FunctionalInterface
    interface PathMover {
        void move(Path source, Path target) throws IOException;
    }

    private static final PathMover ATOMIC_PATH_MOVER =
        (source, target) -> Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);

    static void setupStorageSymlinks(final Context context) {
        setupStorageSymlinks(context, TermuxConstants.TERMUX_STORAGE_HOME_DIR, sStorageExecutor);
    }

    static void setupStorageSymlinks(final Context context, final File storageDir, final Executor executor) {
        setupStorageSymlinks(context, storageDir, executor, ATOMIC_PATH_MOVER);
    }

    static void setupStorageSymlinks(final Context context, final File storageDir, final Executor executor, final PathMover mover) {
        final String LOG_TAG = "termux-storage";
        final Context resolvedContext = context.getApplicationContext();
        final Context appContext = resolvedContext != null ? resolvedContext : context;

        Logger.logInfo(LOG_TAG, "Setting up storage symlinks.");

        executor.execute(() -> runSetupStorageSymlinks(appContext, storageDir, mover));
    }

    private static void runSetupStorageSymlinks(final Context appContext, final File storageDir, final PathMover mover) {
        final String LOG_TAG = "termux-storage";
        final String title = TermuxConstants.TERMUX_APP_NAME + " Setup Storage Error";
        Path stagingPath = null;
        Path backupPath = null;
        boolean movedStaging = false;

        try {
            Path storagePath = storageDir.toPath();
            if (Files.exists(storagePath, LinkOption.NOFOLLOW_LINKS)
                && !Files.isDirectory(storagePath, LinkOption.NOFOLLOW_LINKS)) {
                Error error = FileUtilsErrno.ERRNO_NON_DIRECTORY_FILE_FOUND
                    .getError("~/storage directory", storageDir.getAbsolutePath())
                    .setLabel("~/storage directory");
                Logger.logErrorAndShowToast(appContext, LOG_TAG, error.getMessage());
                Logger.logErrorExtended(LOG_TAG, "Setup Storage Error\n" + error.toString());
                TermuxCrashUtils.sendCrashReportNotification(appContext, LOG_TAG, title, null,
                    "## " + title + "\n\n" + Error.getErrorMarkdownString(error),
                    true, false, TermuxUtils.AppInfoMode.TERMUX_PACKAGE, true);
                return;
            }

            File parentDir = storageDir.getParentFile();
            if (parentDir == null) {
                throw new IOException("Storage directory has no parent: " + storageDir);
            }
            if (!parentDir.isDirectory() && !parentDir.mkdirs()) {
                throw new IOException("Cannot create parent directory: " + parentDir);
            }

            stagingPath = Files.createTempDirectory(parentDir.toPath(), ".storage-tmp-");
            File stagingDir = stagingPath.toFile();

            Logger.logInfo(LOG_TAG, "Setting up storage symlinks at ~/storage/shared, ~/storage/downloads, ~/storage/dcim, ~/storage/pictures, ~/storage/music and ~/storage/movies for directories in \"" + Environment.getExternalStorageDirectory().getAbsolutePath() + "\".");

            // Get primary storage root "/storage/emulated/0" symlink
            createStorageSymlink(stagingDir, "shared", Environment.getExternalStorageDirectory());
            createStorageSymlink(stagingDir, "documents", Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS));
            createStorageSymlink(stagingDir, "downloads", Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS));
            createStorageSymlink(stagingDir, "dcim", Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM));
            createStorageSymlink(stagingDir, "pictures", Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES));
            createStorageSymlink(stagingDir, "music", Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC));
            createStorageSymlink(stagingDir, "movies", Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES));
            createStorageSymlink(stagingDir, "podcasts", Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PODCASTS));
            createStorageSymlink(stagingDir, "audiobooks", Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_AUDIOBOOKS));

            // Create "Android/data/com.termux" symlinks
            File[] dirs = appContext.getExternalFilesDirs(null);
            if (dirs != null && dirs.length > 0) {
                for (int i = 0; i < dirs.length; i++) {
                    File dir = dirs[i];
                    if (dir == null) continue;
                    String symlinkName = "external-" + i;
                    Logger.logInfo(LOG_TAG, "Setting up storage symlinks at ~/storage/" + symlinkName + " for \"" + dir.getAbsolutePath() + "\".");
                    createStorageSymlink(stagingDir, symlinkName, dir);
                }
            }

            // Create "Android/media/com.termux" symlinks
            // MediaStore URIs cannot replace the per-volume paths exposed to shell processes.
            @SuppressWarnings("deprecation")
            File[] mediaDirs = appContext.getExternalMediaDirs();
            if (mediaDirs != null && mediaDirs.length > 0) {
                for (int i = 0; i < mediaDirs.length; i++) {
                    File dir = mediaDirs[i];
                    if (dir == null) continue;
                    String symlinkName = "media-" + i;
                    Logger.logInfo(LOG_TAG, "Setting up storage symlinks at ~/storage/" + symlinkName + " for \"" + dir.getAbsolutePath() + "\".");
                    createStorageSymlink(stagingDir, symlinkName, dir);
                }
            }

            if (Files.exists(storagePath, LinkOption.NOFOLLOW_LINKS)) {
                backupPath = parentDir.toPath().resolve(".storage-old-" + stagingPath.getFileName());
                mover.move(storagePath, backupPath);
                try {
                    mover.move(stagingPath, storagePath);
                    movedStaging = true;
                } catch (IOException moveError) {
                    try {
                        mover.move(backupPath, storagePath);
                        backupPath = null;
                    } catch (IOException rollbackError) {
                        moveError.addSuppressed(rollbackError);
                    }
                    throw moveError;
                }
            } else {
                mover.move(stagingPath, storagePath);
                movedStaging = true;
            }

            Logger.logInfo(LOG_TAG, "Storage symlinks created successfully.");
        } catch (Exception e) {
            Logger.logErrorAndShowToast(appContext, LOG_TAG, e.getMessage());
            Logger.logStackTraceWithMessage(LOG_TAG, "Setup Storage Error: Error setting up link", e);
            TermuxCrashUtils.sendCrashReportNotification(appContext, LOG_TAG, title, null,
                "## " + title + "\n\n" + Logger.getStackTracesMarkdownString(null, Logger.getStackTracesStringArray(e)),
                true, false, TermuxUtils.AppInfoMode.TERMUX_PACKAGE, true);
        } finally {
            if (!movedStaging && stagingPath != null) {
                BootstrapArchive.deleteQuietly(stagingPath);
            }
            if (movedStaging && backupPath != null) {
                BootstrapArchive.deleteQuietly(backupPath);
            }
        }
    }

    private static void createStorageSymlink(File stagingDir, String name, File target) throws IOException {
        if (target == null) {
            throw new IOException("Storage target directory is null for " + name);
        }
        Files.createSymbolicLink(new File(stagingDir, name).toPath(), target.toPath());
    }

}
