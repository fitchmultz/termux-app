package com.termux.app.terminal;

import android.app.Application;
import android.system.OsConstants;
import android.system.StructStat;

import com.termux.view.textselection.TerminalSelectionSnapshot;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static com.termux.app.terminal.PiSelectionResolver.exchange;
import static com.termux.app.terminal.PiSelectionResolver.validInbox;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class)
public class PiSelectionInboxTest {
    private static final String INBOX = "/tmp/pmx-aB0Xz9/s";

    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    private static StructStat stat(int mode, int uid) {
        return new StructStat(0, 0, mode, 1, uid, 0, 0, 0, 0, 0, 0, 0, 0);
    }

    @Test
    public void inboxMustBePrivateOwnedDirectoryAndOwnedSocket() throws Exception {
        int dir = OsConstants.S_IFDIR | 0700, socket = OsConstants.S_IFSOCK | 0600;
        PiSelectionResolver.StatReader valid = path -> stat(path.endsWith("/s") ? socket : dir, 42);
        assertTrue(validInbox(INBOX, 42, valid));
        for (String bad : List.of("pmx-abc123/s", "/tmp/pmx-ABCDE/s", "/pmx-ab.123/s",
            "/tmp/../pmx-abc123/s", "/tmp/pmx-abc123/s/other")) {
            assertFalse(bad, validInbox(bad, 42, valid));
        }
        assertFalse(validInbox(INBOX, 43, valid));
        assertFalse(validInbox(INBOX, 42, path -> path.equals(INBOX) ? stat(socket, 43) : stat(dir, 42)));
        assertFalse(validInbox(INBOX, 42, path -> path.equals(INBOX) ? stat(socket, 42) : stat(dir | 0055, 42)));
        assertFalse(validInbox(INBOX, 42, path -> path.equals(INBOX) ? stat(OsConstants.S_IFREG, 42) : stat(dir, 42)));
        assertFalse(validInbox(INBOX, 42, path -> path.equals(INBOX) ? stat(socket, 42) : stat(OsConstants.S_IFLNK, 42)));
    }

    private static String reply(String frame) throws IOException {
        byte[] request = "{\"kind\":\"selection\"}\n".getBytes(UTF_8);
        ByteArrayOutputStream sent = new ByteArrayOutputStream();
        String text = exchange(new ByteArrayInputStream(frame.getBytes(UTF_8)), sent, request);
        assertArrayEquals(request, sent.toByteArray());
        return text;
    }

    @Test
    public void socketAcceptsOnlyOneCompleteSelectedFrame() throws Exception {
        String valid = "{\"status\":\"selected\",\"text\":\"first\\n二\"}\n";
        assertEquals("first\n二", reply(valid));
        assertEquals("", reply("{\"status\":\"selected\",\"text\":\"\"}\n"));
        for (String invalid : List.of(valid.replace("selected", "stale"), "{\"status\":\"selected\"}\n",
            "{\"status\":\"selected\",\"text\":null}\n", "{\"status\":\"selected\",\"text\":1}\n",
            valid.stripTrailing(), valid + valid, valid + "x")) {
            assertNull(invalid, reply(invalid));
        }
        for (String malformed : List.of("{broken}\n", valid.stripTrailing() + " garbage\n")) {
            assertThrows(malformed, IOException.class, () -> reply(malformed));
        }
    }

    @Test
    public void replyPayloadLimitDoesNotCountTheTerminatingLf() throws Exception {
        String start = "{\"status\":\"selected\",\"text\":\"";
        String end = "\"}";
        int budget = 2 * 1024 * 1024 - start.length() - end.length();
        String text = "界".repeat(budget / 3) + "x".repeat(budget % 3);
        assertEquals(text, reply(start + text + end + "\n"));
        assertNull(reply(start + text + "x" + end + "\n"));
        // With an 8192-byte read buffer, a max-length frame can put LF and trailing junk in a later read.
        assertNull(reply(start + text + end + "\nx"));
    }

    @Test
    public void tmuxIgnoresStderrAndKillsAnOversizedUnterminatedListing() throws Exception {
        PiSelectionResolver resolver = new PiSelectionResolver();
        var lookup = resolver.new Lookup(TerminalSelectionSnapshot.Action.COPY, result -> {}, "");
        Path pidFile = temp.newFile("listing.pid").toPath();
        try {
            assertEquals("client\n", PiSelectionResolver.runTmux(lookup, new ProcessBuilder("/bin/sh", "-c",
                "printf 'client\\n'; printf 'tmux warning\\n' >&2")));
            String oversized = PiSelectionResolver.runTmux(lookup, new ProcessBuilder("/bin/sh", "-c",
                "printf '%s' \"$$\" > \"$1\"; head -c 262145 /dev/zero; exec sleep 4",
                "tmux-fixture", pidFile.toString()));
            assertNull(oversized);
            String pid = Long.toString(Long.parseLong(Files.readString(pidFile)));
            Process check = new ProcessBuilder("/bin/sh", "-c",
                "for i in 1 2 3 4 5 6 7 8 9 10; do kill -0 \"$1\" 2>/dev/null || exit 0; sleep 0.05; done; exit 1",
                "tmux-fixture", pid).start();
            assertEquals("The oversized tmux process must be reaped", 0, check.waitFor());
        } finally {
            resolver.shutdown();
        }
    }
}
