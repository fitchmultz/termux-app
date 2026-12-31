package com.termux.view;

import android.app.Activity;
import android.graphics.Canvas;
import android.graphics.Typeface;
import android.os.Looper;
import android.view.View;
import android.view.autofill.AutofillManager;
import android.view.autofill.AutofillValue;
import android.widget.FrameLayout;

import com.termux.terminal.TerminalSession;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.util.ReflectionHelpers;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static com.termux.view.TerminalViewTestSupport.MountedView;
import static com.termux.view.TerminalViewTestSupport.NoPty;
import static com.termux.view.TerminalViewTestSupport.append;
import static com.termux.view.TerminalViewTestSupport.attach;
import static com.termux.view.TerminalViewTestSupport.attachSized;
import static com.termux.view.TerminalViewTestSupport.mountTerminalView;
import static com.termux.view.TerminalViewTestSupport.newRunningSession;
import static com.termux.view.TerminalViewTestSupport.readInput;
import static org.junit.Assert.*;
import static org.robolectric.util.ReflectionHelpers.ClassParameter.from;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, shadows = {NoPty.class, TerminalViewLifecycleTest.Autofill.class})
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class TerminalViewLifecycleTest {

    @Implements(AutofillManager.class)
    public static class Autofill {
        int requests;
        int cancellations;

        @Implementation
        protected boolean isEnabled() {
            return true;
        }

        @Implementation
        protected void requestAutofill(View view) {
            requests++;
        }

        @Implementation
        protected void cancel() {
            cancellations++;
        }
    }

    private ActivityController<Activity> activity;
    private TerminalView view;
    private FrameLayout parent;

    @Before
    public void setUp() {
        NoPty.reset();
        activity = Robolectric.buildActivity(Activity.class).setup();
        TerminalViewClient client = (TerminalViewClient) Proxy.newProxyInstance(
            TerminalViewClient.class.getClassLoader(), new Class<?>[]{TerminalViewClient.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "isTerminalViewSelected" -> true;
                default -> method.getReturnType() == boolean.class ? false : null;
            });
        MountedView mounted = mountTerminalView(activity.get(), 480, 180, client);
        parent = mounted.parent();
        view = mounted.view();
    }

    @After
    public void tearDown() {
        try {
            activity.close();
        } finally {
            NoPty.reset();
        }
    }

    private void drain(TerminalSession session, String output) {
        byte[] bytes = output.getBytes(StandardCharsets.UTF_8);
        Object queue = ReflectionHelpers.getField(session, "mProcessToTerminalIOQueue");
        assertTrue(ReflectionHelpers.callInstanceMethod(queue, "write", from(byte[].class, bytes),
            from(int.class, 0), from(int.class, bytes.length)));
        ReflectionHelpers.callInstanceMethod(session, "scheduleInputProcessing");
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    @Test
    public void fontChangeUpdatesPtyAndCellSizeEvenAtSameGrid() {
        view.layout(0, 0, 32, 64);
        TerminalSession session = attach(view);
        int originalHeight = NoPty.cellHeight;
        view.setTextSize(24);
        assertEquals(4, view.mEmulator.mColumns);
        assertEquals(4, view.mEmulator.mRows);
        assertNotEquals(originalHeight, NoPty.cellHeight);
        assertEquals(view.mRenderer.getFontLineSpacing(), NoPty.cellHeight);
        assertEquals((int) view.mRenderer.getFontWidth(), NoPty.cellWidth);
        append(view.mEmulator, "\033[16t");
        assertEquals("\033[6;" + NoPty.cellHeight + ";" + NoPty.cellWidth + "t", readInput(session));
    }

    @Test
    public void adjacentFramesHaveSeparateWatchdogWindows() {
        TerminalSession session = attachSized(view);
        drain(session, "\033[?2026hA");
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1900));
        drain(session, "\033[?2026l\033[?2026hB");
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1999));
        assertTrue(view.mEmulator.isSynchronizedOutputActive());
        drain(session, "\033[?2026h");
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1));
        assertFalse(view.mEmulator.isSynchronizedOutputActive());
    }

    @Test
    public void rendererIsReplacedOnlyForChangedMetrics() {
        TerminalRenderer initial = view.mRenderer;
        view.setTextSize(18);
        view.setTypeface(Typeface.MONOSPACE);
        assertSame(initial, view.mRenderer);
        view.setTypeface(Typeface.DEFAULT);
        assertNotSame(initial, view.mRenderer);
        TerminalRenderer changed = view.mRenderer;
        view.setTextSize(22);
        assertNotSame(changed, view.mRenderer);
        assertEquals(Typeface.DEFAULT, view.mRenderer.mTypeface);
    }

    @Test
    public void attachSessionLayoutAndSetTypefaceInitializeDefaultRendererBeforeSetTextSize() {
        TerminalView typefaceFirst = new TerminalView(activity.get(), null);
        typefaceFirst.setTerminalViewClient(view.mClient);
        assertNull(typefaceFirst.mRenderer);
        typefaceFirst.setTypeface(Typeface.SERIF);
        assertNotNull(typefaceFirst.mRenderer);
        assertEquals(Typeface.SERIF, typefaceFirst.mRenderer.mTypeface);
        assertTrue(typefaceFirst.mRenderer.mTextSize > 0);

        TerminalView layoutFirst = new TerminalView(activity.get(), null);
        layoutFirst.setTerminalViewClient(view.mClient);
        assertNull(layoutFirst.mRenderer);
        layoutFirst.attachSession(newRunningSession());
        layoutFirst.layout(0, 0, 480, 180);
        assertNotNull(layoutFirst.mRenderer);
        assertNotNull(layoutFirst.mEmulator);
        assertTrue(layoutFirst.mEmulator.mColumns >= 4);
        assertTrue(layoutFirst.mEmulator.mRows >= 4);
    }

    @Test
    public void accessibilityTracksIndependentRowsButIgnoresCursorMovement() {
        attachSized(view);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        view.mAccessibility.onAccessibilityStateChanged(true);
        Canvas canvas = new Canvas();
        append(view.mEmulator, "many edits\r\nsecond");
        view.onScreenUpdated();
        view.onDraw(canvas);
        CharSequence description = view.getContentDescription();
        assertTrue(description.toString().contains("second"));
        append(view.mEmulator, "\033[2;1H");
        view.onScreenUpdated();
        view.onDraw(canvas);
        assertSame(description, view.getContentDescription());
        append(view.mEmulator, "S");
        view.onScreenUpdated();
        view.onDraw(canvas);
        assertTrue(view.getContentDescription().toString().contains("Second"));
    }

    @Test
    public void autofillRequiresALiveRequestOwnedByTheCurrentAttachment() {
        Autofill service = Shadow.extract(view.getAutoFillManagerService());
        view.requestAutoFillPassword();
        assertEquals(0, service.requests);
        TerminalSession old = attachSized(view);
        TerminalSession target = attachSized(view);
        view.attachSession(old);
        assertEquals(0, service.cancellations);
        view.requestAutoFillPassword();
        view.attachSession(target);
        view.autofill(AutofillValue.forText("old secret"));
        assertEquals("", readInput(old));
        assertEquals("", readInput(target));
        assertEquals(1, service.cancellations);
        view.requestAutoFillUsername();
        view.autofill(AutofillValue.forText("account"));
        view.autofill(AutofillValue.forText("repeated"));
        assertEquals("account", readInput(target));
        assertEquals(View.AUTOFILL_TYPE_NONE, view.getAutofillType());
        view.requestAutoFillPassword();
        parent.removeView(view);
        view.autofill(AutofillValue.forText("detached secret"));
        assertEquals("", readInput(target));
        assertEquals(2, service.cancellations);
    }

    @Test
    public void disablingOrDetachingTheBlinkerRestoresTheVisibleCursor() {
        attachSized(view);
        view.setTerminalCursorBlinkerRate(500);
        view.setTerminalCursorBlinkerState(true, true);
        view.mEmulator.setCursorBlinkState(false);
        assertFalse(view.mEmulator.shouldCursorBeVisible());
        view.setTerminalCursorBlinkerRate(0);
        assertTrue(view.mEmulator.shouldCursorBeVisible());
        view.setTerminalCursorBlinkerRate(500);
        view.setTerminalCursorBlinkerState(true, true);
        view.mEmulator.setCursorBlinkState(false);
        parent.removeView(view);
        assertFalse(view.isTerminalCursorBlinkerRunning());
        assertTrue(view.mEmulator.shouldCursorBeVisible());
    }
}
