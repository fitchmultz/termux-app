package com.termux.api.apis;

import android.Manifest;
import android.app.AlertDialog;
import android.app.Application;
import android.app.Dialog;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.content.res.Configuration;
import android.os.Bundle;
import android.os.Looper;
import android.speech.RecognitionService;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;

import com.termux.api.apis.DialogAPI.DialogActivity;
import com.termux.api.apis.TermuxApiLifecycleTest.SyncResultReturner;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowSpeechRecognizer;
import org.robolectric.util.ReflectionHelpers;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = SyncResultReturner.class)
public class DialogApiTest {
    @After public void clearResults() {
        SyncResultReturner.reset();
    }

    @Test public void radioSelectionDoesNotLeakIndexIntoNextDialog() throws Exception {
        try (var controller = open(request("radio").putExtra("input_values", "one,two"))) {
            var method = (DialogActivity.RadioInputMethod) input(controller);
            method.radioGroup.check(1);
            ((AlertDialog) method.getDialog()).getButton(Dialog.BUTTON_POSITIVE).performClick();
            idle();
            assertEquals(1, result(0).getInt("index"));
            assertEquals("two", result(0).getString("text"));
        }
        try (var controller = open(request("text"))) {
            ((AlertDialog) input(controller).getDialog()).getButton(Dialog.BUTTON_NEGATIVE).performClick();
            idle();
            assertEquals(Dialog.BUTTON_NEGATIVE, result(1).getInt("code"));
            assertFalse(result(1).has("index"));
        }
    }

    @Test public void foldChangeKeepsDialogAndPickerActivities() throws Exception {
        Application application = RuntimeEnvironment.getApplication();
        int changes = ActivityInfo.CONFIG_ORIENTATION | ActivityInfo.CONFIG_SCREEN_SIZE
                | ActivityInfo.CONFIG_SCREEN_LAYOUT | ActivityInfo.CONFIG_SMALLEST_SCREEN_SIZE
                | ActivityInfo.CONFIG_KEYBOARD | ActivityInfo.CONFIG_KEYBOARD_HIDDEN
                | ActivityInfo.CONFIG_UI_MODE | ActivityInfo.CONFIG_DENSITY | ActivityInfo.CONFIG_FONT_SCALE;
        for (Class<?> activity : List.of(DialogActivity.class, SAFAPI.SAFActivity.class,
                StorageGetAPI.StorageActivity.class)) {
            ActivityInfo info = application.getPackageManager().getActivityInfo(new ComponentName(application, activity), 0);
            assertEquals(activity.getName(), changes, info.configChanges & changes);
        }

        try (var controller = open(request("text"))) {
            DialogActivity activity = controller.get();
            var method = (DialogActivity.TextInputMethod) input(controller);
            method.widgetView.setText("in progress");
            Configuration folded = new Configuration(activity.getResources().getConfiguration());
            folded.screenWidthDp += 200;
            controller.configurationChange(folded);
            assertSame(activity, controller.get());
            assertEquals("in progress", method.widgetView.getText().toString());
            assertTrue(SyncResultReturner.outputs.isEmpty());
        }
    }

    @Test public void unhandledConfigurationChangeDismissesOldDialogWithoutPostingFromOldActivity() throws Exception {
        try (var controller = open(request("text"))) {
            DialogActivity original = controller.get();
            Dialog dialog = input(controller).getDialog();
            assertTrue(dialog.isShowing());

            Configuration changed = new Configuration(original.getResources().getConfiguration());
            changed.setLocale(Locale.FRANCE);
            controller.configurationChange(changed);
            idle();

            assertFalse("The old activity must release its dialog window", dialog.isShowing());
            assertFalse("Dismissing the old dialog must not call onBackPressed()", original.isFinishing());
            DialogActivity replacement = controller.get();
            assertNotSame(original, replacement);
            assertTrue(replacement.isFinishing());
            assertNull(input(controller));
            assertEquals(1, SyncResultReturner.outputs.size());
            assertEquals(Dialog.BUTTON_NEGATIVE, result(0).getInt("code"));
        }
        assertEquals(1, SyncResultReturner.outputs.size());
    }

    @Test public void recreatedSheetFinishesWithoutRestoredFragmentCallback() throws Exception {
        try (var controller = open(request("sheet").putExtra("input_values", "one,two"))) {
            idle();
            DialogActivity original = controller.get();
            assertNotNull(original.getSupportFragmentManager().findFragmentByTag("BOTTOM_SHEET"));
            Configuration changed = new Configuration(original.getResources().getConfiguration());
            changed.setLocale(Locale.FRANCE);
            controller.configurationChange(changed);
            idle();

            DialogActivity replacement = controller.get();
            assertNotSame(original, replacement);
            assertTrue(replacement.isFinishing());
            assertNull(replacement.getSupportFragmentManager().findFragmentByTag("BOTTOM_SHEET"));
            assertEquals(1, SyncResultReturner.outputs.size());
            assertEquals(Dialog.BUTTON_NEGATIVE, result(0).getInt("code"));
        }
    }

    @Test public void speechWithoutPermissionNeverStartsRecognizer() throws Exception {
        installSpeechService();
        try (var controller = open(request("speech"))) {
            assertTrue(controller.get().isFinishing());
            assertNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer());
            assertTrue(result(0).getString("error").contains(Manifest.permission.RECORD_AUDIO));
        }
        assertEquals(1, SyncResultReturner.outputs.size());
    }

    @Test public void speechWithoutRecognitionServiceReturnsError() throws Exception {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.RECORD_AUDIO);
        try (var controller = open(request("speech"))) {
            assertTrue(controller.get().isFinishing());
            assertNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer());
            assertTrue(result(0).getString("error").contains("No voice recognition"));
        }
    }

    @Test public void speechResultDestroysRecognizerAndReportsOnce() throws Exception {
        enableSpeech();
        try (var controller = open(request("speech"))) {
            var recognizer = shadowOf(ShadowSpeechRecognizer.getLatestSpeechRecognizer());
            Bundle spoken = new Bundle();
            spoken.putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, new ArrayList<>(List.of("hello")));
            recognizer.triggerOnResults(spoken);
            idle();
            assertTrue(recognizer.isDestroyed());
            assertTrue(controller.get().isFinishing());
            assertEquals("hello", result(0).getString("text"));
        }
        assertEquals(1, SyncResultReturner.outputs.size());
    }

    @Test public void speechErrorDestroysRecognizer() throws Exception {
        enableSpeech();
        try (var controller = open(request("speech"))) {
            var recognizer = shadowOf(ShadowSpeechRecognizer.getLatestSpeechRecognizer());
            recognizer.triggerOnError(SpeechRecognizer.ERROR_AUDIO);
            idle();
            assertTrue(recognizer.isDestroyed());
            assertEquals("ERROR_AUDIO", result(0).getString("error"));
        }
    }

    @Test public void speechDismissalDestroysRecognizerAndCancelsRequest() throws Exception {
        enableSpeech();
        try (var controller = open(request("speech"))) {
            var recognizer = shadowOf(ShadowSpeechRecognizer.getLatestSpeechRecognizer());
            input(controller).getDialog().dismiss();
            idle();
            assertTrue(recognizer.isDestroyed());
            assertEquals(Dialog.BUTTON_NEGATIVE, result(0).getInt("code"));
        }
        assertEquals(1, SyncResultReturner.outputs.size());
    }

    @Test public void speechActivityDestructionClosesOpenDialogAndRecognizer() {
        enableSpeech();
        var controller = open(request("speech"));
        var recognizer = shadowOf(ShadowSpeechRecognizer.getLatestSpeechRecognizer());
        controller.close();
        idle();
        assertTrue(recognizer.isDestroyed());
        assertEquals(1, SyncResultReturner.outputs.size());
    }

    @Test public void malformedCounterRangeReturnsAnErrorWithoutShowingADialog() throws Exception {
        for (int[] range : new int[][] { null, { 1, 2 } }) {
            try (var controller = open(request("counter").putExtra("input_range", range))) {
                assertTrue(controller.get().isFinishing());
                assertNull(input(controller).getDialog());
                assertTrue(result(0).getString("error").contains("Invalid range"));
            }
            assertEquals(1, SyncResultReturner.outputs.size());
            SyncResultReturner.reset();
        }
    }

    @Test public void emptySpinnerCanBeSubmitted() throws Exception {
        try (var controller = open(request("spinner").putExtra("input_values", (String) null))) {
            ((AlertDialog) input(controller).getDialog()).getButton(Dialog.BUTTON_POSITIVE).performClick();
            idle();
            assertEquals(Dialog.BUTTON_POSITIVE, result(0).getInt("code"));
            assertEquals("", result(0).getString("text"));
            assertFalse(result(0).has("index"));
        }
    }

    @Test public void requestWithoutExtrasFinishesWithUnknownMethodError() throws Exception {
        Application application = RuntimeEnvironment.getApplication();
        DialogAPI.onReceive(application, new Intent());
        Intent launch = shadowOf(application).getNextStartedActivity();
        try (var controller = open(launch)) {
            assertTrue(controller.get().isFinishing());
            assertTrue(result(0).getString("error").contains("Unknown Input Method"));
        }
        assertEquals(1, SyncResultReturner.outputs.size());
    }

    private static void enableSpeech() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.RECORD_AUDIO);
        installSpeechService();
    }

    private static void installSpeechService() {
        var packageManager = shadowOf(RuntimeEnvironment.getApplication().getPackageManager());
        ResolveInfo service = new ResolveInfo();
        service.serviceInfo = new ServiceInfo();
        service.serviceInfo.packageName = "com.example.recognizer";
        service.serviceInfo.name = "com.example.recognizer.RecognizerService";
        packageManager.addResolveInfoForIntent(new Intent(RecognitionService.SERVICE_INTERFACE), service);
        ResolveInfo activity = new ResolveInfo();
        activity.activityInfo = new ActivityInfo();
        activity.activityInfo.packageName = "com.example.recognizer";
        activity.activityInfo.name = "com.example.recognizer.RecognizerActivity";
        packageManager.addResolveInfoForIntent(new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH), activity);
    }

    private static Intent request(String inputMethod) {
        return new Intent().putExtra("input_method", inputMethod);
    }

    private static ActivityController<DialogActivity> open(Intent intent) {
        return Robolectric.buildActivity(DialogActivity.class, intent).setup();
    }

    private static DialogActivity.InputMethod input(ActivityController<DialogActivity> controller) {
        return ReflectionHelpers.getField(controller.get(), "mInputMethod");
    }

    private static JSONObject result(int index) throws Exception {
        return new JSONObject(SyncResultReturner.outputs.get(index));
    }

    private static void idle() {
        shadowOf(Looper.getMainLooper()).idle();
    }
}
