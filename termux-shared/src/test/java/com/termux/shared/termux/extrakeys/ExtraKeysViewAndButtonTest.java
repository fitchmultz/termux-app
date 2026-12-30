package com.termux.shared.termux.extrakeys;

import android.app.Application;
import android.content.Context;
import android.os.Looper;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.internal.ThemeEnforcement;

import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = {
    ExtraKeysViewAndButtonTest.NoOpThemeEnforcementShadow.class
})
public class ExtraKeysViewAndButtonTest {

    /** Library unit tests do not merge Material theme resources required by ThemeEnforcement. */
    @Implements(value = ThemeEnforcement.class, isInAndroidSdk = false)
    public static class NoOpThemeEnforcementShadow {
        @Implementation
        protected static void checkCompatibleTheme(Context context, AttributeSet set, int defStyleAttr, int defStyleRes) {
        }

        @Implementation
        protected static void checkTextAppearance(Context context, AttributeSet set, int[] attrs,
                                                  int defStyleAttr, int defStyleRes, int... textAppearanceResIndices) {
        }
    }

    private static Context testContext() {
        return RuntimeEnvironment.getApplication();
    }

    private static ExtraKeysView createView(String json, List<String> clickedKeys) throws JSONException {
        ExtraKeysView view = new ExtraKeysView(testContext(), null);
        view.setLongPressTimeout(400);
        view.setLongPressRepeatDelay(80);
        view.setExtraKeysViewClient(new ExtraKeysView.IExtraKeysView() {
            @Override
            public void onExtraKeyButtonClick(View v, ExtraKeyButton buttonInfo, MaterialButton button) {
                clickedKeys.add(buttonInfo.getKey());
            }

            @Override
            public boolean performExtraKeyButtonHapticFeedback(View v, ExtraKeyButton buttonInfo, MaterialButton button) {
                return true;
            }
        });
        ExtraKeysInfo info = new ExtraKeysInfo(json, "default", ExtraKeysConstants.CONTROL_CHARS_ALIASES);
        view.reload(info);
        for (int i = 0; i < view.getChildCount(); i++) {
            View child = view.getChildAt(i);
            child.measure(View.MeasureSpec.makeMeasureSpec(100, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(60, View.MeasureSpec.EXACTLY));
            child.layout(i * 100, 0, (i + 1) * 100, 60);
        }
        return view;
    }

    private static MotionEvent pointerEvent(long downTime, long eventTime, int action, int pointerId, float x, float y) {
        MotionEvent.PointerProperties props = new MotionEvent.PointerProperties();
        props.id = pointerId;
        props.toolType = MotionEvent.TOOL_TYPE_FINGER;
        MotionEvent.PointerCoords coords = new MotionEvent.PointerCoords();
        coords.x = x;
        coords.y = y;
        coords.pressure = 1f;
        coords.size = 1f;
        return MotionEvent.obtain(downTime, eventTime, action, 1,
            new MotionEvent.PointerProperties[]{props},
            new MotionEvent.PointerCoords[]{coords},
            0, 0, 1f, 1f, 0, 0, 0, 0);
    }

    @Test
    public void setLongPressRepeatDelayValidatesIncomingParameter() {
        ExtraKeysView view = new ExtraKeysView(testContext(), null);
        assertEquals(ExtraKeysView.DEFAULT_LONG_PRESS_REPEAT_DELAY, view.getLongPressRepeatDelay());

        view.setLongPressRepeatDelay(25);
        assertEquals(25, view.getLongPressRepeatDelay());

        // Out-of-range values must fall back to default even when previous value was valid.
        view.setLongPressRepeatDelay(ExtraKeysView.MIN_LONG_PRESS__REPEAT_DELAY - 1);
        assertEquals(ExtraKeysView.DEFAULT_LONG_PRESS_REPEAT_DELAY, view.getLongPressRepeatDelay());

        view.setLongPressRepeatDelay(ExtraKeysView.MAX_LONG_PRESS__REPEAT_DELAY + 1);
        assertEquals(ExtraKeysView.DEFAULT_LONG_PRESS_REPEAT_DELAY, view.getLongPressRepeatDelay());

        // Subsequent valid values must be accepted.
        view.setLongPressRepeatDelay(ExtraKeysView.MIN_LONG_PRESS__REPEAT_DELAY);
        assertEquals(ExtraKeysView.MIN_LONG_PRESS__REPEAT_DELAY, view.getLongPressRepeatDelay());

        view.setLongPressRepeatDelay(ExtraKeysView.MAX_LONG_PRESS__REPEAT_DELAY);
        assertEquals(ExtraKeysView.MAX_LONG_PRESS__REPEAT_DELAY, view.getLongPressRepeatDelay());
    }

    @Test
    public void twoFingerChordKeepsHoldTimerAndClickIndependent() throws JSONException {
        List<String> clicks = new ArrayList<>();
        ExtraKeysView view = createView("[[\"CTRL\", \"LEFT\"]]", clicks);
        View ctrlButton = view.getChildAt(0);
        View leftButton = view.getChildAt(1);

        long t0 = SystemClock.uptimeMillis();
        // Finger 0 presses and holds CTRL.
        MotionEvent ctrlDown = pointerEvent(t0, t0, MotionEvent.ACTION_DOWN, 0, 20f, 20f);
        ctrlButton.dispatchTouchEvent(ctrlDown);
        ctrlDown.recycle();

        // While CTRL is held, finger 1 taps LEFT.
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS);
        long t1 = SystemClock.uptimeMillis();
        MotionEvent leftDown = pointerEvent(t1, t1, MotionEvent.ACTION_DOWN, 1, 20f, 20f);
        leftButton.dispatchTouchEvent(leftDown);
        leftDown.recycle();

        Shadows.shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS);
        long t2 = SystemClock.uptimeMillis();
        MotionEvent leftUp = pointerEvent(t1, t2, MotionEvent.ACTION_UP, 1, 20f, 20f);
        leftButton.dispatchTouchEvent(leftUp);
        leftUp.recycle();

        assertEquals(List.of("LEFT"), clicks);

        // CTRL's long-hold timer must still complete at 400ms total despite LEFT's tap.
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(300, TimeUnit.MILLISECONDS);
        assertEquals(Boolean.TRUE, view.readSpecialButton(SpecialButton.CTRL, true));
        // Locked special button remains active after an auto-release read.
        assertEquals(Boolean.TRUE, view.readSpecialButton(SpecialButton.CTRL, true));

        // Releasing CTRL after long-hold must not toggle it off.
        long t3 = SystemClock.uptimeMillis();
        MotionEvent ctrlUp = pointerEvent(t0, t3, MotionEvent.ACTION_UP, 0, 20f, 20f);
        ctrlButton.dispatchTouchEvent(ctrlUp);
        ctrlUp.recycle();
        assertEquals(Boolean.TRUE, view.readSpecialButton(SpecialButton.CTRL, true));
    }

    @Test
    public void longPressHandledFlagResetsOnUpCancelReloadAndDetach() throws JSONException {
        List<String> clicks = new ArrayList<>();
        ExtraKeysView view = createView("[[\"CTRL\", \"LEFT\"]]", clicks);
        View ctrlButton = view.getChildAt(0);
        View leftButton = view.getChildAt(1);

        // Long-press CTRL until locked, then release.
        long t0 = SystemClock.uptimeMillis();
        MotionEvent down = pointerEvent(t0, t0, MotionEvent.ACTION_DOWN, 0, 20f, 20f);
        ctrlButton.dispatchTouchEvent(down);
        down.recycle();
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(450, TimeUnit.MILLISECONDS);
        assertEquals(Boolean.TRUE, view.readSpecialButton(SpecialButton.CTRL, true));

        MotionEvent up = pointerEvent(t0, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, 0, 20f, 20f);
        ctrlButton.dispatchTouchEvent(up);
        up.recycle();

        // TalkBack / accessibility performClick() without a prior touch must still toggle CTRL off.
        assertTrue(ctrlButton.performClick());
        assertEquals(Boolean.FALSE, view.readSpecialButton(SpecialButton.CTRL, false));

        // Long-press repetitive LEFT until it repeats, then cancel via ACTION_CANCEL.
        long t1 = SystemClock.uptimeMillis();
        MotionEvent leftDown = pointerEvent(t1, t1, MotionEvent.ACTION_DOWN, 0, 20f, 20f);
        leftButton.dispatchTouchEvent(leftDown);
        leftDown.recycle();
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS);
        assertFalse(clicks.isEmpty());
        MotionEvent leftCancel = pointerEvent(t1, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL, 0, 20f, 20f);
        leftButton.dispatchTouchEvent(leftCancel);
        leftCancel.recycle();

        // Subsequent performClick() on CTRL and LEFT must work cleanly.
        assertTrue(ctrlButton.performClick());
        assertEquals(Boolean.TRUE, view.readSpecialButton(SpecialButton.CTRL, false));
        int countBefore = clicks.size();
        assertTrue(leftButton.performClick());
        assertEquals(countBefore + 1, clicks.size());

        // Pending press cancelled by reload() and detach must not leak or block later clicks.
        MotionEvent leftDown2 = pointerEvent(t1, SystemClock.uptimeMillis(), MotionEvent.ACTION_DOWN, 0, 20f, 20f);
        leftButton.dispatchTouchEvent(leftDown2);
        leftDown2.recycle();
        view.reload(new ExtraKeysInfo("[[\"CTRL\", \"LEFT\"]]", "default", ExtraKeysConstants.CONTROL_CHARS_ALIASES));
        int countAfterReload = clicks.size();
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(600, TimeUnit.MILLISECONDS);
        assertEquals(countAfterReload, clicks.size());
        assertTrue(view.getChildAt(0).performClick());
        assertEquals(Boolean.FALSE, view.readSpecialButton(SpecialButton.CTRL, false));
        assertTrue(view.getChildAt(0).performClick());
        assertEquals(Boolean.TRUE, view.readSpecialButton(SpecialButton.CTRL, false));

        MotionEvent leftDown3 = pointerEvent(t1, SystemClock.uptimeMillis(), MotionEvent.ACTION_DOWN, 0, 20f, 20f);
        view.getChildAt(1).dispatchTouchEvent(leftDown3);
        leftDown3.recycle();
        view.onDetachedFromWindow();
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(600, TimeUnit.MILLISECONDS);
        assertEquals(countAfterReload, clicks.size());
    }

    @Test
    public void extraKeyButtonResolvesMultiWordAliasesBeforeSplittingMacros() throws JSONException {
        ExtraKeyButton ctrlPgUp = new ExtraKeyButton(
            new JSONObject("{\"macro\":\"CTRL PAGE UP\"}"),
            ExtraKeysConstants.EXTRA_KEY_DISPLAY_MAPS.DEFAULT_CHAR_DISPLAY,
            ExtraKeysConstants.CONTROL_CHARS_ALIASES);
        assertTrue(ctrlPgUp.isMacro());
        assertEquals("CTRL PGUP", ctrlPgUp.getKey());

        ExtraKeyButton altPgDn = new ExtraKeyButton(
            new JSONObject("{\"macro\":\"ALT PAGE DOWN\"}"),
            ExtraKeysConstants.EXTRA_KEY_DISPLAY_MAPS.DEFAULT_CHAR_DISPLAY,
            ExtraKeysConstants.CONTROL_CHARS_ALIASES);
        assertEquals("ALT PGDN", altPgDn.getKey());

        ExtraKeyButton multiSpaceAlias = new ExtraKeyButton(
            new JSONObject("{\"macro\":\"CONTROL   PAGE   UP   ENTER\"}"),
            ExtraKeysConstants.EXTRA_KEY_DISPLAY_MAPS.DEFAULT_CHAR_DISPLAY,
            ExtraKeysConstants.CONTROL_CHARS_ALIASES);
        assertEquals("CTRL PGUP ENTER", multiSpaceAlias.getKey());

        ExtraKeyButton singlePgDn = new ExtraKeyButton(
            new JSONObject("{\"key\":\"PAGE DOWN\"}"),
            ExtraKeysConstants.EXTRA_KEY_DISPLAY_MAPS.DEFAULT_CHAR_DISPLAY,
            ExtraKeysConstants.CONTROL_CHARS_ALIASES);
        assertFalse(singlePgDn.isMacro());
        assertEquals("PGDN", singlePgDn.getKey());
    }

    @Test
    public void extraKeyButtonNormalizesMacroWhitespaceAndRejectsEmptyValues() throws JSONException {
        ExtraKeyButton doubleSpace = new ExtraKeyButton(
            new JSONObject("{\"macro\":\"  CTRL   v  \"}"),
            ExtraKeysConstants.EXTRA_KEY_DISPLAY_MAPS.DEFAULT_CHAR_DISPLAY,
            ExtraKeysConstants.CONTROL_CHARS_ALIASES);
        assertEquals("CTRL v", doubleSpace.getKey());

        ExtraKeyButton tabSpace = new ExtraKeyButton(
            new JSONObject("{\"macro\":\"ALT\\t\\tLEFT\"}"),
            ExtraKeysConstants.EXTRA_KEY_DISPLAY_MAPS.DEFAULT_CHAR_DISPLAY,
            ExtraKeysConstants.CONTROL_CHARS_ALIASES);
        assertEquals("ALT LEFT", tabSpace.getKey());

        assertThrows(JSONException.class, () -> new ExtraKeyButton(
            new JSONObject("{\"key\":\"\"}"),
            ExtraKeysConstants.EXTRA_KEY_DISPLAY_MAPS.DEFAULT_CHAR_DISPLAY,
            ExtraKeysConstants.CONTROL_CHARS_ALIASES));
        assertThrows(JSONException.class, () -> new ExtraKeyButton(
            new JSONObject("{\"key\":\"   \"}"),
            ExtraKeysConstants.EXTRA_KEY_DISPLAY_MAPS.DEFAULT_CHAR_DISPLAY,
            ExtraKeysConstants.CONTROL_CHARS_ALIASES));
        assertThrows(JSONException.class, () -> new ExtraKeyButton(
            new JSONObject("{\"macro\":\"\"}"),
            ExtraKeysConstants.EXTRA_KEY_DISPLAY_MAPS.DEFAULT_CHAR_DISPLAY,
            ExtraKeysConstants.CONTROL_CHARS_ALIASES));
        assertThrows(JSONException.class, () -> new ExtraKeyButton(
            new JSONObject("{\"macro\":\" \\t\\n \"}"),
            ExtraKeysConstants.EXTRA_KEY_DISPLAY_MAPS.DEFAULT_CHAR_DISPLAY,
            ExtraKeysConstants.CONTROL_CHARS_ALIASES));
    }
}
