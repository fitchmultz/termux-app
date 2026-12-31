package com.termux.app.terminal;

import android.app.Application;

import com.termux.app.terminal.PiSelectionResolver.Client;
import com.termux.app.terminal.PiSelectionResolver.DisplayedSelectionExtractor;
import com.termux.app.terminal.PiSelectionResolver.Pane;
import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TextStyle;
import com.termux.terminal.WcWidth;
import com.termux.view.textselection.TerminalSelectionSnapshot;

import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.List;

import static com.termux.app.terminal.PiSelectionResolver.findClient;
import static com.termux.app.terminal.PiSelectionResolver.findPane;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, shadows = TestSessions.NoPty.class)
public class PiSelectionViewportTest {
    private static final String TTY = "/dev/pts/9";
    private static final String INBOX = "/tmp/pmx-aB0Xz9/s";
    private static final String CLIENT = TTY + ":::@1:::80:::24:::80:::23:::on:::bottom::::::";
    private static final String PANE = "%7:::0:::0:::80:::23:::0:::0:::node:::" + INBOX + ":::sid";
    private static final Pane FULL = new Pane("%7", 0, 0, 80, 23, INBOX, "sid");

    private TerminalSession session;
    private TerminalBuffer screen;

    @Before
    public void setup() {
        session = TestSessions.create("Pi");
        screen = session.getEmulator().getScreen();
    }

    private void put(int x, int y, String text) {
        for (int cp : text.codePoints().toArray()) {
            int width = WcWidth.width(cp);
            screen.setChar(width == 0 ? x - 1 : x, y, cp, TextStyle.NORMAL);
            x += width;
        }
    }

    private TerminalSelectionSnapshot select(int x1, int y1, int x2, int y2) {
        return new TerminalSelectionSnapshot(TerminalSelectionSnapshot.Action.COPY, session,
            session.getEmulator().getRendererState(), 0, true, x1, y1, x2, y2);
    }

    @Test
    public void physicalRowsPreservePillAndIndentationAndSendOnlyDigestAndRelativeRange() throws Exception {
        String pill = "  \u00a0In\u00a0progress Waiting for...";
        put(5, 5, pill);
        screen.setLineWrap(5);
        put(3, 6, "  the second line");
        Pane pane = new Pane("%3", 3, 3, 34, 9, INBOX, "test");
        TerminalSelectionSnapshot s = select(5, 5, 19, 6);
        put(5, 5, "new output");
        assertEquals(pill + "\n  the second line", DisplayedSelectionExtractor.extract(s, pane));
        String frame = new String(DisplayedSelectionExtractor.request(s, pane), UTF_8);
        assertEquals(frame.length() - 1, frame.indexOf('\n'));
        JSONObject request = new JSONObject(frame);
        assertEquals("The displayed text is never sent to the inbox", 8, request.length());
        assertEquals("selection", request.get("kind"));
        assertEquals("%3", request.get("paneId"));
        assertEquals("test", request.get("sessionId"));
        assertEquals(2, request.get("startRow"));
        assertEquals(2, request.get("startCol"));
        assertEquals(3, request.get("endRow"));
        assertEquals(17, request.get("endCol"));
        assertEquals("f9a1c86e14fc24c4df8c0f42f799c743a2a7175e5ee47a117d6ff42e61449277",
            request.get("displayHash"));
        Pane oversized = new Pane("%3", 3, 3, 34, 9, INBOX, "界".repeat(300));
        assertNull(DisplayedSelectionExtractor.request(s, oversized));
    }

    @Test
    public void wideEdgesAndCombiningCellsRemainIntactAfterLiveRowChanges() throws Exception {
        put(0, 1, "A界e\u0301🙂Z");
        TerminalSelectionSnapshot s = select(2, 1, 4, 1);
        put(0, 1, "abcdefg");
        assertEquals("界e\u0301🙂", DisplayedSelectionExtractor.extract(s, FULL));
        JSONObject request = new JSONObject(new String(DisplayedSelectionExtractor.request(s, FULL), UTF_8));
        assertEquals(1, request.getInt("startCol"));
        assertEquals(6, request.getInt("endCol"));
    }

    @Test
    public void onlyFinalTrimRemovesNbspAndKittyMarksDoNotLeak() {
        put(0, 0, "A" + Character.toString(0x10EEEE) + "\u0301\u0335B\u00a0   ");
        put(0, 1, "  C\u00a0\u1680\u2007\u202f\u205f\u3000\ufeff");
        assertEquals("AB\u00a0\n  C", DisplayedSelectionExtractor.extract(select(0, 0, 79, 2), FULL));
        assertNull(DisplayedSelectionExtractor.extract(select(0, 2, 79, 2), FULL));
    }

    @Test
    public void scrollbarIsPerContiguousRunAndDoesNotClipRequestEnd() throws Exception {
        Pane pane = new Pane("%3", 3, 1, 5, 10, INBOX, "test");
        String edge = "││││!█│▒▏X";
        for (int i = 0; i < edge.length(); i++) put(3, i + 1, "line" + edge.charAt(i));
        TerminalSelectionSnapshot s = select(3, 1, 7, 9);
        assertEquals("line│\nline│\nline│\nline│\nline!\nline\nline\nline\nline",
            DisplayedSelectionExtractor.extract(s, pane));
        JSONObject request = new JSONObject(new String(DisplayedSelectionExtractor.request(s, pane), UTF_8));
        assertEquals(5, request.getInt("endCol"));
        // The selected rows alone do not include the thumb.
        assertEquals("line\nline\nline", DisplayedSelectionExtractor.extract(select(3, 7, 7, 9), pane));
        assertEquals("lineX", DisplayedSelectionExtractor.extract(select(3, 10, 7, 10), pane));
    }

    @Test
    public void exactClientTtyAndDimensionsDetermineTheViewportNotTheWindowSize() {
        TerminalSelectionSnapshot s = select(1, 2, 4, 2);
        String unrelated = CLIENT.replace(TTY, TTY + "0").replace("@1", "@2");
        assertNull(findClient(unrelated, TTY, s));
        assertEquals(new Client("@1", 0, 0, 0), findClient(unrelated + "\n" + CLIENT, TTY, s));
        String top = CLIENT.replace("bottom", "top");
        assertEquals(new Client("@1", 1, 0, 0), findClient(top, TTY, s));
        assertEquals(new Client("@1", 0, 0, 0), findClient(top.replace("on", "off"), TTY, s));
        assertEquals(new Client("@1", 2, 0, 0), findClient(top.replace("on", "2"), TTY, s));
        assertNull(findClient(CLIENT.replace("80:::24", "0:::24"), TTY, s));
        assertNull(findClient(CLIENT.replace("80:::24", "80:::0"), TTY, s));
        assertNull(findClient(CLIENT.replace("80:::24", "81:::24"), TTY, s));
    }

    @Test
    public void phoneCanSelectVisibleProseInWiderSharedWindow() throws Exception {
        session.getEmulator().resize(72, 38, 8, 16);
        screen = session.getEmulator().getScreen();
        put(2, 2, "hello");
        put(0, 3, "  world");
        TerminalSelectionSnapshot single = select(2, 2, 6, 2);
        Client client = findClient(TTY + ":::@0:::72:::38:::91:::35:::on:::bottom:::0:::0", TTY, single);
        assertEquals(new Client("@0", 0, 0, 0), client);
        String window = PANE.replace("80:::23", "91:::35");
        Pane pane = findPane(window, client, single);
        assertEquals("hello", DisplayedSelectionExtractor.extract(single, pane));
        TerminalSelectionSnapshot multi = select(2, 2, 6, 3);
        assertEquals(pane, findPane(window, client, multi));
        assertEquals("hello\n  world", DisplayedSelectionExtractor.extract(multi, pane));
        JSONObject request = new JSONObject(new String(DisplayedSelectionExtractor.request(multi, pane), UTF_8));
        assertEquals(2, request.getInt("startCol"));
        assertEquals(7, request.getInt("endCol"));
        assertEquals(2, request.getInt("startRow"));
        assertEquals(3, request.getInt("endRow"));

        // The viewport edge is not the pane's scrollbar column.
        for (int y = 2; y < 6; y++) put(71, y, y == 2 ? "█" : "│");
        assertEquals("█", DisplayedSelectionExtractor.extract(select(71, 2, 71, 2), pane));
    }

    @Test
    public void pannedWindowTranslatesSnappedEndpointsAndRequiresVisibleLineStarts() throws Exception {
        put(1, 2, "界ab日");
        TerminalSelectionSnapshot single = select(2, 2, 5, 2);
        Client client = findClient(TTY + ":::@1:::80:::24:::103:::40:::on:::top:::12:::5", TTY, single);
        assertEquals(new Client("@1", 1, 12, 5), client);
        String window = "%7:::4:::3:::82:::35:::0:::0:::node:::" + INBOX + ":::sid";
        Pane pane = findPane(window, client, single);
        assertEquals("界ab日", DisplayedSelectionExtractor.extract(single, pane));
        JSONObject request = new JSONObject(new String(DisplayedSelectionExtractor.request(single, pane), UTF_8));
        assertEquals(9, request.getInt("startCol"));
        assertEquals(15, request.getInt("endCol"));
        assertEquals(3, request.getInt("startRow"));
        assertEquals(3, request.getInt("endRow"));
        assertNull(findPane(window, client, select(1, 2, 3, 3)));
        assertNull(findPane(window, client, select(1, 0, 3, 0)));
        assertNull(findPane(window, client, select(1, 2, 74, 2)));
        assertNotNull(findPane(window.replace(":::4:::3", ":::12:::3"), client, select(1, 2, 3, 3)));
    }

    @Test
    public void onlyOneLivePiPaneMayContainBothEndpoints() {
        Client bottom = new Client("@1", 0, 0, 0);
        TerminalSelectionSnapshot s = select(41, 2, 45, 3);
        assertEquals(FULL, findPane(PANE, bottom, s));
        String left = PANE.replace("80:::23", "39:::20");
        String right = "%8:::40:::0:::40:::20:::0:::0:::pi:::" + INBOX + ":::sid";
        String split = left + "\n" + right;
        assertEquals(new Pane("%8", 40, 2, 40, 20, INBOX, "sid"), findPane(split, new Client("@1", 2, 0, 0), s));
        assertNull(findPane(split, new Client("@1", 2, 0, 0), select(41, 1, 45, 2)));
        assertNull(findPane(split, bottom, select(10, 0, 50, 1)));
        assertNull(findPane(split, bottom, select(50, 0, 10, 1)));
        assertNull(findPane(split, bottom, select(45, 2, 41, 2)));
        assertNull(findPane(right + "\n" + right, bottom, s));
        assertNull(findPane(PANE.replace("23:::0:::0", "23:::1:::0"), bottom, s));
        assertNull(findPane(PANE.replace("23:::0:::0", "23:::0:::1"), bottom, s));
        for (String command : List.of("sh", "Bash", "zsh", "fish", "dash", "ash", "ksh", "csh", "tcsh",
            "nu", "elvish", "xonsh", "tmux", "TMUX: client", "")) {
            assertNull(command, findPane(PANE.replace("node", command), bottom, s));
        }
        assertNull(findPane(PANE.replace(INBOX, ""), bottom, s));
        assertNull(findPane(PANE.replace("sid", ""), bottom, s));
    }
}
