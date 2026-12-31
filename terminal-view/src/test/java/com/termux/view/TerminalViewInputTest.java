package com.termux.view;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.InputType;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;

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
import org.robolectric.shadows.ShadowView;

import java.lang.reflect.Proxy;
import java.util.HashSet;
import java.util.Set;

import static com.termux.view.TerminalViewTestSupport.NoPty;
import static com.termux.view.TerminalViewTestSupport.RecordingImm;
import static com.termux.view.TerminalViewTestSupport.append;
import static com.termux.view.TerminalViewTestSupport.attach;
import static com.termux.view.TerminalViewTestSupport.attachSized;
import static com.termux.view.TerminalViewTestSupport.mountTerminalView;
import static com.termux.view.TerminalViewTestSupport.readInput;
import static com.termux.view.TerminalViewTestSupport.readInputBytes;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, shadows = {NoPty.class, RecordingImm.class, TerminalViewInputTest.RecordingKeyUp.class})
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class TerminalViewInputTest {

    @Implements(View.class)
    public static class RecordingKeyUp extends ShadowView {
        KeyEvent languageSwitch;

        @Implementation
        protected boolean onKeyUp(int keyCode, KeyEvent event) {
            if (keyCode == KeyEvent.KEYCODE_LANGUAGE_SWITCH) languageSwitch = event;
            return false;
        }
    }

    private ActivityController<Activity> activity;
    private TerminalView view;
    private RecordingImm imm;
    private boolean composing;
    private boolean charBased = true;
    private final Set<String> latched = new HashSet<>();

    @Before
    public void setUp() {
        activity = Robolectric.buildActivity(Activity.class).setup();
        imm = Shadow.extract(activity.get().getSystemService(InputMethodManager.class));
        imm.clear();
        TerminalViewClient client = (TerminalViewClient) Proxy.newProxyInstance(
            TerminalViewClient.class.getClassLoader(), new Class<?>[]{TerminalViewClient.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "isTerminalViewSelected" -> true;
                case "shouldEnforceCharBasedInput" -> charBased;
                case "shouldEnableImeComposing" -> composing;
                case "readControlKey", "readAltKey", "readShiftKey", "readFnKey" -> latched.remove(method.getName());
                default -> method.getReturnType() == boolean.class ? false : null;
            });
        view = mountTerminalView(activity.get(), 480, 180, client).view();
    }

    @After
    public void tearDown() {
        activity.close();
    }

    private BaseInputConnection editor() {
        return (BaseInputConnection) view.onCreateInputConnection(new EditorInfo());
    }

    private boolean key(int code, int meta, int unicode) {
        long now = SystemClock.uptimeMillis();
        return view.onKeyDown(code, new KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, meta) {
            @Override
            public int getUnicodeChar(int effectiveMeta) {
                return (effectiveMeta & KeyEvent.META_SHIFT_ON) != 0 ? Character.toUpperCase(unicode) : unicode;
            }
        });
    }

    @Test
    public void staleLegacyEditorCannotWriteAfterRetargetOrReplacement() {
        composing = false;
        TerminalSession first = attachSized(view);
        InputConnection stale = view.onCreateInputConnection(new EditorInfo());
        stale.setComposingText("draft", 1);
        TerminalSession next = attachSized(view);
        stale.finishComposingText();
        stale.commitText("wrong", 1);
        stale.closeConnection();
        assertEquals("", readInput(next));
        assertEquals("", readInput(first));
        InputConnection old = view.onCreateInputConnection(new EditorInfo());
        InputConnection current = view.onCreateInputConnection(new EditorInfo());
        assertFalse(old.commitText("old", 1));
        assertFalse(old.setComposingText("old", 1));
        assertFalse(old.deleteSurroundingText(1, 0));
        assertFalse(old.deleteSurroundingTextInCodePoints(1, 0));
        assertFalse(old.sendKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL)));
        assertTrue(current.commitText("new", 1));
        assertEquals("new", readInput(next));
    }

    @Test
    public void legacyWindowFocusRecoveryAndCurrentCloseStillDeliverDraft() {
        composing = false;
        TerminalSession session = attachSized(view);
        InputConnection connection = view.onCreateInputConnection(new EditorInfo());
        connection.setComposingText("draft", 1);
        activity.windowFocusChanged(false);
        activity.windowFocusChanged(true);
        assertTrue(connection.commitText("typed", 1));
        connection.setComposingText("!", 1);
        connection.closeConnection();
        assertEquals("typed!", readInput(session));
    }

    @Test
    public void onlyCurrentEditorPublishesAndPreviewSurvivesCursorMovementAndRedraws() {
        composing = true;
        attachSized(view);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        imm.clear();

        assertTrue(view.hasFocus());
        InputConnection old = view.onCreateInputConnection(new EditorInfo());
        assertTrue(old.setComposingText("draft", 1));
        InputConnection current = view.onCreateInputConnection(new EditorInfo());
        assertTrue(current.setComposingText("漢字", 1));
        assertArrayEquals("漢字".toCharArray(), view.mIme.getActivePreviewChars());
        assertTrue(current.setSelection(1, 1));
        Bitmap bitmap = Bitmap.createBitmap(320, 160, Bitmap.Config.ARGB_8888);
        try {
            Canvas canvas = new Canvas(bitmap);
            view.onDraw(canvas);
            view.onDraw(canvas);
        } finally {
            bitmap.recycle();
        }
        assertArrayEquals("漢字".toCharArray(), view.mIme.getActivePreviewChars());
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals(1, imm.selectionUpdates);
        assertEquals(1, imm.selectionCursor);
        assertTrue(current.setComposingText("語", 1));
        assertArrayEquals("語".toCharArray(), view.mIme.getActivePreviewChars());
        current.closeConnection();
        assertNull(view.mIme.getActivePreviewChars());
    }

    @Test
    public void offConnectionRestartsWhenCharBasedOrHoneyboardChangesAndSkipsCancelledRoundTrip() {
        Settings.Secure.putString(activity.get().getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD,
            "com.samsung.android.honeyboard/.Ime");
        composing = false;
        charBased = true;
        TerminalSession session = attachSized(view);
        activity.windowFocusChanged(true);
        EditorInfo attrs = new EditorInfo();
        InputConnection legacy = view.onCreateInputConnection(attrs);
        assertEquals(1, attrs.initialSelStart);
        assertEquals(InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, attrs.inputType);
        imm.clear();

        // Cancelled charBased toggle before idle does not restart or invalidate the active OFF connection.
        charBased = false;
        view.refreshImeComposingPreference();
        charBased = true;
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertTrue(imm.restarts.isEmpty());
        assertTrue(legacy.commitText("kept", 1));
        assertEquals("kept", readInput(session));

        // Real charBased toggle triggers restartInput and invalidates the old OFF connection.
        charBased = false;
        view.refreshImeComposingPreference();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals(1, imm.restarts.size());
        assertSame(view, imm.restarts.get(0));
        assertFalse(legacy.commitText("stale", 1));
        assertEquals("", readInput(session));

        EditorInfo nextAttrs = new EditorInfo();
        InputConnection afterCharToggle = view.onCreateInputConnection(nextAttrs);
        assertEquals(InputType.TYPE_NULL, nextAttrs.inputType);
        assertEquals(1, nextAttrs.initialSelStart);
        imm.clear();

        // Switching away from Honeyboard triggers restartInput so stale Honeyboard metadata is dropped.
        Settings.Secure.putString(activity.get().getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD,
            "com.example.ime/.Gboard");
        view.refreshImeComposingPreference();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals(1, imm.restarts.size());
        assertFalse(afterCharToggle.commitText("stale", 1));

        EditorInfo gboardAttrs = new EditorInfo();
        view.onCreateInputConnection(gboardAttrs);
        assertEquals(-1, gboardAttrs.initialSelStart);
        imm.clear();

        // Switching back to Honeyboard triggers restartInput again.
        Settings.Secure.putString(activity.get().getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD,
            "com.samsung.android.honeyboard/.Ime");
        view.refreshImeComposingPreference();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals(1, imm.restarts.size());

        // Active ON composing connection ignores charBased/Honeyboard changes.
        composing = true;
        view.onCreateInputConnection(new EditorInfo());
        imm.clear();
        charBased = true;
        Settings.Secure.putString(activity.get().getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD,
            "com.example.ime/.Gboard");
        view.refreshImeComposingPreference();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertTrue(imm.restarts.isEmpty());
    }

    @Test
    public void malformedUtf16ReplacesOnlyUnpairedSurrogates() {
        TerminalSession session = attachSized(view);
        assertTrue(editor().commitText("a\uDC00b\uD800c\uD83D\uDE03\uD800", 1));
        assertEquals("a\uFFFDb\uFFFDc😃\uFFFD", readInput(session));
    }

    @Test
    public void earlyCommitIsDiscardedWhenItsSessionBecomesSized() {
        TerminalSession session = attach(view);
        assertNull(view.mEmulator);
        BaseInputConnection editor = editor();
        assertTrue(editor.commitText("typed before layout", 1));
        view.layout(0, 0, 480, 180);
        assertNotNull(view.mEmulator);
        assertTrue(editor.finishComposingText());
        assertEquals("", readInput(session));
        assertTrue(editor.commitText("ready", 1));
        assertEquals("ready", readInput(session));
    }

    @Test
    public void nullCommitDoesNotReplacePreedit() {
        TerminalSession session = attachSized(view);
        composing = true;
        BaseInputConnection editor = editor();
        assertTrue(editor.setComposingText("한", 1));
        assertFalse(editor.commitText(null, 1));
        assertEquals("", readInput(session));
        assertTrue(editor.finishComposingText());
        assertEquals("한", readInput(session));
    }

    @Test
    public void imeCommittedNulSendsZeroByteInsteadOfBacktick() {
        TerminalSession session = attachSized(view);
        BaseInputConnection ic = editor();
        assertTrue(ic.commitText("\u0000", 1));
        assertArrayEquals(new byte[]{0x00}, readInputBytes(session));

        append(view.mEmulator, "\033[>1u");
        assertTrue(ic.commitText("\u0000", 1));
        assertArrayEquals(new byte[]{0x00}, readInputBytes(session));

        assertTrue(ic.commitText("\u0001\n\u001c\u001d\u001e\u001f", 1));
        assertArrayEquals(new byte[]{0x01, 0x0d, 0x1c, 0x1d, 0x1e, 0x1f}, readInputBytes(session));
    }

    @Test
    public void languageSwitchPassesBothKeyEventsToTheSystem() {
        composing = true;
        attachSized(view);
        assertTrue(view.hasFocus());
        InputConnection editor = view.onCreateInputConnection(new EditorInfo());
        assertTrue(editor.setComposingText("한글", 1));
        assertArrayEquals("한글".toCharArray(), view.mIme.getActivePreviewChars());
        int keyCode = KeyEvent.KEYCODE_LANGUAGE_SWITCH;
        assertFalse(view.onKeyDown(keyCode, new KeyEvent(KeyEvent.ACTION_DOWN, keyCode)));
        assertArrayEquals("한글".toCharArray(), view.mIme.getActivePreviewChars());
        KeyEvent release = new KeyEvent(KeyEvent.ACTION_UP, keyCode);
        assertFalse(view.onKeyUp(keyCode, release));
        assertArrayEquals("한글".toCharArray(), view.mIme.getActivePreviewChars());
        RecordingKeyUp shadow = Shadow.extract(view);
        assertSame(release, shadow.languageSwitch);
    }

    @Test
    public void oneShotShiftReachesKittyAndModifierOnlyEventsDoNotConsumeLatches() {
        TerminalSession session = attachSized(view);
        append(view.mEmulator, "\033[>1u");
        latched.add("readShiftKey");
        latched.add("readAltKey");
        assertTrue(editor().commitText("a", 1));
        assertEquals("\033[97;4u", readInput(session));
        latched.add("readShiftKey");
        latched.add("readAltKey");
        latched.add("readFnKey");
        key(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_LEFT_ON, 0);
        assertEquals(Set.of("readShiftKey", "readAltKey", "readFnKey"), latched);
        assertTrue(key(KeyEvent.KEYCODE_A, 0, 'a'));
        assertEquals("\033[97;4u", readInput(session));
        assertTrue(latched.isEmpty());
    }

    @Test
    public void unhandledLocksLeavePreeditPendingButNavigationFlushesItFirst() {
        TerminalSession session = attachSized(view);
        composing = true;
        BaseInputConnection editor = editor();
        assertTrue(editor.setComposingText("日本", 1));
        assertFalse(key(KeyEvent.KEYCODE_CAPS_LOCK, 0, 0));
        assertFalse(key(KeyEvent.KEYCODE_NUM_LOCK, 0, 0));
        assertFalse(key(KeyEvent.KEYCODE_KANA, 0, 0));
        assertEquals("", readInput(session));
        assertTrue(key(KeyEvent.KEYCODE_DPAD_RIGHT, 0, 0));
        assertEquals("日本\033[C", readInput(session));
    }

    @Test
    public void controlAndLeftAltShortcutsDoNotCombineButAltGrStillCan() {
        TerminalSession session = attachSized(view);
        int dead = KeyCharacterMap.COMBINING_ACCENT | '\u00b4';
        assertTrue(key(KeyEvent.KEYCODE_APOSTROPHE, 0, dead));
        assertTrue(key(KeyEvent.KEYCODE_E, KeyEvent.META_CTRL_ON, 'e'));
        assertEquals("\u0005", readInput(session));
        assertTrue(key(KeyEvent.KEYCODE_APOSTROPHE, 0, dead));
        assertTrue(key(KeyEvent.KEYCODE_E, KeyEvent.META_ALT_ON | KeyEvent.META_ALT_LEFT_ON, 'e'));
        assertEquals("\033e", readInput(session));
        assertTrue(key(KeyEvent.KEYCODE_APOSTROPHE, 0, dead));
        assertTrue(key(KeyEvent.KEYCODE_E, KeyEvent.META_ALT_ON | KeyEvent.META_ALT_RIGHT_ON, 'e'));
        assertEquals("é", readInput(session));
        assertTrue(key(KeyEvent.KEYCODE_APOSTROPHE, 0, dead));
        view.inputCodePoint(TerminalView.KEY_EVENT_SOURCE_VIRTUAL_KEYBOARD, 'e', true, false);
        assertTrue(key(KeyEvent.KEYCODE_E, 0, 'e'));
        assertEquals("\u0005e", readInput(session));

        append(view.mEmulator, "\033[>1u");
        assertTrue(key(KeyEvent.KEYCODE_APOSTROPHE, 0, dead));
        assertTrue(key(KeyEvent.KEYCODE_GRAVE, KeyEvent.META_ALT_ON | KeyEvent.META_ALT_RIGHT_ON,
            KeyCharacterMap.COMBINING_ACCENT | '^'));
        assertEquals("´", readInput(session));
        assertTrue(key(KeyEvent.KEYCODE_E, 0, 'e'));
        assertEquals("ê", readInput(session));
    }
}
