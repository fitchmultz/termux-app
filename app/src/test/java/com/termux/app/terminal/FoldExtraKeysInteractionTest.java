package com.termux.app.terminal;

import android.os.Looper;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.PopupWindow;
import android.widget.TextView;

import com.google.android.material.button.MaterialButton;
import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.app.TestApplication;
import com.termux.shared.termux.extrakeys.ExtraKeyButton;
import com.termux.shared.termux.extrakeys.ExtraKeysConstants;
import com.termux.shared.termux.extrakeys.ExtraKeysInfo;
import com.termux.shared.termux.extrakeys.ExtraKeysView;
import com.termux.shared.termux.extrakeys.SpecialButton;

import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.LooperMode;
import org.robolectric.util.ReflectionHelpers;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = TestApplication.class,
    qualifiers = "w900dp-h1000dp-mdpi", shadows = TestSessions.NoPty.class)
public class FoldExtraKeysInteractionTest {
    @Rule public final TestActivities activities = new TestActivities();

    private TermuxActivity activity() {
        return FoldControlsTest.createActivity(activities);
    }

    private static ExtraKeysView.IExtraKeysView recordingClient(
            List<String> delivered, ExtraKeysView.IExtraKeysView delegate, boolean assertMain) {
        return new ExtraKeysView.IExtraKeysView() {
            @Override
            public void onExtraKeyButtonClick(View view, ExtraKeyButton info, MaterialButton button) {
                if (assertMain) assertSame(Looper.getMainLooper(), Looper.myLooper());
                delivered.add(info.getKey());
                if (delegate != null) delegate.onExtraKeyButtonClick(view, info, button);
            }

            @Override
            public boolean performExtraKeyButtonHapticFeedback(View view, ExtraKeyButton info, MaterialButton button) {
                return true;
            }
        };
    }

    private static void touch(View view, int action, float x, float y) {
        long now = SystemClock.uptimeMillis();
        MotionEvent event = MotionEvent.obtain(now, now, action, x, y, 0);
        try {
            assertTrue(view.dispatchTouchEvent(event));
        } finally {
            event.recycle();
        }
    }

    private static void gesture(View view, float startX, float startY, float endX, float endY) {
        long now = 1000L;
        MotionEvent down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, startX, startY, 0);
        MotionEvent move = MotionEvent.obtain(now, now + 10, MotionEvent.ACTION_MOVE, endX, endY, 0);
        MotionEvent up = MotionEvent.obtain(now, now + 20, MotionEvent.ACTION_UP, endX, endY, 0);
        try {
            view.dispatchTouchEvent(down);
            view.dispatchTouchEvent(move);
            view.dispatchTouchEvent(up);
        } finally {
            down.recycle();
            move.recycle();
            up.recycle();
        }
    }

    @Test
    @LooperMode(LooperMode.Mode.PAUSED)
    public void customMatricesKeepTheirRowsLabelsAndFullWidth() throws Exception {
        TermuxActivity activity = activity();
        View root = activity.findViewById(R.id.activity_termux_root_view);
        TestActivities.size(root, 900, 650);
        ExtraKeysView keys = activity.getExtraKeysView();
        keys.setAdaptiveRows(false);
        keys.reload(new ExtraKeysInfo("[[ESC, TAB], [LEFT, RIGHT]]", "default",
            ExtraKeysConstants.CONTROL_CHARS_ALIASES));
        for (int width : new int[]{900, 400, 900}) {
            TestActivities.size(root, width, 650);
            assertEquals(2, keys.getRowCount());
            assertEquals(0, keys.getPaddingLeft());
            assertEquals("↹", ((TextView) keys.getChildAt(1)).getText().toString());
            assertTrue(keys.getChildAt(0).getWidth() >= (keys.getWidth() - 1) / 2);
        }

        ExtraKeysInfo modifiers = new ExtraKeysInfo("[[CTRL, LEFT]]", "default",
            ExtraKeysConstants.CONTROL_CHARS_ALIASES);
        keys.reload(modifiers);
        View ctrl = keys.getChildAt(0);
        touch(ctrl, MotionEvent.ACTION_DOWN, 1, 1);
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(keys.getLongPressTimeout()));
        touch(ctrl, MotionEvent.ACTION_UP, 1, 1);
        assertTrue(keys.readSpecialButton(SpecialButton.CTRL, true));
        keys.reload(modifiers);
        assertTrue("A modifier still in the layout keeps its lock", keys.readSpecialButton(SpecialButton.CTRL, true));
        keys.reload(new ExtraKeysInfo("[[{key: LEFT, popup: CTRL}]]", "default",
            ExtraKeysConstants.CONTROL_CHARS_ALIASES));
        assertTrue("A modifier available through a popup keeps its lock", keys.readSpecialButton(SpecialButton.CTRL, true));
        keys.reload(new ExtraKeysInfo("[[LEFT, RIGHT]]", "default",
            ExtraKeysConstants.CONTROL_CHARS_ALIASES));
        assertFalse("A removed modifier cannot affect terminal input", keys.readSpecialButton(SpecialButton.CTRL, true));
        keys.reload(modifiers);
        assertFalse("Re-adding a modifier cannot revive its old lock", keys.readSpecialButton(SpecialButton.CTRL, true));
    }

    @Test
    @LooperMode(LooperMode.Mode.PAUSED)
    public void heldKeysRepeatOnMainAndStopOnReleaseReloadOrDetach() throws Exception {
        TermuxActivity activity = activity();
        TerminalPaneLayout panes = activity.getTerminalPanes();
        panes.setOnActiveChanged(null);
        panes.showSession(TestSessions.create("Keys"));
        View root = activity.findViewById(R.id.activity_termux_root_view);
        ExtraKeysView keys = activity.getExtraKeysView();
        ExtraKeysInfo layout = new ExtraKeysInfo("[[CTRL, LEFT]]", "default",
            ExtraKeysConstants.CONTROL_CHARS_ALIASES);
        keys.reload(layout);
        TestActivities.size(root, 900, 650);
        List<String> delivered = new ArrayList<>();
        keys.setExtraKeysViewClient(recordingClient(delivered, keys.getExtraKeysViewClient(), true));

        keys.getChildAt(0).performClick();
        View left = keys.getChildAt(1);
        touch(left, MotionEvent.ACTION_DOWN, 1, 1);
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(keys.getLongPressTimeout()));
        assertEquals(1, delivered.size());
        assertFalse("Repeated input consumes the one-shot modifier", keys.readSpecialButton(SpecialButton.CTRL, false));
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(keys.getLongPressRepeatDelay()));
        assertEquals(2, delivered.size());
        touch(left, MotionEvent.ACTION_UP, 1, 1);
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(keys.getLongPressRepeatDelay()));
        assertEquals("Release neither repeats nor clicks again", 2, delivered.size());

        touch(left, MotionEvent.ACTION_DOWN, 1, 1);
        touch(left, MotionEvent.ACTION_CANCEL, 1, 1);
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(keys.getLongPressTimeout()));
        assertEquals(2, delivered.size());
        touch(left, MotionEvent.ACTION_DOWN, 1, 1);
        keys.reload(layout);
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(keys.getLongPressTimeout()));
        assertEquals(2, delivered.size());
        touch(keys.getChildAt(1), MotionEvent.ACTION_DOWN, 1, 1);
        ((ViewGroup) keys.getParent()).removeView(keys);
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(keys.getLongPressTimeout()));
        assertEquals(2, delivered.size());
    }

    @Test
    @LooperMode(LooperMode.Mode.PAUSED)
    public void popupOwnershipEndsOnCancelDismissReloadOrDetach() throws Exception {
        TermuxActivity activity = activity();
        ExtraKeysView keys = activity.getExtraKeysView();
        ExtraKeysInfo layout = new ExtraKeysInfo("[[{key: LEFT, popup: HOME}]]", "default",
            ExtraKeysConstants.CONTROL_CHARS_ALIASES);
        keys.reload(layout);
        List<String> delivered = new ArrayList<>();
        keys.setExtraKeysViewClient(recordingClient(delivered, null, false));
        View root = activity.findViewById(R.id.activity_termux_root_view);
        TestActivities.size(root, 900, 650);
        View left = keys.getChildAt(0);
        touch(left, MotionEvent.ACTION_DOWN, 1, 24);
        touch(left, MotionEvent.ACTION_MOVE, 1, -16);
        PopupWindow popup = ReflectionHelpers.getField(keys, "mPopupWindow");
        assertTrue(popup.isShowing());
        touch(left, MotionEvent.ACTION_CANCEL, 1, -16);
        assertFalse(popup.isShowing());
        assertNull(ReflectionHelpers.getField(keys, "mPopupWindow"));

        touch(left, MotionEvent.ACTION_DOWN, 1, 24);
        touch(left, MotionEvent.ACTION_MOVE, 1, -16);
        popup = ReflectionHelpers.getField(keys, "mPopupWindow");
        popup.dismiss();
        assertNull("Framework dismissal releases the reference", ReflectionHelpers.getField(keys, "mPopupWindow"));
        touch(left, MotionEvent.ACTION_CANCEL, 1, -16);

        touch(left, MotionEvent.ACTION_DOWN, 1, 24);
        touch(left, MotionEvent.ACTION_MOVE, 1, -16);
        popup = ReflectionHelpers.getField(keys, "mPopupWindow");
        keys.reload(layout);
        assertFalse(popup.isShowing());
        assertNull(ReflectionHelpers.getField(keys, "mPopupWindow"));
        assertTrue("Cancelled or dismissed popups never send a key", delivered.isEmpty());
        TestActivities.size(root, 900, 650);
        left = keys.getChildAt(0);
        touch(left, MotionEvent.ACTION_DOWN, 1, 24);
        touch(left, MotionEvent.ACTION_MOVE, 1, -16);
        touch(left, MotionEvent.ACTION_UP, 1, -16);
        assertEquals(List.of("HOME"), delivered);
        assertNull(ReflectionHelpers.getField(keys, "mPopupWindow"));
        touch(left, MotionEvent.ACTION_DOWN, 1, 24);
        touch(left, MotionEvent.ACTION_MOVE, 1, -16);
        popup = ReflectionHelpers.getField(keys, "mPopupWindow");
        ((ViewGroup) keys.getParent()).removeView(keys);
        assertFalse(popup.isShowing());
        assertNull(ReflectionHelpers.getField(keys, "mPopupWindow"));
        assertEquals("Detach cannot deliver an alternate key", List.of("HOME"), delivered);
    }

    @Test
    public void extraKeysEnforceTouchSlopOffKeyCancelAccessibilityAndCustom48dpTargets() throws Exception {
        TermuxActivity activity = activity();
        ExtraKeysView keys = activity.getExtraKeysView();
        List<String> clicks = new ArrayList<>();
        keys.setExtraKeysViewClient(recordingClient(clicks, null, false));
        ExtraKeysInfo custom = new ExtraKeysInfo(
            "[[ESC, TAB, {key: UP, popup: PGUP}, DOWN, LEFT, RIGHT, HOME, END, ENTER, BACKSPACE]]",
            "default", ExtraKeysConstants.CONTROL_CHARS_ALIASES);
        keys.setAdaptiveRows(false);
        keys.reload(custom);
        keys.fitRows(360);
        assertTrue("Custom layouts keep >= 48dp minimum target width per key", keys.getMinimumWidth() >= 480);

        View up = keys.getChildAt(2);
        up.layout(0, 0, 48, 48);
        int slop = ViewConfiguration.get(activity).getScaledTouchSlop();

        // 2px brush above top border from near the top edge must not trigger popup (below touch slop).
        gesture(up, 24f, 1f, 24f, -1f);
        assertEquals(List.of("UP"), clicks);

        // Dragging sideways past slop cancels the tap instead of firing on release.
        clicks.clear();
        gesture(up, 24f, 24f, 48f + slop + 4f, 24f);
        assertTrue("Off-key release must cancel tap", clicks.isEmpty());

        // Intentional upward swipe past slop triggers the popup alternate.
        gesture(up, 24f, 36f, 24f, -slop - 4f);
        assertEquals(List.of("PGUP"), clicks);

        // Popup alternate is also exposed as a TalkBack accessibility action.
        clicks.clear();
        AccessibilityNodeInfo node = up.createAccessibilityNodeInfo();
        AccessibilityNodeInfo.AccessibilityAction popupAction = null;
        for (AccessibilityNodeInfo.AccessibilityAction action : node.getActionList()) {
            if ("PGUP".equals(String.valueOf(action.getLabel()))) { popupAction = action; break; }
        }
        assertNotNull("Swipe-up popup must expose an accessibility action", popupAction);
        assertTrue(up.performAccessibilityAction(popupAction.getId(), null));
        assertEquals(List.of("PGUP"), clicks);
    }
}
