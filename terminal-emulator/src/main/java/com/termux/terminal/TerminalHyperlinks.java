package com.termux.terminal;

import java.util.HashMap;

import static com.termux.terminal.TerminalEmulator.MAX_HYPERLINKS;

/** Retains OSC 8 links while their IDs are referenced by either screen buffer. */
final class TerminalHyperlinks {
    private final TerminalBuffer main;
    private final TerminalBuffer alternate;

    TerminalHyperlinks(TerminalBuffer main, TerminalBuffer alternate) {
        this.main = main;
        this.alternate = alternate;
    }

    private String[] mHyperlinkUris = new String[MAX_HYPERLINKS + 1];
    private boolean mHyperlinkUrisShared;
    private final String[] mHyperlinkKeys = new String[MAX_HYPERLINKS + 1];
    private final HashMap<String, Integer> mHyperlinkIds = new HashMap<>();
    // The link cells are printed under now, 0 for none. Not part of the pen SGR resets or DECSC saves.
    /** The open OSC 8 hyperlink, or {@link #NO_HYPERLINK} when none is open. */
    private static final int NO_HYPERLINK = 0;
    private int mHyperlinkId = NO_HYPERLINK;
    private int mNextHyperlink = 1;
    /** Opens since the table was last swept. */
    private int mHyperlinkOpensSinceSweep = 0;

    /**
     * OSC 8. {@code parameters} is everything after "8;": "params;URI", where params is a ':'-separated list
     * of key=value pairs and only id= means anything. An empty URI closes the link. A sequence with no URI field at all
     * is malformed and also closes it, so a link never runs on past a sequence meant to end it.
     */
    void open(String parameters) {
        int split = parameters.indexOf(';');
        String uri = split < 0 ? "" : parameters.substring(split + 1);
        if (uri.isEmpty()) {
            mHyperlinkId = NO_HYPERLINK;
            return;
        }
        String id = null;
        for (String parameter : parameters.substring(0, split).split(":", -1))
            if (parameter.startsWith("id=") && parameter.length() > 3) id = parameter.substring(3);
        String key = id == null ? null : id + '\u0000' + uri;
        Integer existing = key == null ? null : mHyperlinkIds.get(key);
        mHyperlinkId = existing != null ? existing : allocateHyperlink(key, uri);
    }

    private void setHyperlinkUri(int id, String uri) {
        if (mHyperlinkUrisShared) {
            mHyperlinkUris = mHyperlinkUris.clone();
            mHyperlinkUrisShared = false;
        }
        mHyperlinkUris[id] = uri;
    }

    private int allocateHyperlink(String key, String uri) {
        mHyperlinkOpensSinceSweep++;
        int id = freeHyperlink();
        // A sweep reads every cell of both buffers, so a table still full after one waits a quarter of its size in
        // opens before the next: bounded work however many links are live.
        if (id == 0 && mHyperlinkOpensSinceSweep >= MAX_HYPERLINKS / 4) {
            mHyperlinkOpensSinceSweep = 0;
            sweepHyperlinks();
            id = freeHyperlink();
        }
        if (id == 0) return 0;
        setHyperlinkUri(id, uri);
        mHyperlinkKeys[id] = key;
        if (key != null) mHyperlinkIds.put(key, id);
        mNextHyperlink = id % MAX_HYPERLINKS + 1;
        return id;
    }

    private int freeHyperlink() {
        for (int step = 0; step < MAX_HYPERLINKS; step++) {
            int id = (mNextHyperlink - 1 + step) % MAX_HYPERLINKS + 1;
            if (mHyperlinkUris[id] == null) return id;
        }
        return 0;
    }

    /** Frees every id no cell of either buffer holds, and that is not the link being printed now. */
    private void sweepHyperlinks() {
        boolean[] live = new boolean[MAX_HYPERLINKS + 1];
        live[mHyperlinkId] = true;
        for (TerminalBuffer buffer : new TerminalBuffer[]{main, alternate})
            for (TerminalRow row : buffer.mLines)
                if (row != null && row.mLinks != null)
                    for (int link : row.mLinks) live[link] = true;
        for (int id = 1; id <= MAX_HYPERLINKS; id++) {
            if (live[id] || mHyperlinkUris[id] == null) continue;
            if (mHyperlinkKeys[id] != null) mHyperlinkIds.remove(mHyperlinkKeys[id]);
            setHyperlinkUri(id, null);
            mHyperlinkKeys[id] = null;
        }
    }

    int activeId() {
        return mHyperlinkId;
    }

    String uri(int id) {
        return id > 0 && id <= MAX_HYPERLINKS ? mHyperlinkUris[id] : null;
    }

    String[] snapshotUris() {
        mHyperlinkUrisShared = true;
        return mHyperlinkUris;
    }

    void close() {
        mHyperlinkId = NO_HYPERLINK;
    }

    void reclaimAfterScreenReset() {
        sweepHyperlinks();
        mHyperlinkOpensSinceSweep = 0;
    }
}
