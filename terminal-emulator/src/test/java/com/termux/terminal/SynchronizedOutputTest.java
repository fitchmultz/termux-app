package com.termux.terminal;

import junit.framework.TestCase;

import java.nio.charset.StandardCharsets;

public class SynchronizedOutputTest extends TestCase {

    private static final int COLUMNS = 4;
    private static final int ROWS = 2;

    private MockTerminalSessionClient mClient;
    private TerminalSession mSession;
    private TerminalEmulator mEmulator;

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        mClient = new MockTerminalSessionClient();
        mSession = new TerminalSession("", "", new String[0], new String[0], ROWS * 2, mClient);
        mEmulator = new TerminalEmulator(
            mSession,
            COLUMNS,
            ROWS,
            TerminalTestCase.INITIAL_CELL_WIDTH_PIXELS,
            TerminalTestCase.INITIAL_CELL_HEIGHT_PIXELS,
            ROWS * 2,
            mClient
        );
        mSession.mEmulator = mEmulator;
        mClient.resetCounts();
    }

    public void testScreenNotificationsAreDeferredUntilFrameEnds() {
        append("\033[?2026habc");
        mSession.notifyScreenUpdate();
        assertTrue(mEmulator.isSynchronizedOutputActive());
        assertEquals(0, mClient.textChanged);

        append("d");
        mSession.notifyScreenUpdate();
        assertEquals(0, mClient.textChanged);

        append("\033[?2026l");
        mSession.notifyScreenUpdate();
        assertFalse(mEmulator.isSynchronizedOutputActive());
        assertEquals(1, mClient.textChanged);
    }

    public void testPrivateModeSaveRestoresBothStates() {
        String modes = "\033[?2026;2004;1003;5";
        for (boolean enabled : new boolean[]{true, false}) {
            append(modes + (enabled ? "h" : "l") + modes + "s" + modes + (enabled ? "l" : "h") + modes + "r");
            assertEquals(enabled, mEmulator.isSynchronizedOutputActive());
            assertEquals(enabled, mEmulator.isBracketedPasteModeEnabled());
            assertEquals(enabled, mEmulator.isMouseTrackingActive());
            assertEquals(enabled, mEmulator.isReverseVideo());
        }
    }

    public void testSameDrainCloseAndReopenPresentsOnlyTheCompletedFrame() {
        append("\033[?2026hA");
        mSession.onColorsChanged();
        mSession.notifyScreenUpdate();
        append("\033[?2026l\033[?2026hB");
        mSession.onColorsChanged();
        mSession.notifyScreenUpdate();
        assertEquals(1, mClient.textChanged);
        assertEquals(1, mClient.colorsChanged);
        assertEquals("A", firstCompletedLine(mEmulator.getRendererState()));
        mSession.notifyScreenUpdate();
        assertEquals(1, mClient.textChanged);
        append("\033[?2026l");
        mSession.notifyScreenUpdate();
        assertEquals(2, mClient.textChanged);
        assertEquals(2, mClient.colorsChanged);
        assertEquals("AB", firstCompletedLine(mEmulator.getRendererState()));
    }

    public void testRepeatedSetRetainsOriginalSnapshotAndDefersPresentation() {
        append("old\033[?2026h");
        mSession.notifyScreenUpdate();
        TerminalRendererState completed = mEmulator.getRendererState();

        append("\rNEW\033[?2026h");
        mSession.notifyScreenUpdate();
        assertTrue(mEmulator.isSynchronizedOutputActive());
        assertEquals(0, mClient.textChanged);
        assertSame(completed, mEmulator.getRendererState());
        assertEquals("old", firstCompletedLine(completed));

        append("\033[?2026l");
        mSession.notifyScreenUpdate();
        assertFalse(mEmulator.isSynchronizedOutputActive());
        assertEquals(1, mClient.textChanged);
        assertSame(mEmulator, mEmulator.getRendererState());
        assertEquals("NEW", firstCompletedLine(mEmulator.getRendererState()));
    }

    public void testWatchdogPresentsAndEndsAbandonedFrame() {
        append("\033[?2026habc");
        mSession.notifyScreenUpdate();
        assertEquals(0, mClient.textChanged);
        assertNotSame(mEmulator, mEmulator.getRendererState());

        mSession.handleSynchronizedOutputTimeout();
        assertFalse(mEmulator.isSynchronizedOutputActive());
        assertSame(mEmulator, mEmulator.getRendererState());
        assertEquals(1, mClient.textChanged);
    }

    public void testRendererRetainsCompletedVisibleScreenDuringFrame() {
        append("old");
        append("\033[?2026h");
        TerminalRendererState completed = mEmulator.getRendererState();
        assertNotSame(mEmulator, completed);
        assertEquals("old", firstCompletedLine(completed));
        assertEquals(0, completed.getScreen().getActiveTranscriptRows());
        assertEquals(ROWS, completed.getScreen().mTotalRows);

        append("\rNEW");
        assertEquals("NEW", firstCompletedLine(mEmulator));
        assertEquals("old", firstCompletedLine(mEmulator.getRendererState()));

        append("\033[?2026l");
        assertSame(mEmulator, mEmulator.getRendererState());
        assertEquals("NEW", firstCompletedLine(mEmulator.getRendererState()));
    }

    public void testRendererFreezesCursorEnablementIndependentlyOfBlinkPhase() {
        mEmulator.setCursorBlinkingEnabled(true);
        mEmulator.setCursorBlinkState(false);
        append("\033[?2026h\033[?25l");
        TerminalRendererState completed = mEmulator.getRendererState();
        assertTrue(completed.isCursorEnabled());
        assertFalse(completed.shouldCursorBeVisible());
        assertFalse(mEmulator.isCursorEnabled());

        mEmulator.setCursorBlinkState(true);
        append("\033[?2026l\033[?2026h\033[?25h");
        assertFalse(mEmulator.getRendererState().isCursorEnabled());
        assertTrue(mEmulator.shouldCursorBeVisible());
        append("\033[?2026l");
        assertTrue(mEmulator.getRendererState().isCursorEnabled());
    }

    public void testRendererSnapshotSharesPaletteUntilOscChangeAndSurvivesReset() {
        append("\033[?2026h");
        TerminalRendererState completed = mEmulator.getRendererState();
        int completedColor = completed.getPalette()[0];
        long version = completed.getPaletteVersion();
        assertSame(completed.getPalette(), mEmulator.getPalette());
        append("\033]4;0;#112233\007");
        assertEquals(0xff112233, mEmulator.getPalette()[0]);
        assertTrue(mEmulator.getPaletteVersion() > version);
        assertEquals(version, completed.getPaletteVersion());
        assertNotSame(completed.getPalette(), mEmulator.getPalette());

        assertEquals(completedColor, completed.getPalette()[0]);
        assertTrue(completedColor != mEmulator.getPalette()[0]);
        long changed = mEmulator.getPaletteVersion();
        mEmulator.reset();
        assertTrue(mEmulator.getPaletteVersion() > changed);
        assertEquals(completedColor, completed.getPalette()[0]);
        assertSame(mEmulator, mEmulator.getRendererState());
    }

    public void testOnlyTouchedRowsDetachAcrossTextStyleWrapAndBitmapChanges() throws Exception {
        append("\033]8;;https://example.org\033\\日a\033]8;;\033\\");
        TerminalBuffer live = mEmulator.getScreen();
        long image = TextStyle.encodeTerminalBitmap(7, 0, 0);
        live.setChar(0, 1, '+', image);
        // Android local JVM tests have no pixel allocator. Retain a real placement by identity.
        TerminalBitmap placement = new TerminalBitmap(mClient, 7, null, 1, 1, 0, null);
        var field = TerminalBuffer.class.getDeclaredField("mTerminalBitmaps");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        var placements = (java.util.Map<Integer, TerminalBitmap>) field.get(live);
        placements.put(7, placement);
        append("\033[?2026h");
        TerminalBuffer frame = mEmulator.getRendererState().getScreen();
        TerminalRow text = frame.getRowIfAllocated(0);
        TerminalRow bitmap = frame.getRowIfAllocated(1);
        assertSame(text, live.getRowIfAllocated(0));
        assertSame(bitmap, live.getRowIfAllocated(1));
        long before = text.getVersion();
        long style = text.getStyle(0);
        live.setLineWrap(0);
        assertTrue(live.getRowIfAllocated(0).getVersion() > before);
        assertSame(bitmap, live.getRowIfAllocated(1));
        live.setOrClearEffect(TextStyle.CHARACTER_ATTRIBUTE_BOLD, true, false, true, 0, 4, 0, 0, 1, 2);
        append("\rNEW");
        assertEquals("NEW ", firstCompletedLine(mEmulator)); // Wrapped lines retain trailing spaces.
        assertEquals("日a", firstCompletedLine(mEmulator.getRendererState()));
        assertEquals("https://example.org", mEmulator.getHyperlinkAt(1, 0));
        assertEquals(style, text.getStyle(0));
        assertEquals(before, text.getVersion());
        assertFalse(frame.getLineWrap(0));
        assertEquals(0, text.findStartOfColumn(1));
        live.discardTerminalBitmapPlacements();
        assertNull(live.getTerminalBitmap(image));
        assertSame(placement, frame.getTerminalBitmap(image));
        assertEquals(image, bitmap.getStyle(0));
        assertTrue(bitmap.mHasTerminalBitmap);
        assertFalse(live.getRowIfAllocated(1).mHasTerminalBitmap);
    }

    public void testVisualCallbacksAreDeferredWithText() {
        append("\033[?2026h");
        mEmulator.doDecSetOrReset(false, 25);
        mSession.onColorsChanged();
        mSession.notifyScreenUpdate();

        assertEquals(0, mClient.cursorStateChanged);
        assertEquals(0, mClient.colorsChanged);
        assertEquals(0, mClient.textChanged);

        append("\033[?2026l");
        mSession.notifyScreenUpdate();

        assertEquals(1, mClient.cursorStateChanged);
        assertFalse(mClient.lastCursorState);
        assertEquals(1, mClient.colorsChanged);
        assertEquals(1, mClient.textChanged);
    }

    private String firstCompletedLine(TerminalRendererState state) {
        return state.getScreen().getSelectedText(0, 0, COLUMNS - 1, 0);
    }

    private void append(String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        mEmulator.append(bytes, bytes.length);
    }

    private static final class MockTerminalSessionClient implements TerminalSessionClient {
        int textChanged;
        int colorsChanged;
        int cursorStateChanged;
        boolean lastCursorState;

        void resetCounts() {
            textChanged = 0;
            colorsChanged = 0;
            cursorStateChanged = 0;
            lastCursorState = true;
        }

        @Override
        public void onTextChanged(TerminalSession changedSession) {
            textChanged++;
        }

        @Override
        public void onTitleChanged(TerminalSession changedSession) {
        }

        @Override
        public void onSessionFinished(TerminalSession finishedSession) {
        }

        @Override
        public void onCopyTextToClipboard(TerminalSession session, String text) {
        }

        @Override
        public void onPasteTextFromClipboard(TerminalSession session) {
        }

        @Override
        public void onBell(TerminalSession session) {
        }

        @Override
        public void onColorsChanged(TerminalSession session) {
            colorsChanged++;
        }

        @Override
        public void onTerminalCursorStateChange(boolean state) {
            cursorStateChanged++;
            lastCursorState = state;
        }

        @Override
        public void setTerminalShellPid(TerminalSession session, int pid) {
        }

        @Override
        public Integer getTerminalCursorStyle() {
            return null;
        }

        @Override
        public void logError(String tag, String message) {
        }

        @Override
        public void logWarn(String tag, String message) {
        }

        @Override
        public void logInfo(String tag, String message) {
        }

        @Override
        public void logDebug(String tag, String message) {
        }

        @Override
        public void logVerbose(String tag, String message) {
        }

        @Override
        public void logStackTraceWithMessage(String tag, String message, Exception e) {
        }

        @Override
        public void logStackTrace(String tag, Exception e) {
        }
    }
}
