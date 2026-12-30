package com.termux.shared.crash;

import android.content.Context;

import androidx.annotation.NonNull;

import com.termux.shared.file.FileUtils;
import com.termux.shared.logger.Logger;
import com.termux.shared.markdown.MarkdownUtils;
import com.termux.shared.errors.Error;
import com.termux.shared.android.AndroidUtils;

import java.nio.charset.Charset;
import java.util.function.Function;

/**
 * Catches uncaught exceptions and logs them.
 */
public class CrashHandler implements Thread.UncaughtExceptionHandler {

    private final Context mContext;
    private final CrashHandlerClient mCrashHandlerClient;
    private final Thread.UncaughtExceptionHandler mDefaultUEH;
    private final boolean mIsDefaultHandler;
    private final Function<Context, String> mDeviceInfoProvider;

    private static final String LOG_TAG = "CrashUtils";
    private static final ThreadLocal<Boolean> HANDLING_CRASH = new ThreadLocal<>();

    private CrashHandler(@NonNull final Context context, @NonNull final CrashHandlerClient crashHandlerClient,
                         boolean isDefaultHandler) {
        this(context, crashHandlerClient, isDefaultHandler, AndroidUtils::getDeviceInfoMarkdownString);
    }

    CrashHandler(@NonNull final Context context, @NonNull final CrashHandlerClient crashHandlerClient,
                 boolean isDefaultHandler, @NonNull final Function<Context, String> deviceInfoProvider) {
        mContext = context;
        mCrashHandlerClient = crashHandlerClient;
        mDefaultUEH = Thread.getDefaultUncaughtExceptionHandler();
        mIsDefaultHandler = isDefaultHandler;
        mDeviceInfoProvider = deviceInfoProvider;
    }

    @Override
    public void uncaughtException(@NonNull Thread thread, @NonNull Throwable throwable) {
        handleCrash(thread, throwable, true);
    }

    /**
     * Set default uncaught crash handler for the app to {@link CrashHandler}.
     */
    public static void setDefaultCrashHandler(@NonNull final Context context, @NonNull final CrashHandlerClient crashHandlerClient) {
        if (!(Thread.getDefaultUncaughtExceptionHandler() instanceof CrashHandler)) {
            Thread.setDefaultUncaughtExceptionHandler(new CrashHandler(context, crashHandlerClient, true));
        }
    }

    /**
     * Set uncaught crash handler of current non-main thread to {@link CrashHandler}.
     */
    public static void setCrashHandler(@NonNull final Context context, @NonNull final CrashHandlerClient crashHandlerClient) {
        Thread.currentThread().setUncaughtExceptionHandler(new CrashHandler(context, crashHandlerClient, false));
    }

    /**
     * Get {@link CrashHandler} instance that can be set as uncaught crash handler of a non-main thread.
     */
    public static CrashHandler getCrashHandler(@NonNull final Context context, @NonNull final CrashHandlerClient crashHandlerClient) {
        return new CrashHandler(context, crashHandlerClient, false);
    }

    /**
     * Log a crash in the crash log file at path returned by {@link CrashHandlerClient#getCrashLogFilePath(Context)}.
     *
     * @param context The {@link Context} for operations.
     * @param crashHandlerClient The {@link CrashHandlerClient} implementation.
     * @param thread The {@link Thread} in which the crash happened.
     * @param throwable The {@link Throwable} thrown for the crash.
     */
    public static void logCrash(@NonNull Context context,
                                @NonNull CrashHandlerClient crashHandlerClient,
                                @NonNull Thread thread,  @NonNull Throwable throwable) {
        new CrashHandler(context, crashHandlerClient, false).logCrash(thread, throwable);
    }

    public void logCrash(@NonNull Thread thread, @NonNull Throwable throwable) {
        handleCrash(thread, throwable, false);
    }

    private void handleCrash(Thread thread, Throwable throwable, boolean uncaught) {
        if (Boolean.TRUE.equals(HANDLING_CRASH.get())) return;
        try {
            HANDLING_CRASH.set(true);
            if (!mCrashHandlerClient.onPreLogCrash(mContext, thread, throwable)) {
                logCrashToFile(mContext, mCrashHandlerClient, thread, throwable);
                mCrashHandlerClient.onPostLogCrash(mContext, thread, throwable);
            }
        } catch (Throwable ignored) {
            // Crash reporting must not prevent the original exception from reaching the default handler.
        } finally {
            try {
                if (uncaught && mIsDefaultHandler && mDefaultUEH != null)
                    mDefaultUEH.uncaughtException(thread, throwable);
            } finally {
                HANDLING_CRASH.remove();
            }
        }
    }

    public void logCrashToFile(@NonNull Context context,
                               @NonNull CrashHandlerClient crashHandlerClient,
                               @NonNull Thread thread, @NonNull Throwable throwable) {
        StringBuilder reportString = new StringBuilder();

        reportString.append("## Crash Details\n");
        reportString.append("\n").append(MarkdownUtils.getSingleLineMarkdownStringEntry("Crash Thread", thread.toString(), "-"));
        reportString.append("\n").append(MarkdownUtils.getSingleLineMarkdownStringEntry("Crash Timestamp", AndroidUtils.getCurrentMilliSecondUTCTimeStamp(), "-"));

        boolean collectDiagnostics = canCollectDiagnostics(throwable);
        try {
            reportString.append("\n\n").append(MarkdownUtils.getMultiLineMarkdownStringEntry("Crash Message", throwable.getMessage(), "-"));
            reportString.append("\n\n").append(Logger.getStackTracesMarkdownString("Stacktrace", Logger.getStackTracesStringArray(throwable)));
        } catch (Throwable failure) {
            reportString.append("\n\n").append(throwable.getClass().getName()).append(" (stacktrace unavailable)");
            collectDiagnostics &= canCollectDiagnostics(failure);
        }

        if (collectDiagnostics) {
            try {
                String appInfo = crashHandlerClient.getAppInfoMarkdownString(context);
                if (appInfo != null && !appInfo.isEmpty())
                    reportString.append("\n\n").append(appInfo);
            } catch (Throwable failure) {
                collectDiagnostics = canCollectDiagnostics(failure);
            }
        }

        if (collectDiagnostics) {
            try {
                reportString.append("\n\n").append(mDeviceInfoProvider.apply(context));
            } catch (Throwable ignored) {
                // Device diagnostics are optional, including if the getprop process cannot start.
            }
        }

        String report = reportString.toString();
        try {
            Logger.logErrorExtended(LOG_TAG, report);
        } finally {
            crashHandlerClient.writeCrashLog(context, report);
        }
    }

    private static boolean canCollectDiagnostics(Throwable throwable) {
        return !(throwable instanceof OutOfMemoryError || throwable instanceof StackOverflowError);
    }

    public interface CrashHandlerClient {

        /**
         * Persist the rendered crash report to {@link #getCrashLogFilePath(Context)}.
         */
        default void writeCrashLog(@NonNull Context context, @NonNull String report) {
            Error error = FileUtils.writeTextToFile("crash log", getCrashLogFilePath(context),
                Charset.defaultCharset(), report, false);
            if (error != null) {
                Logger.logErrorExtended(LOG_TAG, error.toString());
            }
        }

        /**
         * Called before {@link #logCrashToFile(Context, CrashHandlerClient, Thread, Throwable)} is called.
         *
         * @param context The {@link Context} passed to {@link CrashHandler#CrashHandler(Context, CrashHandlerClient, boolean)}.
         * @param thread The {@link Thread} in which the crash happened.
         * @param throwable The {@link Throwable} thrown for the crash.
         * @return Should return {@code true} if crash has been handled and should not be logged,
         * otherwise {@code false}.
         */
        boolean onPreLogCrash(Context context, Thread thread, Throwable throwable);

        /**
         * Called after {@link #logCrashToFile(Context, CrashHandlerClient, Thread, Throwable)} is called.
         *
         * @param context The {@link Context} passed to {@link CrashHandler#CrashHandler(Context, CrashHandlerClient, boolean)}.
         * @param thread The {@link Thread} in which the crash happened.
         * @param throwable The {@link Throwable} thrown for the crash.
         */
        void onPostLogCrash(Context context, Thread thread, Throwable throwable);

        /**
         * Get crash log file path.
         *
         * @param context The {@link Context} passed to {@link CrashHandler#CrashHandler(Context, CrashHandlerClient, boolean)}.
         * @return Should return the crash log file path.
         */
        @NonNull
        String getCrashLogFilePath(Context context);

        /**
         * Get app info markdown string to add to crash log.
         *
         * @param context The {@link Context} passed to {@link CrashHandler#CrashHandler(Context, CrashHandlerClient, boolean)}.
         * @return Should return app info markdown string.
         */
        String getAppInfoMarkdownString(Context context);

    }

}
