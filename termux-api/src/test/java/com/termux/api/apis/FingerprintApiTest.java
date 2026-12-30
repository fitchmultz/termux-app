package com.termux.api.apis;

import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Looper;

import androidx.biometric.BiometricManager;
import androidx.biometric.BiometricPrompt;
import androidx.fragment.app.FragmentActivity;

import com.termux.api.util.ResultReturner;

import org.json.JSONObject;
import org.junit.After;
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
import org.robolectric.shadows.ShadowToast;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, instrumentedPackages = "androidx.biometric",
    shadows = {FingerprintApiTest.CommandIO.class, FingerprintApiTest.Prompt.class, FingerprintApiTest.Sensor.class})
public class FingerprintApiTest {
    private final Application app = RuntimeEnvironment.getApplication();

    @After public void reset() {
        Prompt.prompts.clear();
        CommandIO.replies.clear();
        Sensor.status = BiometricManager.BIOMETRIC_SUCCESS;
        Sensor.authenticators = 0;
    }

    @Test public void timeoutAndCanceledCallbackSendExactlyOneResult() throws Exception {
        try (var activity = activity(request("timeout"))) {
            assertNotNull(activity.get());
            Prompt prompt = Prompt.prompts.getLast();
            prompt.callback.onAuthenticationFailed();
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10));
            // Cancellation may be delivered after shutdown by AndroidX; it must safely be ignored.
            prompt.executor.execute(() -> prompt.callback.onAuthenticationError(BiometricPrompt.ERROR_CANCELED, "Canceled"));
            assertTrue(((ExecutorService) prompt.executor).awaitTermination(2, TimeUnit.SECONDS));
            assertEquals(1, prompt.cancels);
            assertEquals(1, CommandIO.replies.size());
            JSONObject result = CommandIO.json(0);
            assertEquals("ERROR_TIMEOUT", result.getJSONArray("errors").getString(0));
            assertEquals(1, result.getInt("failed_attempts"));
        }
    }

    @Test public void successStopsExecutorAndRemovesTimeoutWithoutCancelingPrompt() throws Exception {
        try (var activity = activity(request("success"))) {
            assertNotNull(activity.get());
            Prompt prompt = Prompt.prompts.getLast();
            prompt.callback.onAuthenticationSucceeded(Shadow.newInstanceOf(BiometricPrompt.AuthenticationResult.class));
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10));
            assertEquals(1, CommandIO.replies.size());
            assertEquals("AUTH_RESULT_SUCCESS", CommandIO.json(0).getString("auth_result"));
            assertEquals(0, prompt.cancels);
            assertTrue(((ExecutorService) prompt.executor).isShutdown());
        }
    }

    @Test public void simultaneousRequestsKeepFailuresSeparateAndCancelTheirTimers() throws Exception {
        try (var first = activity(request("first")); var second = activity(request("second"))) {
            assertNotNull(first.get());
            assertNotNull(second.get());
            Prompt firstPrompt = Prompt.prompts.getFirst();
            Prompt secondPrompt = Prompt.prompts.getLast();
            for (int i = 0; i < 5; i++) firstPrompt.callback.onAuthenticationFailed();
            CountDownLatch done = new CountDownLatch(1);
            firstPrompt.executor.execute(() -> {
                firstPrompt.callback.onAuthenticationError(BiometricPrompt.ERROR_LOCKOUT_PERMANENT, "Locked");
                done.countDown();
            });
            assertTrue(done.await(2, TimeUnit.SECONDS));
            secondPrompt.callback.onAuthenticationError(BiometricPrompt.ERROR_USER_CANCELED, "Canceled");
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10));
            assertEquals(2, CommandIO.replies.size());
            assertEquals("first", CommandIO.replies.getFirst().socket());
            assertEquals("second", CommandIO.replies.getLast().socket());
            assertEquals(5, CommandIO.json(0).getInt("failed_attempts"));
            assertEquals("ERROR_LOCKOUT_PERMANENT", CommandIO.json(0).getJSONArray("errors").getString(0));
            assertEquals("ERROR_TOO_MANY_FAILED_ATTEMPTS", CommandIO.json(0).getJSONArray("errors").getString(1));
            assertEquals(0, CommandIO.json(1).getInt("failed_attempts"));
            assertEquals("ERROR_USER_CANCELED", CommandIO.json(1).getJSONArray("errors").getString(0));
            assertEquals(0, firstPrompt.cancels);
            assertEquals(0, secondPrompt.cancels);
            assertTrue(((ExecutorService) firstPrompt.executor).isShutdown());
            assertTrue(((ExecutorService) secondPrompt.executor).isShutdown());
        }
    }

    @Test public void blankLabelsUseDefaultsAndRecreationDoesNotAuthenticateAgain() throws Exception {
        Intent intent = request("recreate").putExtra("title", "  \n ").putExtra("cancel", (String) null);
        try (var activity = activity(intent)) {
            Prompt original = Prompt.prompts.getFirst();
            assertEquals("Authenticate", original.info.getTitle());
            assertEquals("Cancel", original.info.getNegativeButtonText());
            assertEquals(BiometricManager.Authenticators.BIOMETRIC_STRONG, original.info.getAllowedAuthenticators());
            activity.recreate();
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10));
            assertEquals(1, Prompt.prompts.size());
            assertEquals(1, original.cancels);
            assertTrue(((ExecutorService) original.executor).isShutdown());
            assertEquals(1, CommandIO.replies.size());
            assertEquals("AUTH_RESULT_FAILURE", CommandIO.json(0).getString("auth_result"));
        }
    }

    @Test public void noHardwareSendsOnlyHardwareErrorAndQueriesStrongAuthentication() throws Exception {
        Sensor.status = BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE;
        FingerprintAPI.onReceive(app, request("no-reader"));
        assertEquals(BiometricManager.Authenticators.BIOMETRIC_STRONG, Sensor.authenticators);
        assertEquals(1, CommandIO.replies.size());
        var errors = CommandIO.json(0).getJSONArray("errors");
        assertEquals(1, errors.length());
        assertEquals("ERROR_NO_HARDWARE", errors.getString(0));
        assertNull(shadowOf(app).getNextStartedActivity());
        assertEquals("No fingerprint scanner found!", ShadowToast.getTextOfLatestToast());
    }

    @Test public void receiverWithoutExtrasStartsWhenStrongAuthenticatorIsAvailable() {
        FingerprintAPI.onReceive(app, new Intent());
        assertEquals(FingerprintAPI.FingerprintActivity.class.getName(),
            shadowOf(app).getNextStartedActivity().getComponent().getClassName());
    }

    @Test public void unsupportedStrongAuthenticatorReturnsErrorWithoutLaunchingPrompt() throws Exception {
        Sensor.status = BiometricManager.BIOMETRIC_ERROR_UNSUPPORTED;
        FingerprintAPI.onReceive(app, request("unsupported"));

        assertNull(shadowOf(app).getNextStartedActivity());
        assertEquals("unsupported", CommandIO.replies.getFirst().socket());
        assertEquals("AUTH_RESULT_UNKNOWN", CommandIO.json(0).getString("auth_result"));
        assertEquals("ERROR_UNSUPPORTED", CommandIO.json(0).getJSONArray("errors").getString(0));
    }

    @Test public void authenticationErrorsReturnDistinctCodes() throws Exception {
        record ErrorCase(int code, String status) {}
        for (ErrorCase error : List.of(
                new ErrorCase(BiometricPrompt.ERROR_TIMEOUT, "ERROR_TIMEOUT"),
                new ErrorCase(BiometricPrompt.ERROR_UNABLE_TO_PROCESS, "ERROR_UNABLE_TO_PROCESS"),
                new ErrorCase(BiometricPrompt.ERROR_HW_UNAVAILABLE, "ERROR_HW_UNAVAILABLE"),
                new ErrorCase(BiometricPrompt.ERROR_NO_SPACE, "ERROR_NO_SPACE"),
                new ErrorCase(BiometricPrompt.ERROR_VENDOR, "ERROR_VENDOR"),
                new ErrorCase(BiometricPrompt.ERROR_CANCELED, "ERROR_CANCELED"),
                new ErrorCase(BiometricPrompt.ERROR_SECURITY_UPDATE_REQUIRED, "ERROR_SECURITY_UPDATE_REQUIRED"),
                new ErrorCase(BiometricPrompt.ERROR_LOCKOUT, "ERROR_LOCKOUT"),
                new ErrorCase(BiometricPrompt.ERROR_NEGATIVE_BUTTON, "ERROR_NEGATIVE_BUTTON"))) {
            try (var activity = activity(request(error.status()))) {
                assertNotNull(activity.get());
                Prompt.prompts.getLast().callback.onAuthenticationError(error.code(), "Localized framework message");
                JSONObject result = CommandIO.json(CommandIO.replies.size() - 1);
                assertEquals("AUTH_RESULT_FAILURE", result.getString("auth_result"));
                assertEquals(1, result.getJSONArray("errors").length());
                assertEquals(error.status(), result.getJSONArray("errors").getString(0));
            }
        }
    }

    private static Intent request(String socket) {
        return new Intent().putExtra("socket_output", socket);
    }

    private static ActivityController<FingerprintAPI.FingerprintActivity> activity(Intent intent) {
        return Robolectric.buildActivity(FingerprintAPI.FingerprintActivity.class, intent).setup();
    }

    @Implements(value = BiometricManager.class, isInAndroidSdk = false)
    public static class Sensor {
        static int status = BiometricManager.BIOMETRIC_SUCCESS;
        static int authenticators;

        @Implementation protected int canAuthenticate(int requestedAuthenticators) {
            authenticators = requestedAuthenticators;
            return status;
        }
    }

    @Implements(value = BiometricPrompt.class, isInAndroidSdk = false)
    public static class Prompt {
        static final List<Prompt> prompts = new CopyOnWriteArrayList<>();
        BiometricPrompt.AuthenticationCallback callback;
        Executor executor;
        BiometricPrompt.PromptInfo info;
        int cancels;

        @Implementation protected void __constructor__(FragmentActivity activity, Executor executor,
                BiometricPrompt.AuthenticationCallback callback) {
            this.executor = executor;
            this.callback = callback;
            prompts.add(this);
        }

        @Implementation protected void authenticate(BiometricPrompt.PromptInfo info) { this.info = info; }

        @Implementation protected void cancelAuthentication() {
            cancels++;
            callback.onAuthenticationError(BiometricPrompt.ERROR_CANCELED, "Canceled");
        }
    }

    @Implements(value = ResultReturner.class, isInAndroidSdk = false)
    public static class CommandIO {
        record Reply(String socket, String json) {}
        static final List<Reply> replies = new CopyOnWriteArrayList<>();

        static JSONObject json(int index) throws Exception { return new JSONObject(replies.get(index).json()); }

        @Implementation protected static void returnData(BroadcastReceiver receiver, Context context, Intent intent,
                ResultReturner.ResultWriter writer, Runnable onFinished) throws Exception {
            StringWriter output = new StringWriter();
            writer.writeResult(new PrintWriter(output));
            replies.add(new Reply(intent.getStringExtra("socket_output"), output.toString()));
            if (onFinished != null) onFinished.run();
        }
    }
}
