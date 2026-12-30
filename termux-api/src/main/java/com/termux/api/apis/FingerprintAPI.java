package com.termux.api.apis;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.JsonWriter;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.biometric.BiometricManager;
import androidx.biometric.BiometricPrompt;
import androidx.fragment.app.FragmentActivity;

import com.termux.api.util.ResultReturner;
import com.termux.shared.logger.Logger;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static android.content.Intent.FLAG_ACTIVITY_NEW_TASK;
import static androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG;

/** This API allows users to authenticate with the device's biometric sensor. */
public class FingerprintAPI {

    private static final String LOG_TAG = "FingerprintAPI";
    private static final int SENSOR_TIMEOUT = 10_000;
    private static final int MAX_ATTEMPTS = 5;

    private static final String ERROR_NO_HARDWARE = "ERROR_NO_HARDWARE";
    private static final String ERROR_NO_ENROLLED_FINGERPRINTS = "ERROR_NO_ENROLLED_FINGERPRINTS";
    private static final String ERROR_TIMEOUT = "ERROR_TIMEOUT";
    private static final String ERROR_TOO_MANY_FAILED_ATTEMPTS = "ERROR_TOO_MANY_FAILED_ATTEMPTS";
    private static final String ERROR_LOCKOUT = "ERROR_LOCKOUT";
    private static final String ERROR_LOCKOUT_PERMANENT = "ERROR_LOCKOUT_PERMANENT";

    private static final String AUTH_RESULT_SUCCESS = "AUTH_RESULT_SUCCESS";
    private static final String AUTH_RESULT_FAILURE = "AUTH_RESULT_FAILURE";
    private static final String AUTH_RESULT_UNKNOWN = "AUTH_RESULT_UNKNOWN";

    public static void onReceive(final Context context, final Intent intent) {
        Logger.logDebug(LOG_TAG, "onReceive");

        String error = validateFingerprintSensor(context);
        if (error != null) {
            postFingerprintResult(context, intent, AUTH_RESULT_UNKNOWN, 0, List.of(error));
            return;
        }

        Intent fingerprintIntent = new Intent(context, FingerprintActivity.class).addFlags(FLAG_ACTIVITY_NEW_TASK);
        Bundle extras = intent.getExtras();
        if (extras != null) fingerprintIntent.putExtras(extras);
        context.startActivity(fingerprintIntent);
    }

    private static String validateFingerprintSensor(Context context) {
        return switch (BiometricManager.from(context).canAuthenticate(BIOMETRIC_STRONG)) {
            case BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE -> {
                Toast.makeText(context, "No fingerprint scanner found!", Toast.LENGTH_SHORT).show();
                yield ERROR_NO_HARDWARE;
            }
            case BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED -> {
                Toast.makeText(context, "No fingerprints enrolled", Toast.LENGTH_SHORT).show();
                yield ERROR_NO_ENROLLED_FINGERPRINTS;
            }
            case BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE -> "ERROR_HW_UNAVAILABLE";
            case BiometricManager.BIOMETRIC_ERROR_SECURITY_UPDATE_REQUIRED -> "ERROR_SECURITY_UPDATE_REQUIRED";
            case BiometricManager.BIOMETRIC_ERROR_UNSUPPORTED -> "ERROR_UNSUPPORTED";
            default -> null;
        };
    }

    // Matches androidx.biometric.BiometricConstants.ERROR_SENSOR_PRIVACY_ENABLED (library-restricted).
    private static final int BIOMETRIC_ERROR_SENSOR_PRIVACY_ENABLED = 18;

    private static String authenticationError(int code) {
        return switch (code) {
            case BiometricPrompt.ERROR_HW_UNAVAILABLE -> "ERROR_HW_UNAVAILABLE";
            case BiometricPrompt.ERROR_UNABLE_TO_PROCESS -> "ERROR_UNABLE_TO_PROCESS";
            case BiometricPrompt.ERROR_TIMEOUT -> ERROR_TIMEOUT;
            case BiometricPrompt.ERROR_NO_SPACE -> "ERROR_NO_SPACE";
            case BiometricPrompt.ERROR_CANCELED -> "ERROR_CANCELED";
            case BiometricPrompt.ERROR_LOCKOUT -> ERROR_LOCKOUT;
            case BiometricPrompt.ERROR_VENDOR -> "ERROR_VENDOR";
            case BiometricPrompt.ERROR_LOCKOUT_PERMANENT -> ERROR_LOCKOUT_PERMANENT;
            case BiometricPrompt.ERROR_USER_CANCELED -> "ERROR_USER_CANCELED";
            case BiometricPrompt.ERROR_NO_BIOMETRICS -> "ERROR_NO_BIOMETRICS";
            case BiometricPrompt.ERROR_HW_NOT_PRESENT -> "ERROR_HW_NOT_PRESENT";
            case BiometricPrompt.ERROR_NEGATIVE_BUTTON -> "ERROR_NEGATIVE_BUTTON";
            case BiometricPrompt.ERROR_NO_DEVICE_CREDENTIAL -> "ERROR_NO_DEVICE_CREDENTIAL";
            case BiometricPrompt.ERROR_SECURITY_UPDATE_REQUIRED -> "ERROR_SECURITY_UPDATE_REQUIRED";
            case BIOMETRIC_ERROR_SENSOR_PRIVACY_ENABLED -> "ERROR_SENSOR_PRIVACY_ENABLED";
            case BiometricPrompt.ERROR_IDENTITY_CHECK_NOT_ACTIVE -> "ERROR_IDENTITY_CHECK_NOT_ACTIVE";
            case android.hardware.biometrics.BiometricPrompt.BIOMETRIC_ERROR_NOT_ENABLED_FOR_APPS -> "ERROR_NOT_ENABLED_FOR_APPS";
            case BiometricPrompt.ERROR_CONTENT_VIEW_MORE_OPTIONS_BUTTON -> "ERROR_CONTENT_VIEW_MORE_OPTIONS_BUTTON";
            default -> "ERROR_UNKNOWN";
        };
    }

    private static void postFingerprintResult(Context context, Intent intent, String authResult,
            int failedAttempts, List<String> errors) {
        ResultReturner.returnData(context, intent, new ResultReturner.ResultJsonWriter() {
            @Override
            public void writeJson(JsonWriter out) throws Exception {
                out.beginObject();
                out.name("errors").beginArray();
                for (String error : errors) out.value(error);
                out.endArray();
                out.name("failed_attempts").value(failedAttempts);
                out.name("auth_result").value(authResult);
                out.endObject();
            }
        });
    }

    /** Owns the prompt and result for one CLI invocation. */
    public static class FingerprintActivity extends FragmentActivity {

        private final AtomicBoolean resultPosted = new AtomicBoolean();
        private final Object resultLock = new Object();
        private int failedAttempts;

        private final Handler timeoutHandler = new Handler(Looper.getMainLooper());
        private final Runnable timeout = () -> complete(AUTH_RESULT_FAILURE, ERROR_TIMEOUT, true);
        private ExecutorService executor;
        private BiometricPrompt biometricPrompt;

        @Override
        public void onCreate(Bundle savedInstanceState) {
            super.onCreate(savedInstanceState);
            if (savedInstanceState != null) {
                // The original activity owns cancellation and the CLI result.
                finish();
                return;
            }

            try {
                Intent intent = getIntent();
                BiometricPrompt.PromptInfo info = new BiometricPrompt.PromptInfo.Builder()
                    .setTitle(labelOrDefault(intent.getStringExtra("title"), "Authenticate"))
                    .setNegativeButtonText(labelOrDefault(intent.getStringExtra("cancel"), "Cancel"))
                    .setDescription(intent.getStringExtra("description"))
                    .setSubtitle(intent.getStringExtra("subtitle"))
                    .setAllowedAuthenticators(BIOMETRIC_STRONG)
                    .build();

                // AndroidX can submit its final cancellation callback after we shut down.
                executor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
                    new LinkedBlockingQueue<>(), new ThreadPoolExecutor.DiscardPolicy());
                biometricPrompt = new BiometricPrompt(this, executor, new BiometricPrompt.AuthenticationCallback() {
                    @Override
                    public void onAuthenticationError(int errorCode, @NonNull CharSequence message) {
                        if (complete(AUTH_RESULT_FAILURE, authenticationError(errorCode), false)) {
                            Logger.logError(LOG_TAG, message.toString());
                        }
                    }

                    @Override
                    public void onAuthenticationSucceeded(@NonNull BiometricPrompt.AuthenticationResult result) {
                        complete(AUTH_RESULT_SUCCESS, null, false);
                    }

                    @Override
                    public void onAuthenticationFailed() {
                        synchronized (resultLock) {
                            if (!resultPosted.get()) failedAttempts++;
                        }
                    }
                });

                timeoutHandler.postDelayed(timeout, SENSOR_TIMEOUT);
                biometricPrompt.authenticate(info);
            } catch (IllegalArgumentException e) {
                Logger.logStackTraceWithMessage(LOG_TAG, "Invalid fingerprint prompt", e);
                complete(AUTH_RESULT_FAILURE, "ERROR_INVALID_PROMPT", true);
            }
        }

        @Override
        protected void onDestroy() {
            try {
                if (biometricPrompt != null) complete(AUTH_RESULT_FAILURE, null, true);
            } finally {
                super.onDestroy();
            }
        }

        private boolean complete(String authResult, String error, boolean cancel) {
            final int attempts;
            synchronized (resultLock) {
                if (!resultPosted.compareAndSet(false, true)) return false;
                attempts = failedAttempts;
            }
            List<String> errors = error == null ? List.of()
                : attempts >= MAX_ATTEMPTS && (ERROR_LOCKOUT.equals(error) || ERROR_LOCKOUT_PERMANENT.equals(error))
                    ? List.of(error, ERROR_TOO_MANY_FAILED_ATTEMPTS) : List.of(error);

            timeoutHandler.removeCallbacks(timeout);
            try {
                if (cancel && biometricPrompt != null) biometricPrompt.cancelAuthentication();
            } finally {
                if (executor != null) executor.shutdown();
                postFingerprintResult(this, getIntent(), authResult, attempts, errors);
            }
            return true;
        }

        private static String labelOrDefault(String label, String fallback) {
            return label == null || label.isBlank() ? fallback : label;
        }
    }
}
