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
import com.termux.shared.shell.command.ExecutionCommand;
import com.termux.shared.shell.command.ExecutionCommand.ExecutionState;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = {
    ResultSenderAndCommandHardeningTest.HostStat.class
})
public class ResultSenderAndCommandHardeningTest {

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void failedBeforeLaunchingStillLogsExecutionInputs() {
        var command = new ExecutionCommand(41, "/bin/sh", new String[]{"--input-marker"},
            "stdin-marker", "/", ExecutionCommand.Runner.APP_SHELL.getName(), false);

        command.setStateFailed(Errno.ERRNO_FAILED.getCode(), "could not start");

        assertTrue(command.toString().contains("--input-marker"));
        assertTrue(command.toString().contains("stdin-marker"));
        assertTrue(command.toString().contains("could not start"));
    }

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
    public void rejectsDotAndNulFileNamesBeforeStaging() throws Exception {
        var config = new ResultConfig();
        Path directory = tempFolder.newFolder().toPath();
        config.resultDirectoryPath = directory.toString();
        var app = RuntimeEnvironment.getApplication();
        var data = new ResultData();
        data.stdout.append("payload");

        config.resultSingleFile = true;
        for (String basename : List.of(".", "..", "out\0put")) {
            config.resultFileBasename = basename;
            var error = ResultSender.sendCommandResultDataToDirectory(app, "Test", "invalid basename", config, data, false);
            assertTrue(String.valueOf(error), ResultSenderErrno.ERROR_RESULT_FILE_BASENAME_NULL_OR_INVALID.equalsErrorTypeAndCode(error));
        }
        config.resultSingleFile = false;
        config.resultFilesSuffix = "bad\0suffix";
        var error = ResultSender.sendCommandResultDataToDirectory(app, "Test", "invalid suffix", config, data, false);
        assertTrue(String.valueOf(error), ResultSenderErrno.ERROR_RESULT_FILES_SUFFIX_INVALID.equalsErrorTypeAndCode(error));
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

        Error error = ResultSender.sendCommandResultData(app, "Test", "denied send", config, data, false);

        assertNotNull(error);
        assertTrue(error.getThrowablesList().get(0) instanceof SecurityException);
        assertEquals("directory fallback", Files.readString(directory.resolve("stdout")));
    }

    @Test
    public void allowedSymlinkParentCanCreateMissingResultDirectory() throws Exception {
        Path root = tempFolder.getRoot().toPath();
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
    public void reportsLastFailedErrorAndIgnoresNullOrSuccessfulEntries() {
        var data = new ResultData();
        data.errorsList.add(null);
        data.errorsList.add(Errno.ERRNO_SUCCESS.getError());
        assertFalse(data.isStateFailed());
        assertEquals(Errno.ERRNO_SUCCESS.getCode(), data.getErrCode());

        data.errorsList.add(Errno.ERRNO_FAILED.getError());
        data.errorsList.add(Errno.ERRNO_CANCELLED.getError());
        data.errorsList.add(null);
        data.errorsList.add(Errno.ERRNO_SUCCESS.getError());

        assertTrue(data.isStateFailed());
        assertEquals(Errno.ERRNO_CANCELLED.getCode(), data.getErrCode());
        assertTrue(ResultData.getErrorsListLogString(data).contains(Errno.ERRNO_CANCELLED.getMessage()));
    }

    private static Error sendToDirectory(Path directory, ResultData data) {
        var config = new ResultConfig();
        config.resultDirectoryPath = directory.toString();
        return ResultSender.sendCommandResultDataToDirectory(RuntimeEnvironment.getApplication(),
            "Test", "multipart result", config, data, false);
    }

    @Implements(PendingIntent.class)
    public static class DeniedPendingIntent extends ShadowPendingIntent {
        @Implementation
        protected void send(Context context, int code, Intent intent) {
            throw new SecurityException("PendingIntent sender lost permission");
        }
    }

    // --- S16-5: Locale.ROOT formatting + rejection of excessive width/precision before String.format ---

    @Test
    public void resultFileFormattingUsesLocaleRootUnderArabicLocale() throws Exception {
        Path dir = tempFolder.getRoot().toPath().toRealPath();
        Locale previous = Locale.getDefault();
        Locale.setDefault(Locale.forLanguageTag("ar-EG"));
        try {
            ResultConfig config = new ResultConfig();
            config.resultDirectoryPath = dir.toString();
            config.resultSingleFile = true;
            config.resultFileBasename = "err.txt";
            config.resultFileErrorFormat = "code=%1$d";

            ResultData data = new ResultData();
            data.setStateFailed(1234, "boom");

            Error error = ResultSender.sendCommandResultDataToDirectory(
                RuntimeEnvironment.getApplication(), "Test", "locale-test", config, data, false);
            assertNull(error);
            assertEquals("code=1234", Files.readString(dir.resolve("err.txt")));
        } finally {
            Locale.setDefault(previous);
        }
    }

    @Test
    public void resultFileFormatRejectsExcessiveWidthAndPrecisionWithoutOom() throws Exception {
        Path dir = tempFolder.getRoot().toPath().toRealPath();
        Application app = RuntimeEnvironment.getApplication();

        String[] maliciousFormats = {
            "%2147483647s",
            "%1$5000s",
            "%.5000s",
            "%1$04097d",
            "%1$-10.2147483647s",
            "%1$4096s".repeat(20),       // cumulative width 81920 > 65536
            "%1$4096s".repeat(1000),     // format length 8000 > 4096
            "%1$4096s".repeat(100_000)   // OOM vector via repeated max-width specifiers
        };

        for (String badFormat : maliciousFormats) {
            ResultConfig outCfg = new ResultConfig();
            outCfg.resultDirectoryPath = dir.toString();
            outCfg.resultSingleFile = true;
            outCfg.resultFileBasename = "out.txt";
            outCfg.resultFileOutputFormat = badFormat;
            ResultData okData = new ResultData();
            okData.stdout.append("ok");
            okData.exitCode = 0;

            Error outErr = ResultSender.sendCommandResultDataToDirectory(app, "Test", "bad-out", outCfg, okData, false);
            assertNotNull("Expected format error for output format: " + badFormat, outErr);
            assertEquals(ResultSenderErrno.ERROR_FORMAT_RESULT_OUTPUT_FAILED_WITH_EXCEPTION.getCode(),
                outErr.getCode().intValue());

            ResultConfig errCfg = new ResultConfig();
            errCfg.resultDirectoryPath = dir.toString();
            errCfg.resultSingleFile = true;
            errCfg.resultFileBasename = "err.txt";
            errCfg.resultFileErrorFormat = badFormat;
            ResultData failData = new ResultData();
            failData.setStateFailed(Errno.ERRNO_FAILED.getCode(), "failed");

            Error errErr = ResultSender.sendCommandResultDataToDirectory(app, "Test", "bad-err", errCfg, failData, false);
            assertNotNull("Expected format error for error format: " + badFormat, errErr);
            assertEquals(ResultSenderErrno.ERROR_FORMAT_RESULT_ERROR_FAILED_WITH_EXCEPTION.getCode(),
                errErr.getCode().intValue());
        }

        // Escaped %% followed by large digits is literal text, not a width specifier, so it must still succeed.
        ResultConfig escapedCfg = new ResultConfig();
        escapedCfg.resultDirectoryPath = dir.toString();
        escapedCfg.resultSingleFile = true;
        escapedCfg.resultFileBasename = "escaped.txt";
        escapedCfg.resultFileOutputFormat = "%%2147483647s:%1$s";
        ResultData okData = new ResultData();
        okData.stdout.append("hi");
        okData.exitCode = 0;
        assertNull(ResultSender.sendCommandResultDataToDirectory(app, "Test", "escaped", escapedCfg, okData, false));
        assertEquals("%2147483647s:hi", Files.readString(dir.resolve("escaped.txt")));
    }

    @Test
    public void resultFileFormatRejectsRepeatedArgumentExpansionWithoutOom() throws Exception {
        Path dir = tempFolder.getRoot().toPath().toRealPath();
        Application app = RuntimeEnvironment.getApplication();
        String largePayload = "x".repeat(10_000);

        // Formats fit well under 4096 chars with 0 padding width, yet repeat a 10KB arg 100x (~1MB > budget).
        String[] outputAmplifiers = {
            "%1$s".repeat(100),
            "%1$s%<s".repeat(50)
        };
        for (String amp : outputAmplifiers) {
            ResultConfig outCfg = new ResultConfig();
            outCfg.resultDirectoryPath = dir.toString();
            outCfg.resultSingleFile = true;
            outCfg.resultFileBasename = "amp-out.txt";
            outCfg.resultFileOutputFormat = amp;
            ResultData okData = new ResultData();
            okData.stdout.append(largePayload);
            okData.exitCode = 0;

            Error outErr = ResultSender.sendCommandResultDataToDirectory(app, "Test", "amp-out", outCfg, okData, false);
            assertNotNull("Expected expansion budget error for output format", outErr);
            assertEquals(ResultSenderErrno.ERROR_FORMAT_RESULT_OUTPUT_FAILED_WITH_EXCEPTION.getCode(),
                outErr.getCode().intValue());
        }

        // Error format arg #2 is errmsg; repeating it 100x must also fail cleanly within budget.
        String[] errorAmplifiers = {
            "%2$s".repeat(100),
            "%2$s%<s".repeat(50)
        };
        for (String amp : errorAmplifiers) {
            ResultConfig errCfg = new ResultConfig();
            errCfg.resultDirectoryPath = dir.toString();
            errCfg.resultSingleFile = true;
            errCfg.resultFileBasename = "amp-err.txt";
            errCfg.resultFileErrorFormat = amp;
            ResultData failData = new ResultData();
            failData.setStateFailed(Errno.ERRNO_FAILED.getCode(), largePayload);

            Error errErr = ResultSender.sendCommandResultDataToDirectory(app, "Test", "amp-err", errCfg, failData, false);
            assertNotNull("Expected expansion budget error for error format", errErr);
            assertEquals(ResultSenderErrno.ERROR_FORMAT_RESULT_ERROR_FAILED_WITH_EXCEPTION.getCode(),
                errErr.getCode().intValue());
        }

        // Formatting a large payload once must still succeed cleanly.
        ResultConfig validLargeCfg = new ResultConfig();
        validLargeCfg.resultDirectoryPath = dir.toString();
        validLargeCfg.resultSingleFile = true;
        validLargeCfg.resultFileBasename = "valid-large.txt";
        validLargeCfg.resultFileOutputFormat = "OUT:%1$s";
        ResultData validData = new ResultData();
        validData.stdout.append(largePayload);
        validData.exitCode = 0;
        assertNull(ResultSender.sendCommandResultDataToDirectory(app, "Test", "valid-large", validLargeCfg, validData, false));
        assertEquals("OUT:" + largePayload, Files.readString(dir.resolve("valid-large.txt")));
    }

    // --- S16-6: Combined UTF-16 Binder parcel byte budgeting without splitting surrogate pairs ---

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
        Bundle bundle = broadcasts.get(broadcasts.size() - 1).getBundleExtra("result");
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

    // --- S16-8: ResultData publishes initialized Error and synchronizes reads/formatting ---

    @Test
    public void resultDataConcurrentFailureWritesAndReadsNeverSeeUninitializedErrorOrCme() throws Exception {
        ResultData data = new ResultData();
        AtomicBoolean done = new AtomicBoolean(false);
        CountDownLatch started = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> writer = pool.submit(() -> {
                started.countDown();
                for (int i = 0; i < 500; i++) {
                    assertTrue(data.setStateFailed(Errno.ERRNO_FAILED.getCode(), "err-" + i));
                }
                done.set(true);
            });
            Future<?> reader = pool.submit(() -> {
                try {
                    started.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                while (!done.get()) {
                    boolean failed = data.isStateFailed();
                    int code = data.getErrCode();
                    if (failed) {
                        assertEquals(Errno.ERRNO_FAILED.getCode(), code);
                    }
                    assertNotNull(ResultData.getErrorsListLogString(data));
                    assertNotNull(ResultData.getErrorsListMarkdownString(data));
                    assertNotNull(ResultData.getErrorsListMinimalString(data));
                }
            });
            writer.get(10, TimeUnit.SECONDS);
            reader.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertTrue(data.isStateFailed());
        assertEquals(500, data.errorsList.size());
    }

    // --- S16-9: sendCommandResultData still writes to directory if PendingIntent delivery fails ---

    @Test
    public void sendCommandResultDataStillWritesToDirectoryWhenPendingIntentFails() throws Exception {
        Path dir = tempFolder.getRoot().toPath().toRealPath();
        Application app = RuntimeEnvironment.getApplication();
        PendingIntent pi = PendingIntent.getBroadcast(app, 9, new Intent("com.termux.TEST_PI_FAIL"),
            PendingIntent.FLAG_MUTABLE);

        ResultConfig cfg = new ResultConfig();
        cfg.resultPendingIntent = pi;
        cfg.resultBundleKey = null; // triggers error in sendCommandResultDataWithPendingIntent
        cfg.resultDirectoryPath = dir.toString();

        ResultData data = new ResultData();
        data.stdout.append("delivered-to-dir");
        data.exitCode = 0;

        Error err = ResultSender.sendCommandResultData(app, "Test", "both", cfg, data, false);
        assertNotNull("PendingIntent misconfiguration error should still be returned", err);
        assertEquals("delivered-to-dir", Files.readString(dir.resolve("stdout")));
        assertEquals(String.valueOf(data.getErrCode()), Files.readString(dir.resolve("err")));
    }

    // --- S16-11: ExecutionCommand rejects direct setState(ExecutionState.FAILED) ---

    @Test
    public void executionCommandRejectsDirectFailedTransitionAndRequiresSetStateFailed() {
        ExecutionCommand cmd = new ExecutionCommand(11, "/bin/true", null, null, "/",
            ExecutionCommand.Runner.APP_SHELL.getName(), false);
        assertTrue(cmd.setState(ExecutionState.EXECUTING));

        assertFalse("Direct setState(FAILED) must be rejected", cmd.setState(ExecutionState.FAILED));
        assertFalse("Direct setState(null) must be rejected", cmd.setState(null));
        assertTrue("State must remain EXECUTING after rejected transition", cmd.isExecuting());
        assertFalse(cmd.isStateFailed());

        assertTrue("setStateFailed() must record error and transition to FAILED together",
            cmd.setStateFailed(Errno.ERRNO_FAILED.getCode(), "failure detail"));
        assertTrue(cmd.isStateFailed());
        assertEquals(Errno.ERRNO_FAILED.getCode(), cmd.resultData.getErrCode());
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
