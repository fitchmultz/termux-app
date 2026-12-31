package com.termux.shared.shell;

import android.app.Application;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import com.termux.shared.data.DataUtils;
import com.termux.shared.errors.Errno;
import com.termux.shared.errors.Error;
import com.termux.shared.errors.FunctionErrno;
import com.termux.shared.file.FileUtilsErrno;
import com.termux.shared.shell.command.result.ResultConfig;
import com.termux.shared.shell.command.result.ResultData;
import com.termux.shared.shell.command.result.ResultSender;
import com.termux.shared.shell.command.result.ResultSenderErrno;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowPendingIntent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = {
    ResultSenderTest.HostStat.class
})
public class ResultSenderTest {

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void allMultipartTargetsAreValidatedBeforeAnyPartChanges() throws Exception {
        for (String blocked : List.of("stdout", "stderr", "exit_code", "errmsg", "err")) {
            Path directory = tempFolder.newFolder().toPath();
            Files.createDirectory(directory.resolve(blocked));
            String previousPart = blocked.equals("stdout") ? "stderr" : "stdout";
            Files.writeString(directory.resolve(previousPart), "previous bytes");
            var data = new ResultData();
            data.stdout.append("new stdout");

            Error error = sendToDirectory(directory, data);

            assertTrue(blocked + ": " + error, FileUtilsErrno.ERRNO_NON_REGULAR_FILE_FOUND.equalsErrorTypeAndCode(error));
            assertEquals("previous bytes", Files.readString(directory.resolve(previousPart)));
            try (var files = Files.list(directory)) {
                assertEquals("No new parts or staging files after rejecting " + blocked, 2, files.count());
            }
        }
    }

    @Test
    public void repeatedMultipartResultRemovesPreviousPartsAbsentFromNewResult() throws Exception {
        Path directory = tempFolder.newFolder().toPath();
        var old = new ResultData();
        old.stdout.append("previous stdout");
        old.stderr.append("previous stderr");
        old.exitCode = 1;
        old.setStateFailed(Errno.ERRNO_FAILED.getCode(), "previous error");
        assertNull(sendToDirectory(directory, old));
        assertTrue(Files.exists(directory.resolve("errmsg")));

        assertNull(sendToDirectory(directory, new ResultData()));

        try (var files = Files.list(directory)) {
            assertEquals(List.of("err"), files.map(path -> path.getFileName().toString()).toList());
        }
        assertEquals(String.valueOf(Errno.ERRNO_SUCCESS.getCode()), Files.readString(directory.resolve("err")));
    }

    @Test
    public void rejectsInvalidBasenamesAndSuffixesBeforeStaging() throws Exception {
        var config = new ResultConfig();
        Path directory = tempFolder.newFolder().toPath();
        config.resultDirectoryPath = directory.toString();
        var app = RuntimeEnvironment.getApplication();
        var data = new ResultData();
        data.stdout.append("payload");

        config.resultSingleFile = true;
        for (String basename : List.of(".", "..", "out\0put", "sub/file")) {
            config.resultFileBasename = basename;
            var error = ResultSender.sendCommandResultDataToDirectory(app, "Test", "invalid basename", config, data, false);
            assertTrue(basename + ": " + error,
                ResultSenderErrno.ERROR_RESULT_FILE_BASENAME_NULL_OR_INVALID.equalsErrorTypeAndCode(error));
        }
        config.resultSingleFile = false;
        for (String suffix : List.of("bad\0suffix", "bad/suffix")) {
            config.resultFilesSuffix = suffix;
            var error = ResultSender.sendCommandResultDataToDirectory(app, "Test", "invalid suffix", config, data, false);
            assertTrue(suffix + ": " + error,
                ResultSenderErrno.ERROR_RESULT_FILES_SUFFIX_INVALID.equalsErrorTypeAndCode(error));
        }
        try (var files = Files.list(directory)) {
            assertEquals(0, files.count());
        }
    }

    @Test
    public void emptyDirectoryIsUnsetAndOnlyPendingIntentSenderRequiresBundleKey() {
        Application app = RuntimeEnvironment.getApplication();
        var config = new ResultConfig();
        config.resultDirectoryPath = "";
        assertFalse(config.isCommandWithPendingResult());
        assertTrue(FunctionErrno.ERRNO_UNSET_PARAMETERS.equalsErrorTypeAndCode(
            ResultSender.sendCommandResultData(app, "Test", "unset directory", config, new ResultData(), false)));

        config.resultPendingIntent = PendingIntent.getBroadcast(app, 11, new Intent("com.termux.TEST_EMPTY_KEY"),
            PendingIntent.FLAG_MUTABLE);
        for (String key : new String[]{null, ""}) {
            config.resultBundleKey = key;
            assertTrue(config.isCommandWithPendingResult());
            assertTrue(FunctionErrno.ERRNO_NULL_OR_EMPTY_PARAMETER.equalsErrorTypeAndCode(
                ResultSender.sendCommandResultDataWithPendingIntent(app, "Test", "unset key", config, new ResultData(), false)));
        }
        config.resultBundleKey = "result";
        assertTrue(config.isCommandWithPendingResult());
        assertNull(ResultSender.sendCommandResultData(app, "Test", "intent only", config, new ResultData(), false));
    }

    @Test
    @Config(shadows = {HostStat.class, DeniedPendingIntent.class})
    public void runtimePendingIntentFailureReturnsErrorAndPublishesDirectoryResult() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        Path directory = tempFolder.newFolder().toPath();
        var config = new ResultConfig();
        config.resultPendingIntent = PendingIntent.getBroadcast(app, 11, new Intent("com.termux.TEST_DENIED"),
            PendingIntent.FLAG_MUTABLE);
        config.resultBundleKey = "result";
        config.resultDirectoryPath = directory.toString();
        var data = new ResultData();
        data.stdout.append("directory fallback");
        data.exitCode = 0;

        Error error = ResultSender.sendCommandResultData(app, "Test", "denied send", config, data, false);

        assertNotNull(error);
        assertTrue(error.getThrowablesList().getFirst() instanceof SecurityException);
        assertEquals("directory fallback", Files.readString(directory.resolve("stdout")));
        assertEquals(String.valueOf(data.getErrCode()), Files.readString(directory.resolve("err")));
    }

    @Test
    public void allowedSymlinkParentCanCreateMissingResultDirectory() throws Exception {
        Path root = tempFolder.newFolder().toPath();
        Path actualParent = Files.createDirectory(root.resolve("actual"));
        Path aliasParent = Files.createSymbolicLink(root.resolve("alias"), actualParent);
        var config = new ResultConfig();
        config.resultDirectoryPath = aliasParent.resolve("new-results").toString();
        config.resultDirectoryAllowedParentPath = aliasParent.toString();
        var data = new ResultData();
        data.stdout.append("canonical parent");

        assertNull(ResultSender.sendCommandResultDataToDirectory(RuntimeEnvironment.getApplication(),
            "Test", "canonical parent", config, data, false));

        assertEquals("canonical parent", Files.readString(actualParent.resolve("new-results/stdout")));
    }

    @Test
    public void resultFileFormattingUsesLocaleRootUnderArabicLocale() throws Exception {
        Path dir = tempFolder.newFolder().toPath().toRealPath();
        Locale previous = Locale.getDefault();
        Locale.setDefault(Locale.forLanguageTag("ar-EG"));
        try {
            ResultData data = new ResultData();
            data.setStateFailed(1234, "boom");

            Error error = sendSingleFile(dir, "err.txt", null, "code=%1$d", data);
            assertNull(error);
            assertEquals("code=1234", Files.readString(dir.resolve("err.txt")));
        } finally {
            Locale.setDefault(previous);
        }
    }

    @Test
    public void resultFileFormatRejectsExcessiveWidthPrecisionLengthAndAmplificationWithoutOom() throws Exception {
        Path dir = tempFolder.newFolder().toPath().toRealPath();
        ResultData okData = new ResultData();
        okData.stdout.append("ok");
        okData.exitCode = 0;
        ResultData failData = new ResultData();
        failData.setStateFailed(Errno.ERRNO_FAILED.getCode(), "failed");

        String[] overBudgetSpecifiers = {
            "%2147483647s",
            "%1$4097s",
            "%1$04097d",
            "%.4097s",
            "%1$-10.2147483647s",
            "%1$4096s".repeat(17),  // cumulative width 69632 > 65536 while format length <= 4096
            "a".repeat(4097)        // format length > 4096
        };
        for (String badFormat : overBudgetSpecifiers) {
            Error outErr = sendSingleFile(dir, "out.txt", badFormat, null, okData);
            assertNotNull("Expected output format error for: " + badFormat.length(), outErr);
            assertEquals(ResultSenderErrno.ERROR_FORMAT_RESULT_OUTPUT_FAILED_WITH_EXCEPTION.getCode(),
                outErr.getCode().intValue());

            Error errErr = sendSingleFile(dir, "err.txt", null, badFormat, failData);
            assertNotNull("Expected error format error for: " + badFormat.length(), errErr);
            assertEquals(ResultSenderErrno.ERROR_FORMAT_RESULT_ERROR_FAILED_WITH_EXCEPTION.getCode(),
                errErr.getCode().intValue());
        }

        // Repeated argument expansion under 4096 chars and 0 width must also fail cleanly within budget.
        String largePayload = "x".repeat(10_000);
        ResultData largeOk = new ResultData();
        largeOk.stdout.append(largePayload);
        largeOk.exitCode = 0;
        for (String amp : new String[]{"%1$s".repeat(100), "%1$s%<s".repeat(50)}) {
            Error outErr = sendSingleFile(dir, "amp-out.txt", amp, null, largeOk);
            assertNotNull("Expected expansion budget error for output format", outErr);
            assertEquals(ResultSenderErrno.ERROR_FORMAT_RESULT_OUTPUT_FAILED_WITH_EXCEPTION.getCode(),
                outErr.getCode().intValue());
        }

        ResultData largeFail = new ResultData();
        largeFail.setStateFailed(Errno.ERRNO_FAILED.getCode(), largePayload);
        for (String amp : new String[]{"%2$s".repeat(100), "%2$s%<s".repeat(50)}) {
            Error errErr = sendSingleFile(dir, "amp-err.txt", null, amp, largeFail);
            assertNotNull("Expected expansion budget error for error format", errErr);
            assertEquals(ResultSenderErrno.ERROR_FORMAT_RESULT_ERROR_FAILED_WITH_EXCEPTION.getCode(),
                errErr.getCode().intValue());
        }

        // Positive boundaries: escaped %% + large digits is literal text, and formatting a large payload once succeeds.
        assertNull(sendSingleFile(dir, "escaped.txt", "%%2147483647s:%1$s", null, okData));
        assertEquals("%2147483647s:ok", Files.readString(dir.resolve("escaped.txt")));

        assertNull(sendSingleFile(dir, "valid-large.txt", "OUT:%1$s", null, largeOk));
        assertEquals("OUT:" + largePayload, Files.readString(dir.resolve("valid-large.txt")));
    }

    @Test
    public void pendingIntentBudgetsErrmsgStdoutStderrCombinedInUtf16BytesWithoutSplittingSurrogates() {
        Application app = RuntimeEnvironment.getApplication();
        PendingIntent pi = PendingIntent.getBroadcast(app, 6, new Intent("com.termux.TEST_UTF16_BUDGET"),
            PendingIntent.FLAG_MUTABLE);

        ResultConfig cfg = new ResultConfig();
        cfg.resultPendingIntent = pi;
        cfg.resultBundleKey = "result";
        cfg.resultStdoutKey = "stdout";
        cfg.resultStderrKey = "stderr";
        cfg.resultStdoutOriginalLengthKey = "stdout_orig";
        cfg.resultStderrOriginalLengthKey = "stderr_orig";
        cfg.resultExitCodeKey = "exit";
        cfg.resultErrCodeKey = "err";
        cfg.resultErrmsgKey = "errmsg";

        ResultData data = new ResultData();
        // Leading odd char + rockets so odd cutoffs land inside surrogate pairs.
        data.stdout.append("a").append("🚀".repeat(40_000));
        data.stderr.append("b").append("🔥".repeat(40_000));
        data.setStateFailed(Errno.ERRNO_FAILED.getCode(), "c" + "💥".repeat(20_000));
        data.exitCode = 1;

        assertNull(ResultSender.sendCommandResultDataWithPendingIntent(app, "Test", "budget", cfg, data, false));
        ShadowLooper.idleMainLooper();

        List<Intent> broadcasts = Shadows.shadowOf(app).getBroadcastIntents();
        assertFalse(broadcasts.isEmpty());
        Bundle bundle = broadcasts.getLast().getBundleExtra("result");
        assertNotNull(bundle);

        String stdout = bundle.getString("stdout", "");
        String stderr = bundle.getString("stderr", "");
        String errmsg = bundle.getString("errmsg", "");

        int combinedUtf16Bytes = (stdout.length() + stderr.length() + errmsg.length()) * 2;
        assertTrue("Combined UTF-16 bytes (" + combinedUtf16Bytes + ") must be <= " + DataUtils.TRANSACTION_SIZE_LIMIT_IN_BYTES,
            combinedUtf16Bytes <= DataUtils.TRANSACTION_SIZE_LIMIT_IN_BYTES);
        assertTrue("errmsg UTF-16 bytes must be <= 1/4 limit",
            errmsg.length() * 2 <= DataUtils.TRANSACTION_SIZE_LIMIT_IN_BYTES / 4);
        assertValidSurrogates("stdout", stdout);
        assertValidSurrogates("stderr", stderr);
        assertValidSurrogates("errmsg", errmsg);
    }

    private static Error sendToDirectory(Path directory, ResultData data) {
        var config = new ResultConfig();
        config.resultDirectoryPath = directory.toString();
        return ResultSender.sendCommandResultDataToDirectory(RuntimeEnvironment.getApplication(),
            "Test", "multipart result", config, data, false);
    }

    private static Error sendSingleFile(Path directory, String basename, String outputFormat,
                                        String errorFormat, ResultData data) {
        var config = new ResultConfig();
        config.resultDirectoryPath = directory.toString();
        config.resultSingleFile = true;
        config.resultFileBasename = basename;
        config.resultFileOutputFormat = outputFormat;
        config.resultFileErrorFormat = errorFormat;
        return ResultSender.sendCommandResultDataToDirectory(RuntimeEnvironment.getApplication(),
            "Test", basename, config, data, false);
    }

    private static void assertValidSurrogates(String label, String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isHighSurrogate(c)) {
                assertTrue(label + " has lone high surrogate at " + i,
                    i + 1 < text.length() && Character.isLowSurrogate(text.charAt(i + 1)));
                i++;
            } else {
                assertFalse(label + " has lone low surrogate at " + i, Character.isLowSurrogate(c));
            }
        }
    }

    @Implements(PendingIntent.class)
    public static class DeniedPendingIntent extends ShadowPendingIntent {
        @Implementation
        protected void send(Context context, int code, Intent intent) {
            throw new SecurityException("PendingIntent sender lost permission");
        }
    }

    @Implements(Os.class)
    public static class HostStat {
        @Implementation
        protected static StructStat stat(String path) throws ErrnoException {
            return read(Path.of(path));
        }

        @Implementation
        protected static StructStat lstat(String path) throws ErrnoException {
            return read(Path.of(path), LinkOption.NOFOLLOW_LINKS);
        }

        private static StructStat read(Path path, LinkOption... options) throws ErrnoException {
            try {
                int mode = (int) Files.getAttribute(path, "unix:mode", options);
                return new StructStat(0, 0, mode, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);
            } catch (IOException e) {
                throw new ErrnoException("stat", OsConstants.ENOENT, e);
            }
        }
    }
}
