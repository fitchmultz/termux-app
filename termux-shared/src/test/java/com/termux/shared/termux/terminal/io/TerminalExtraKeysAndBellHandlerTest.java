package com.termux.shared.termux.terminal.io;

import android.app.Application;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.os.VibrationAttributes;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.view.KeyEvent;

import androidx.annotation.NonNull;

import com.termux.shared.termux.extrakeys.ExtraKeyButton;
import com.termux.shared.termux.extrakeys.ExtraKeysConstants;
import com.termux.view.TerminalView;

import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowSystemVibrator;
import org.robolectric.shadows.ShadowView;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = {
    TerminalExtraKeysAndBellHandlerTest.RecordingTerminalViewShadow.class,
    TerminalExtraKeysAndBellHandlerTest.RecordingSystemVibratorShadow.class
})
public class TerminalExtraKeysAndBellHandlerTest {

    @Implements(value = TerminalView.class, isInAndroidSdk = false)
    public static class RecordingTerminalViewShadow extends ShadowView {
        static final List<String> recorded = new ArrayList<>();

        @Implementation
        protected boolean onKeyDown(int keyCode, KeyEvent event) {
            recorded.add("KEY:" + keyCode + ":meta=" + event.getMetaState());
            return true;
        }

        @Implementation
        protected void inputCodePoint(int eventSource, int codePoint, boolean controlDownFromEvent, boolean leftAltDownFromEvent) {
            recorded.add("CP:" + new String(Character.toChars(codePoint))
                + ":ctrl=" + controlDownFromEvent + ":alt=" + leftAltDownFromEvent);
        }
    }

    @Implements(className = "android.os.SystemVibrator")
    public static class RecordingSystemVibratorShadow extends ShadowSystemVibrator {
        static final List<VibrationEffect> effects = new ArrayList<>();
        static final List<VibrationAttributes> attributes = new ArrayList<>();

        @Implementation
        protected void vibrate(int uid, String opPkg, VibrationEffect effect, String reason, VibrationAttributes attrs) {
            effects.add(effect);
            attributes.add(attrs);
        }
    }

    private static final class RejectingHandler extends Handler {
        boolean rejectPost;

        RejectingHandler(Looper looper) {
            super(looper);
        }

        @Override
        public boolean sendMessageAtTime(@NonNull Message msg, long uptimeMillis) {
            if (rejectPost) return false;
            return super.sendMessageAtTime(msg, uptimeMillis);
        }
    }

    @Before
    public void setUp() {
        RecordingTerminalViewShadow.recorded.clear();
        RecordingSystemVibratorShadow.effects.clear();
        RecordingSystemVibratorShadow.attributes.clear();
    }

    @Test
    public void macroDispatchesConsecutiveSpacesAndMultiWordAliasesWithoutResettingModifiers() throws JSONException {
        TerminalView terminalView = new TerminalView(RuntimeEnvironment.getApplication(), null);
        TerminalExtraKeys extraKeys = new TerminalExtraKeys(terminalView);

        ExtraKeyButton ctrlV = new ExtraKeyButton(
            new JSONObject("{\"macro\":\"CTRL  v\"}"),
            ExtraKeysConstants.EXTRA_KEY_DISPLAY_MAPS.DEFAULT_CHAR_DISPLAY,
            ExtraKeysConstants.CONTROL_CHARS_ALIASES);
        extraKeys.onExtraKeyButtonClick(null, ctrlV, null);
        assertEquals(List.of("CP:v:ctrl=true:alt=false"), RecordingTerminalViewShadow.recorded);

        RecordingTerminalViewShadow.recorded.clear();
        ExtraKeyButton ctrlPageUp = new ExtraKeyButton(
            new JSONObject("{\"macro\":\"CTRL PAGE UP\"}"),
            ExtraKeysConstants.EXTRA_KEY_DISPLAY_MAPS.DEFAULT_CHAR_DISPLAY,
            ExtraKeysConstants.CONTROL_CHARS_ALIASES);
        extraKeys.onExtraKeyButtonClick(null, ctrlPageUp, null);
        assertEquals(1, RecordingTerminalViewShadow.recorded.size());
        int expectedMeta = KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_LEFT_ON;
        assertEquals("KEY:" + KeyEvent.KEYCODE_PAGE_UP + ":meta=" + expectedMeta,
            RecordingTerminalViewShadow.recorded.get(0));
    }

    @Test
    public void literalCodePointsHonorShiftDown() throws JSONException {
        TerminalView terminalView = new TerminalView(RuntimeEnvironment.getApplication(), null);
        TerminalExtraKeys extraKeys = new TerminalExtraKeys(terminalView);

        ExtraKeyButton shiftA = new ExtraKeyButton(
            new JSONObject("{\"macro\":\"SHIFT a\"}"),
            ExtraKeysConstants.EXTRA_KEY_DISPLAY_MAPS.DEFAULT_CHAR_DISPLAY,
            ExtraKeysConstants.CONTROL_CHARS_ALIASES);
        extraKeys.onExtraKeyButtonClick(null, shiftA, null);

        ExtraKeyButton altShiftZ = new ExtraKeyButton(
            new JSONObject("{\"macro\":\"ALT SHIFT z\"}"),
            ExtraKeysConstants.EXTRA_KEY_DISPLAY_MAPS.DEFAULT_CHAR_DISPLAY,
            ExtraKeysConstants.CONTROL_CHARS_ALIASES);
        extraKeys.onExtraKeyButtonClick(null, altShiftZ, null);

        ExtraKeyButton plainA = new ExtraKeyButton(
            new JSONObject("{\"key\":\"a\"}"),
            ExtraKeysConstants.EXTRA_KEY_DISPLAY_MAPS.DEFAULT_CHAR_DISPLAY,
            ExtraKeysConstants.CONTROL_CHARS_ALIASES);
        extraKeys.onExtraKeyButtonClick(null, plainA, null);

        assertEquals(List.of(
            "CP:A:ctrl=false:alt=false",
            "CP:Z:ctrl=false:alt=true",
            "CP:a:ctrl=false:alt=false"
        ), RecordingTerminalViewShadow.recorded);
    }

    @Test
    public void bellHandlerCancelPendingEnabledCheckPostFailureAndAttributes() {
        VibratorManager manager = RuntimeEnvironment.getApplication().getSystemService(VibratorManager.class);
        Vibrator vibrator = manager.getDefaultVibrator();
        assertNotNull(vibrator);

        RejectingHandler handler = new RejectingHandler(Looper.getMainLooper());
        AtomicBoolean enabled = new AtomicBoolean(true);
        BellHandler bell = new BellHandler(vibrator, handler, enabled::get);

        // Immediate bell vibrates with explicit USAGE_TOUCH attributes.
        bell.doBell();
        assertEquals(1, RecordingSystemVibratorShadow.effects.size());
        assertNotNull(RecordingSystemVibratorShadow.attributes.get(0));
        assertEquals(VibrationAttributes.USAGE_TOUCH, RecordingSystemVibratorShadow.attributes.get(0).getUsage());

        // Second bell inside MIN_PAUSE schedules a coalesced follow-up; cancelPending() stops it.
        bell.doBell();
        bell.cancelPending();
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(300, TimeUnit.MILLISECONDS);
        assertEquals(1, RecordingSystemVibratorShadow.effects.size());

        // Disabled check suppresses both immediate and already-scheduled coalesced vibrations.
        bell.doBell();
        assertEquals(2, RecordingSystemVibratorShadow.effects.size());
        bell.doBell(); // schedules follow-up
        enabled.set(false);
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(300, TimeUnit.MILLISECONDS);
        assertEquals(2, RecordingSystemVibratorShadow.effects.size());

        bell.doBell(); // still disabled
        assertEquals(2, RecordingSystemVibratorShadow.effects.size());
        enabled.set(true);

        // Failed postDelayed must NOT stick bellPosted=true.
        bell.doBell(); // immediate (#3)
        assertEquals(3, RecordingSystemVibratorShadow.effects.size());
        handler.rejectPost = true;
        bell.doBell(); // postDelayed returns false
        handler.rejectPost = false;
        bell.doBell(); // retries scheduling because bellPosted was not stuck true
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(300, TimeUnit.MILLISECONDS);
        assertEquals(4, RecordingSystemVibratorShadow.effects.size());
    }

    @Test
    public void bellHandlerInstanceFieldIsVolatile() throws NoSuchFieldException {
        Field instanceField = BellHandler.class.getDeclaredField("instance");
        assertTrue("BellHandler.instance must be volatile for safe DCL",
            Modifier.isVolatile(instanceField.getModifiers()));
    }
}
