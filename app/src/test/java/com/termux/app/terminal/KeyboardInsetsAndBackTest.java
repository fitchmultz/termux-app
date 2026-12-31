package com.termux.app.terminal;

import android.graphics.Insets;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.autofill.AutofillManager;
import android.view.autofill.AutofillValue;

import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.shared.termux.settings.properties.TermuxPropertyConstants;
import com.termux.terminal.TerminalSession;

import org.junit.Test;
import org.robolectric.Shadows;

import static org.junit.Assert.*;

public class KeyboardInsetsAndBackTest extends KeyboardNavigationFixture {
    @Test public void edgeToEdgeAppliesSystemAndKeyboardInsetsExactlyOnce() {
        session("one");
        TermuxActivity activity = start().get();
        View decor = activity.getWindow().getDecorView();
        View root = activity.findViewById(com.termux.R.id.activity_termux_root_view);
        WindowInsets insets = new WindowInsets.Builder()
            .setInsets(WindowInsets.Type.statusBars(), Insets.of(0, 36, 0, 0))
            .setInsets(WindowInsets.Type.navigationBars(), Insets.of(0, 0, 0, 42))
            .setInsets(WindowInsets.Type.ime(), Insets.of(0, 0, 0, 320))
            .setVisible(WindowInsets.Type.ime(), true).build();
        decor.dispatchApplyWindowInsets(insets);
        decor.dispatchApplyWindowInsets(insets);
        TestActivities.size(decor, 900, 650);
        assertEquals(650, root.getHeight());
        assertEquals(36, root.getPaddingTop());
        assertEquals(320, root.getPaddingBottom());
    }

    @Test public void backClosesDrawerThenDockThenSelectionBeforeReturningToTheSystem() {
        session("one");
        TermuxActivity activity = start().get();
        idle();
        var dispatcher = activity.getOnBackPressedDispatcher();
        assertFalse(dispatcher.hasEnabledCallbacks());
        activity.showEvidenceDock();
        int gravity = activity.getTerminalSessionDrawerGravity();
        activity.getDrawer().openDrawer(gravity, false);
        dispatcher.onBackPressed();
        idle();
        assertFalse(activity.getDrawer().isDrawerOpen(gravity));
        assertTrue(activity.isEvidenceDockVisible());
        dispatcher.onBackPressed();
        assertFalse(activity.isEvidenceDockVisible());
        assertFalse(dispatcher.hasEnabledCallbacks());

        var terminal = activity.getTerminalView();
        long now = SystemClock.uptimeMillis();
        MotionEvent press = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN,
            terminal.mRenderer.getFontWidth(), terminal.getPointY(1) - 1, 0);
        terminal.startTextSelectionMode(press);
        press.recycle();
        assertTrue(terminal.isSelectingText());
        assertTrue(dispatcher.hasEnabledCallbacks());
        dispatcher.onBackPressed();
        assertFalse(terminal.isSelectingText());
        assertFalse(dispatcher.hasEnabledCallbacks());
        assertFalse(activity.isFinishing());
    }

    @Test public void backInterceptsOnlyThePendingAutofillRequest() {
        session("one");
        TermuxActivity activity = start().get();
        idle();
        var terminal = activity.getTerminalView();
        var dispatcher = activity.getOnBackPressedDispatcher();
        Shadows.shadowOf(activity.getSystemService(AutofillManager.class)).setEnabled(true);
        var menu = TermuxActivityTestLifecycle.createContextMenu(activity, terminal);
        var request = TermuxActivityTestLifecycle.findMenuItem(activity, menu, R.string.action_autofill_username);
        activity.onContextItemSelected(request);
        assertTrue(dispatcher.hasEnabledCallbacks());
        dispatcher.onBackPressed();
        assertEquals(View.AUTOFILL_TYPE_NONE, terminal.getAutofillType());
        assertFalse(dispatcher.hasEnabledCallbacks());
        activity.onContextItemSelected(request);
        assertTrue(dispatcher.hasEnabledCallbacks());
        terminal.autofill(AutofillValue.forText("user"));
        terminal.getViewTreeObserver().dispatchOnPreDraw();
        assertFalse(dispatcher.hasEnabledCallbacks());
    }

    @Test public void backAsEscapeSendsOneEscapeToTheActiveSession() {
        TerminalSession terminal = session("one");
        TermuxActivity activity = start().get();
        idle();
        KeyboardLifecycleTest.withProperty(activity, TermuxPropertyConstants.KEY_BACK_KEY_BEHAVIOUR,
            TermuxPropertyConstants.IVALUE_BACK_KEY_BEHAVIOUR_ESCAPE, () -> {
            activity.updateBackCallback();
            assertTrue(activity.getOnBackPressedDispatcher().hasEnabledCallbacks());
            activity.getOnBackPressedDispatcher().onBackPressed();
            assertEquals("\033", input(terminal));
            assertFalse(activity.isFinishing());
        });
    }
}
