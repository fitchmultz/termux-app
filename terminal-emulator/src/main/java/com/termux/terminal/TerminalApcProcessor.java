package com.termux.terminal;

import android.graphics.Bitmap;

import static com.termux.terminal.TerminalEscapeParser.ESC_APC;
import static com.termux.terminal.TerminalEscapeParser.ESC_APC__ESC;
import static com.termux.terminal.TerminalEscapeParser.TERMINAL_CONTROL_ARGS__DEFAULT_MAX_LENGTH;

/** Handles Kitty graphics carried by APC, including pending uploads and placements. */
final class TerminalApcProcessor {
    private final TerminalEmulator terminal;
    private final TerminalEscapeParser parser;

    TerminalApcProcessor(TerminalEmulator terminal, TerminalEscapeParser parser) {
        this.terminal = terminal;
        this.parser = parser;
    }

    private KittyImage mKittyImage, mKittyPending;
    /**
     * Phase of the APC string being received: reading its type, ignoring it, reading a Kitty
     * graphics header into {@link TerminalEscapeParser#controlArgs()}, or streaming its payload.
     */
    private enum ApcPhase { TYPE, IGNORED, HEADER, PAYLOAD }
    private ApcPhase mApcPhase = ApcPhase.TYPE;

    /**
     * Receive {@link TerminalEscapeParser#ESC_APC}. Check its docs for more info.
     */
    void receive(int b) {
        if (b == 27) {
            parser.continueSequence(ESC_APC__ESC);
            return;
        }
        switch (mApcPhase) {
            case TYPE:
                mApcPhase = b == 'G' ? ApcPhase.HEADER : ApcPhase.IGNORED;
                break;
            case HEADER:
                if (b == ';') startKittyCommand();
                else if (parser.controlArgs().length() < TERMINAL_CONTROL_ARGS__DEFAULT_MAX_LENGTH) parser.controlArgs().appendCodePoint(b);
                else {
                    startKittyCommand();
                    mKittyImage.fail("EINVAL");
                }
                break;
            case PAYLOAD:
                mKittyImage.read(b);
                break;
            case IGNORED:
                break;
        }
        parser.continueSequence(ESC_APC);
    }

    void receiveEsc(int b) {
        if (b == '\\') {
            if (isApcGraphics()) doApc();
            clearApcTypeVariables();
            parser.finishSequence();
        } else {
            if (isApcGraphics()) {
                if (mApcPhase != ApcPhase.PAYLOAD) startKittyCommand();
                mKittyImage.fail("EINVAL");
            }
            parser.continueSequence(b == 27 ? ESC_APC__ESC : ESC_APC);
        }
    }

    /** Whether the current APC string is Kitty graphics rather than an ignored type. */
    private boolean isApcGraphics() {
        return mApcPhase == ApcPhase.HEADER || mApcPhase == ApcPhase.PAYLOAD;
    }

    void clearApcTypeVariables() {
        mApcPhase = ApcPhase.TYPE;
        mKittyImage = null;
        parser.clearTerminalControlArgs();
    }

    private void startKittyCommand() {
        KittyImage command = new KittyImage(parser.controlArgs());
        parser.clearTerminalControlArgs();
        if (mKittyPending != null && command.continuation) {
            mKittyPending.continueWith(command);
            command = mKittyPending;
        }
        mKittyPending = null; // A new action, notably delete, aborts a pending upload.
        mKittyImage = command;
        mApcPhase = ApcPhase.PAYLOAD;
        command.start();
    }

    private void doApc() {
        if (mApcPhase != ApcPhase.PAYLOAD) startKittyCommand(); // Pi's placement/delete commands have no ';'.
        KittyImage command = mKittyImage;
        if (command.error == null && command.more) {
            mKittyPending = command;
            return;
        }
        try {
            if (command.error == null) {
                switch (command.action) {
                    case 'd':
                        boolean visible = command.delete == 'a' || command.delete == 'A';
                        if (!visible && command.imageId == 0) command.fail("EINVAL");
                        else terminal.getScreen().deleteKittyPlacements(command.imageId, command.placementId,
                            visible, Character.isUpperCase(command.delete));
                        break;
                    case 'p':
                        Bitmap stored = terminal.getScreen().getKittyImage(command.imageId);
                        if (stored == null) command.fail("ENOENT");
                        else placeKittyImage(command, stored);
                        break;
                    default:
                        byte[] data = command.finish();
                        if (data == null) break;
                        Bitmap source = TerminalBitmap.decodeKitty(command, data);
                        if (source == null) { command.fail("EBADDATA"); break; }
                        if (command.action != 'q') {
                            terminal.getScreen().storeKittyImage(command.imageId, source);
                            if (command.action == 'T') placeKittyImage(command, source);
                        }
                        break;
                }
            }
        } catch (RuntimeException | OutOfMemoryError failure) {
            command.fail("ENOSPC"); // Constant, payload-free response; never log decoder messages.
        }
        if (command.imageId != 0 && command.quiet < (command.error == null ? 1 : 2)) {
            String placement = command.placementId == 0 ? "" : ",p=" + command.placementId;
            terminal.mSession.write("\033_Gi=" + command.imageId + placement + ";" +
                (command.error == null ? "OK" : command.error + ":graphics command failed") + "\033\\");
        }
    }

    private void placeKittyImage(KittyImage command, Bitmap source) {
        TerminalBuffer target = terminal.beginImagePlacement();
        int right = target.getImageRightMargin();
        boolean canScroll = target.canScrollImage();
        int[] delta;
        try {
            delta = target.addKittyImage(source, command, terminal.getCursorCol(), terminal.getCursorRow(),
                terminal.getCellWidthPixels(), terminal.getCellHeightPixels());
        } finally {
            target.endImagePlacement();
        }
        if (delta == null) { command.fail("EINVAL"); return; }
        if (!command.noMove) {
            // Kitty's production graphics.c moves by effective rows-1, unlike its prose.
            terminal.advanceImageRows(Math.max(0, delta[0] - 1), canScroll);
            terminal.setCursorCol(Math.min(right - 1, terminal.getCursorCol() + delta[1]));
        }
    }

    void discardUpload() {
        mKittyPending = null;
    }
}
