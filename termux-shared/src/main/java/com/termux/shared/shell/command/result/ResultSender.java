package com.termux.shared.shell.command.result;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.R;
import com.termux.shared.data.DataUtils;
import com.termux.shared.markdown.MarkdownUtils;
import com.termux.shared.errors.Error;
import com.termux.shared.errors.Errno;
import com.termux.shared.file.FileUtils;
import com.termux.shared.logger.Logger;
import com.termux.shared.errors.FunctionErrno;
import com.termux.shared.file.FileUtilsErrno;
import com.termux.shared.file.filesystem.FileType;
import com.termux.shared.shell.command.ShellCommandConstants.RESULT_SENDER;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Formatter;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.UUID;

public class ResultSender {

    private static final String LOG_TAG = "ResultSender";
    private static final int MAX_FORMAT_LENGTH = 4096;
    private static final int MAX_FORMAT_WIDTH_OR_PRECISION = 4096;
    private static final int MAX_CUMULATIVE_FORMAT_WIDTH_AND_PRECISION = 65536;

    /**
     * Send result stored in {@link ResultConfig} to command caller via
     * {@link ResultConfig#resultPendingIntent} and/or by writing it to files in
     * {@link ResultConfig#resultDirectoryPath}. If both are set, then result will be
     * sent via both.
     *
     * @param context The {@link Context} for operations.
     * @param logTag The log tag to use for logging.
     * @param label The label for the command.
     * @param resultConfig The {@link ResultConfig} object containing information on how to send the result.
     * @param resultData The {@link ResultData} object containing result data.
     * @param logStdoutAndStderr Set to {@code true} if {@link ResultData#stdout} and {@link ResultData#stderr}
     *                           should be logged.
     * @return Returns the {@link Error} if failed to send the result, otherwise {@code null}.
     */
    public static Error sendCommandResultData(Context context, String logTag, String label, ResultConfig resultConfig, ResultData resultData, boolean logStdoutAndStderr) {
        if (context == null || resultConfig == null || resultData == null)
            return FunctionErrno.ERRNO_NULL_OR_EMPTY_PARAMETERS.getError("context, resultConfig or resultData", "sendCommandResultData");

        Error pendingIntentError = null;
        boolean hasDirectory = !DataUtils.isNullOrEmpty(resultConfig.resultDirectoryPath);
        if (resultConfig.resultPendingIntent != null) {
            pendingIntentError = sendCommandResultDataWithPendingIntent(context, logTag, label, resultConfig, resultData, logStdoutAndStderr);
            if (!hasDirectory)
                return pendingIntentError;
        }

        if (hasDirectory) {
            Error directoryError = sendCommandResultDataToDirectory(context, logTag, label, resultConfig, resultData, logStdoutAndStderr);
            if (pendingIntentError != null && directoryError != null) {
                pendingIntentError.appendMessage("\n" + directoryError.getMessage());
                return pendingIntentError;
            }
            return directoryError != null ? directoryError : pendingIntentError;
        } else {
            return FunctionErrno.ERRNO_UNSET_PARAMETERS.getError("resultConfig.resultPendingIntent or resultConfig.resultDirectoryPath", "sendCommandResultData");
        }
    }

    /**
     * Send result stored in {@link ResultConfig} to command caller via {@link ResultConfig#resultPendingIntent}.
     *
     * @param context The {@link Context} for operations.
     * @param logTag The log tag to use for logging.
     * @param label The label for the command.
     * @param resultConfig The {@link ResultConfig} object containing information on how to send the result.
     * @param resultData The {@link ResultData} object containing result data.
     * @param logStdoutAndStderr Set to {@code true} if {@link ResultData#stdout} and {@link ResultData#stderr}
     *                           should be logged.
     * @return Returns the {@link Error} if failed to send the result, otherwise {@code null}.
     */
    public static Error sendCommandResultDataWithPendingIntent(Context context, String logTag, String label, ResultConfig resultConfig, ResultData resultData, boolean logStdoutAndStderr) {
        if (context == null || resultConfig == null || resultData == null ||
            resultConfig.resultPendingIntent == null || DataUtils.isNullOrEmpty(resultConfig.resultBundleKey))
            return FunctionErrno.ERRNO_NULL_OR_EMPTY_PARAMETER.getError("context, resultConfig, resultData, resultConfig.resultPendingIntent or resultConfig.resultBundleKey", "sendCommandResultDataWithPendingIntent");

        logTag = DataUtils.getDefaultIfNull(logTag, LOG_TAG);

        if (Logger.getLogLevel() >= Logger.LOG_LEVEL_DEBUG)
            Logger.logDebugExtended(logTag, "Sending result for command \"" + label + "\":\n" + resultConfig.toString() + "\n" + ResultData.getResultDataLogString(resultData, logStdoutAndStderr));

        String resultDataStdout = resultData.stdout.toString();
        String resultDataStderr = resultData.stderr.toString();

        long stdoutOriginalLen = resultData.getStdoutOriginalLength();
        long stderrOriginalLen = resultData.getStderrOriginalLength();
        String stdoutOriginalLength = String.valueOf(stdoutOriginalLen);
        String stderrOriginalLength = String.valueOf(stderrOriginalLen);

        String resultDataErrmsg = null;
        if (resultData.isStateFailed()) {
            resultDataErrmsg = ResultData.getErrorsListLogString(resultData);
            if (resultDataErrmsg.isEmpty()) resultDataErrmsg = null;
        }

        String errmsgOriginalLength = (resultDataErrmsg == null) ? null : String.valueOf(resultDataErrmsg.length());

        // Budget errmsg, stdout, and stderr together in UTF-16 Binder parcel bytes within TRANSACTION_SIZE_LIMIT_IN_BYTES.
        // Trim errmsg from end to preserve start of stacktraces.
        if (resultDataErrmsg != null) {
            String truncatedErrmsg = truncateToUtf16Bytes(resultDataErrmsg, DataUtils.TRANSACTION_SIZE_LIMIT_IN_BYTES / 4, true);
            if (truncatedErrmsg.length() < resultDataErrmsg.length()) {
                Logger.logWarn(logTag, "The result for command \"" + label + "\" error length truncated from " + errmsgOriginalLength + " to " + truncatedErrmsg.length());
                resultDataErrmsg = truncatedErrmsg;
            }
        }

        int errmsgUtf16Bytes = resultDataErrmsg != null ? resultDataErrmsg.length() * 2 : 0;
        int remainingBytes = Math.max(0, DataUtils.TRANSACTION_SIZE_LIMIT_IN_BYTES - errmsgUtf16Bytes);

        int stdoutBudgetBytes;
        int stderrBudgetBytes;
        if (resultDataStderr.isEmpty()) {
            stdoutBudgetBytes = remainingBytes;
            stderrBudgetBytes = 0;
        } else if (resultDataStdout.isEmpty()) {
            stdoutBudgetBytes = 0;
            stderrBudgetBytes = remainingBytes;
        } else {
            long stdoutBytes = (long) resultDataStdout.length() * 2L;
            long stderrBytes = (long) resultDataStderr.length() * 2L;
            int half = remainingBytes / 2;
            if (stdoutBytes <= half) {
                stdoutBudgetBytes = (int) stdoutBytes;
                stderrBudgetBytes = remainingBytes - stdoutBudgetBytes;
            } else if (stderrBytes <= half) {
                stderrBudgetBytes = (int) stderrBytes;
                stdoutBudgetBytes = remainingBytes - stderrBudgetBytes;
            } else {
                stdoutBudgetBytes = half;
                stderrBudgetBytes = remainingBytes - half;
            }
        }

        String truncatedStdout = truncateToUtf16Bytes(resultDataStdout, stdoutBudgetBytes, false);
        String truncatedStderr = truncateToUtf16Bytes(resultDataStderr, stderrBudgetBytes, false);

        if (truncatedStdout.length() < stdoutOriginalLen) {
            Logger.logWarn(logTag, "The result for command \"" + label + "\" stdout length truncated from " + stdoutOriginalLength + " to " + truncatedStdout.length());
        }
        resultDataStdout = truncatedStdout;

        if (truncatedStderr.length() < stderrOriginalLen) {
            Logger.logWarn(logTag, "The result for command \"" + label + "\" stderr length truncated from " + stderrOriginalLength + " to " + truncatedStderr.length());
        }
        resultDataStderr = truncatedStderr;


        final Bundle resultBundle = new Bundle();
        resultBundle.putString(resultConfig.resultStdoutKey, resultDataStdout);
        resultBundle.putString(resultConfig.resultStdoutOriginalLengthKey, stdoutOriginalLength);
        resultBundle.putString(resultConfig.resultStderrKey, resultDataStderr);
        resultBundle.putString(resultConfig.resultStderrOriginalLengthKey, stderrOriginalLength);
        if (resultData.exitCode != null)
            resultBundle.putInt(resultConfig.resultExitCodeKey, resultData.exitCode);
        resultBundle.putInt(resultConfig.resultErrCodeKey, resultData.getErrCode());
        resultBundle.putString(resultConfig.resultErrmsgKey, resultDataErrmsg);

        Intent resultIntent = new Intent();
        resultIntent.putExtra(resultConfig.resultBundleKey, resultBundle);

        try {
            resultConfig.resultPendingIntent.send(context, Activity.RESULT_OK, resultIntent);
        } catch (PendingIntent.CanceledException e) {
            // The caller doesn't want the result? That's fine, just ignore
            Logger.logDebug(logTag, "The command \"" + label + "\" creator " + resultConfig.resultPendingIntent.getCreatorPackage() + " does not want the results anymore");
        } catch (RuntimeException e) {
            return new Error(Errno.ERRNO_FAILED.getCode(), "Failed to send result via PendingIntent", e);
        }

        return null;

    }

    /**
     * Send result stored in {@link ResultConfig} to command caller by writing it to files in
     * {@link ResultConfig#resultDirectoryPath}.
     *
     * @param context The {@link Context} for operations.
     * @param logTag The log tag to use for logging.
     * @param label The label for the command.
     * @param resultConfig The {@link ResultConfig} object containing information on how to send the result.
     * @param resultData The {@link ResultData} object containing result data.
     * @param logStdoutAndStderr Set to {@code true} if {@link ResultData#stdout} and {@link ResultData#stderr}
     *                           should be logged.
     * @return Returns the {@link Error} if failed to send the result, otherwise {@code null}.
     */
    public static Error sendCommandResultDataToDirectory(Context context, String logTag, String label, ResultConfig resultConfig, ResultData resultData, boolean logStdoutAndStderr) {
        if (context == null || resultConfig == null || resultData == null || DataUtils.isNullOrEmpty(resultConfig.resultDirectoryPath))
            return FunctionErrno.ERRNO_NULL_OR_EMPTY_PARAMETER.getError("context, resultConfig, resultData or resultConfig.resultDirectoryPath", "sendCommandResultDataToDirectory");

        logTag = DataUtils.getDefaultIfNull(logTag, LOG_TAG);

        String basename = resultConfig.resultFileBasename;
        String suffix = DataUtils.getDefaultIfNull(resultConfig.resultFilesSuffix, "");
        if (resultConfig.resultSingleFile) {
            if (DataUtils.isNullOrEmpty(basename) || basename.equals(".") || basename.equals("..") ||
                basename.indexOf('/') >= 0 || basename.indexOf('\0') >= 0) {
                return ResultSenderErrno.ERROR_RESULT_FILE_BASENAME_NULL_OR_INVALID.getError(basename);
            }
        } else if (suffix.indexOf('/') >= 0 || suffix.indexOf('\0') >= 0) {
            return ResultSenderErrno.ERROR_RESULT_FILES_SUFFIX_INVALID.getError(suffix);
        }

        String resultDataStdout = resultData.stdout.toString();
        String resultDataStderr = resultData.stderr.toString();

        String resultDataExitCode = "";
        if (resultData.exitCode != null)
            resultDataExitCode = String.valueOf(resultData.exitCode);

        String resultDataErrmsg = null;
        if (resultData.isStateFailed()) {
            resultDataErrmsg = ResultData.getErrorsListLogString(resultData);
        }
        resultDataErrmsg = DataUtils.getDefaultIfNull(resultDataErrmsg, "");

        resultConfig.resultDirectoryPath = FileUtils.getCanonicalPath(resultConfig.resultDirectoryPath, null);
        String allowedParent = resultConfig.resultDirectoryAllowedParentPath;
        if (!DataUtils.isNullOrEmpty(allowedParent))
            allowedParent = FileUtils.getCanonicalPath(allowedParent, null);

        if (Logger.getLogLevel() >= Logger.LOG_LEVEL_DEBUG)
            Logger.logDebugExtended(logTag, "Writing result for command \"" + label + "\":\n" + resultConfig.toString() + "\n" + ResultData.getResultDataLogString(resultData, logStdoutAndStderr));

        // If resultDirectoryPath is not a directory, or is not readable or writable, then just return
        // Creation of missing directory and setting of read, write and execute permissions are
        // only done if resultDirectoryPath is under resultDirectoryAllowedParentPath.
        // We try to set execute permissions, but ignore if they are missing, since only read and write
        // permissions are required for working directories.
        Error error = FileUtils.validateDirectoryFileExistenceAndPermissions("result", resultConfig.resultDirectoryPath,
            allowedParent, true,
            FileUtils.APP_WORKING_DIRECTORY_PERMISSIONS, true, true,
            true, true);
        if (error != null) {
            error.appendMessage("\n" + context.getString(R.string.msg_directory_absolute_path, "Result", resultConfig.resultDirectoryPath));
            return error;
        }

        if (resultConfig.resultSingleFile) {
            String error_or_output;

            if (resultData.isStateFailed()) {
                try {
                    if (DataUtils.isNullOrEmpty(resultConfig.resultFileErrorFormat)) {
                        error_or_output = String.format(Locale.ROOT, RESULT_SENDER.FORMAT_FAILED_ERR__ERRMSG__STDOUT__STDERR__EXIT_CODE,
                            MarkdownUtils.getMarkdownCodeForString(String.valueOf(resultData.getErrCode()), false),
                            MarkdownUtils.getMarkdownCodeForString(resultDataErrmsg, true),
                            MarkdownUtils.getMarkdownCodeForString(resultDataStdout, true),
                            MarkdownUtils.getMarkdownCodeForString(resultDataStderr, true),
                            MarkdownUtils.getMarkdownCodeForString(resultDataExitCode, false));
                    } else {
                        error_or_output = formatResultFileString(resultConfig.resultFileErrorFormat,
                            resultData.getErrCode(), resultDataErrmsg, resultDataStdout, resultDataStderr, resultDataExitCode);
                    }
                } catch (Exception e) {
                    error = ResultSenderErrno.ERROR_FORMAT_RESULT_ERROR_FAILED_WITH_EXCEPTION.getError(e.getMessage());
                    return error;
                }
            } else {
                try {
                    if (DataUtils.isNullOrEmpty(resultConfig.resultFileOutputFormat)) {
                        if (resultDataStderr.isEmpty() && resultDataExitCode.equals("0"))
                            error_or_output = String.format(Locale.ROOT, RESULT_SENDER.FORMAT_SUCCESS_STDOUT, resultDataStdout);
                        else if (resultDataStderr.isEmpty())
                            error_or_output = String.format(Locale.ROOT, RESULT_SENDER.FORMAT_SUCCESS_STDOUT__EXIT_CODE,
                                resultDataStdout,
                                MarkdownUtils.getMarkdownCodeForString(resultDataExitCode, false));
                        else
                            error_or_output = String.format(Locale.ROOT, RESULT_SENDER.FORMAT_SUCCESS_STDOUT__STDERR__EXIT_CODE,
                                MarkdownUtils.getMarkdownCodeForString(resultDataStdout, true),
                                MarkdownUtils.getMarkdownCodeForString(resultDataStderr, true),
                                MarkdownUtils.getMarkdownCodeForString(resultDataExitCode, false));
                    } else {
                        error_or_output = formatResultFileString(resultConfig.resultFileOutputFormat,
                            resultDataStdout, resultDataStderr, resultDataExitCode);
                    }
                } catch (Exception e) {
                    error = ResultSenderErrno.ERROR_FORMAT_RESULT_OUTPUT_FAILED_WITH_EXCEPTION.getError(e.getMessage());
                    return error;
                }
            }

            return publishResult(resultConfig.resultDirectoryPath, basename, error_or_output);
        }

        String directory = resultConfig.resultDirectoryPath;
        var parts = new LinkedHashMap<String, String>();
        parts.put(RESULT_SENDER.RESULT_FILE_STDOUT_PREFIX + suffix, resultDataStdout);
        parts.put(RESULT_SENDER.RESULT_FILE_STDERR_PREFIX + suffix, resultDataStderr);
        parts.put(RESULT_SENDER.RESULT_FILE_EXIT_CODE_PREFIX + suffix, resultDataExitCode);
        parts.put(RESULT_SENDER.RESULT_FILE_ERRMSG_PREFIX + suffix, resultDataErrmsg);
        // Clients watch for this marker. Publish it only after all other files succeeded.
        parts.put(RESULT_SENDER.RESULT_FILE_ERR_PREFIX + suffix, String.valueOf(resultData.getErrCode()));

        for (String filename : parts.keySet()) {
            String path = directory + "/" + filename;
            FileType type = FileUtils.getFileType(path, false);
            if (type != FileType.NO_EXIST && type != FileType.REGULAR)
                return FileUtilsErrno.ERRNO_NON_REGULAR_FILE_FOUND.getError(filename + " file", path).setLabel(filename + " file");
        }
        for (var part : parts.entrySet()) {
            error = writeResultPart(directory, part.getKey(), part.getValue());
            if (error != null) return error;
        }
        return null;
    }

    /**
     * Truncate {@code text} to fit within {@code maxUtf16Bytes} (2 bytes per UTF-16 char)
     * without splitting a UTF-16 surrogate pair.
     */
    @Nullable
    static String truncateToUtf16Bytes(@Nullable String text, int maxUtf16Bytes, boolean fromEnd) {
        if (text == null) return null;
        int maxChars = Math.max(0, maxUtf16Bytes / 2);
        if (text.length() <= maxChars) return text;
        if (maxChars == 0) return "";
        if (fromEnd) {
            int end = maxChars;
            if (Character.isHighSurrogate(text.charAt(end - 1)) && Character.isLowSurrogate(text.charAt(end))) {
                end--;
            }
            return text.substring(0, end);
        } else {
            int start = text.length() - maxChars;
            if (start > 0 && Character.isLowSurrogate(text.charAt(start)) && Character.isHighSurrogate(text.charAt(start - 1))) {
                start++;
            }
            return text.substring(start);
        }
    }

    /**
     * Format a caller-supplied result file template with {@link Locale#ROOT} into a bounded
     * {@link Appendable} so neither huge width/precision specifiers nor repeated argument
     * expansions (e.g. {@code "%1$s".repeat(1024)}) can multiply memory usage into an OOM.
     */
    private static String formatResultFileString(@NonNull String format, Object... args) {
        validateResultFileFormat(format);
        long budget = MAX_CUMULATIVE_FORMAT_WIDTH_AND_PRECISION;
        for (Object arg : args) {
            if (arg != null) {
                budget += String.valueOf(arg).length();
            }
        }
        int maxChars = (int) Math.min(budget, Integer.MAX_VALUE / 2);
        BoundedStringBuilder out = new BoundedStringBuilder(maxChars);
        try (Formatter formatter = new Formatter(out, Locale.ROOT)) {
            formatter.format(format, args);
            if (formatter.ioException() != null) {
                throw new IllegalArgumentException(formatter.ioException());
            }
        }
        return out.toString();
    }

    private static final class BoundedStringBuilder implements Appendable {
        private final StringBuilder delegate = new StringBuilder();
        private final int maxChars;

        BoundedStringBuilder(int maxChars) {
            this.maxChars = maxChars;
        }

        @Override
        public Appendable append(CharSequence csq) {
            CharSequence seq = csq != null ? csq : "null";
            return append(seq, 0, seq.length());
        }

        @Override
        public Appendable append(CharSequence csq, int start, int end) {
            CharSequence seq = csq != null ? csq : "null";
            int len = end - start;
            if (len < 0 || start < 0 || end > seq.length()) {
                throw new IndexOutOfBoundsException("start=" + start + ", end=" + end + ", length=" + seq.length());
            }
            checkRemaining(len);
            delegate.append(seq, start, end);
            return this;
        }

        @Override
        public Appendable append(char c) {
            checkRemaining(1);
            delegate.append(c);
            return this;
        }

        private void checkRemaining(int additional) {
            if (additional > maxChars - delegate.length()) {
                throw new IllegalArgumentException("Formatted result exceeds maximum allowed length of " + maxChars);
            }
        }

        @NonNull
        @Override
        public String toString() {
            return delegate.toString();
        }
    }

    /**
     * Reject format specifiers with excessive width or precision before passing to {@link String#format}
     * to prevent unbounded allocation / {@link OutOfMemoryError}.
     */
    static void validateResultFileFormat(@NonNull String format) {
        int len = format.length();
        if (len > MAX_FORMAT_LENGTH) {
            throw new IllegalArgumentException("Format length exceeds maximum allowed value of " + MAX_FORMAT_LENGTH);
        }
        long cumulativeWidthAndPrecision = 0;
        int i = 0;
        while (i < len) {
            int pct = format.indexOf('%', i);
            if (pct == -1 || pct + 1 >= len) break;
            i = pct + 1;
            if (format.charAt(i) == '%') {
                i++;
                continue;
            }

            // Optional argument_index$
            int idxStart = i;
            while (i < len && format.charAt(i) >= '0' && format.charAt(i) <= '9') {
                i++;
            }
            if (i > idxStart && i < len && format.charAt(i) == '$') {
                i++;
            } else {
                i = idxStart;
            }

            // Optional flags
            while (i < len && "-#+ 0,(<".indexOf(format.charAt(i)) != -1) {
                i++;
            }

            // Optional width
            long width = 0;
            while (i < len && format.charAt(i) >= '0' && format.charAt(i) <= '9') {
                width = width * 10 + (format.charAt(i) - '0');
                if (width > MAX_FORMAT_WIDTH_OR_PRECISION) {
                    throw new IllegalArgumentException("Format width exceeds maximum allowed value of " + MAX_FORMAT_WIDTH_OR_PRECISION);
                }
                i++;
            }
            cumulativeWidthAndPrecision += width;
            if (cumulativeWidthAndPrecision > MAX_CUMULATIVE_FORMAT_WIDTH_AND_PRECISION) {
                throw new IllegalArgumentException("Cumulative format width and precision exceeds maximum allowed value of " + MAX_CUMULATIVE_FORMAT_WIDTH_AND_PRECISION);
            }

            // Optional .precision
            if (i < len && format.charAt(i) == '.') {
                i++;
                long precision = 0;
                while (i < len && format.charAt(i) >= '0' && format.charAt(i) <= '9') {
                    precision = precision * 10 + (format.charAt(i) - '0');
                    if (precision > MAX_FORMAT_WIDTH_OR_PRECISION) {
                        throw new IllegalArgumentException("Format precision exceeds maximum allowed value of " + MAX_FORMAT_WIDTH_OR_PRECISION);
                    }
                    i++;
                }
                cumulativeWidthAndPrecision += precision;
                if (cumulativeWidthAndPrecision > MAX_CUMULATIVE_FORMAT_WIDTH_AND_PRECISION) {
                    throw new IllegalArgumentException("Cumulative format width and precision exceeds maximum allowed value of " + MAX_CUMULATIVE_FORMAT_WIDTH_AND_PRECISION);
                }
            }

            // Conversion specifier (tX / TX for date/time)
            if (i < len) {
                char c = format.charAt(i++);
                if ((c == 't' || c == 'T') && i < len) {
                    i++;
                }
            }
        }
    }

    private static Error writeResultPart(String directory, String filename, String data) {
        if (data.isEmpty())
            return FileUtils.deleteFile(filename, directory + "/" + filename, true, false, FileType.REGULAR.getValue());
        return publishResult(directory, filename, data);
    }

    private static Error publishResult(String directory, String filename, String data) {
        String destination = directory + "/" + filename;
        try {
            // Different commands can finish within the same millisecond. Never share staging files.
            Path staged = Path.of(directory, ".result-" + UUID.randomUUID() + ".tmp");
            // Use the same creation mode and umask as a normal result file, not temp-file 0600.
            var writer = Files.newBufferedWriter(staged, Charset.defaultCharset(),
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            try {
                try (writer) {
                    writer.write(data);
                }
                return FileUtils.moveRegularFile(filename, staged.toString(), destination, false);
            } finally {
                Files.deleteIfExists(staged);
            }
        } catch (IOException | RuntimeException e) {
            return FileUtilsErrno.ERRNO_WRITING_TEXT_TO_FILE_FAILED_WITH_EXCEPTION.getError(
                e, filename + " file", destination, e.getMessage());
        }
    }

}
