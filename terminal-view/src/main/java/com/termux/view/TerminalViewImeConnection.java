package com.termux.view;

import android.content.Context;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.Selection;
import android.text.TextUtils;
import android.view.KeyEvent;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.ExtractedText;
import android.view.inputmethod.ExtractedTextRequest;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;

import com.termux.terminal.KeyHandler;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalSession;

/**
 * The IME connection {@link TerminalView} serves.
 *
 * <p>{@code ABSENT}: no connection; {@code BOUND}: one {@link BaseInputConnection} is served,
 * either the opt-in composing editor or the legacy OFF/Honeyboard editor.
 *
 * <p>Invalidating returns to {@code ABSENT} and bumps {@link #generation}. Every deferred
 * runnable, queued restart and per-connection callback compares that generation (and its own
 * close flag), so work belonging to a replaced connection is dropped instead of replayed.
 * Rebound editors are requested without asking the keyboard to appear; a window-focus loss
 * defers the request until the matching gain.
 */
final class TerminalViewImeConnection {

    private final TerminalView mView;

    private BaseInputConnection connection;
    private TerminalSession adoptedInitialSession;
    private BaseInputConnection acceptedWriteConnection;
    private boolean missedRebind;
    private long generation;
    private long queuedRestartGeneration = -1;
    private boolean composingEnabled;
    private boolean hadBoundSession;
    private boolean initialUnboundEligible;
    private boolean charBased;
    private boolean honeyboard;
    /** Every served connection is session-bound, including ordinary OFF editors. */
    private boolean restartAfterSessionChange;
    /** Only composing editors need invalidation on window-focus loss alone. */
    private boolean invalidateOnWindowFocusLoss;
    /** Defer rebinding after a known window-focus loss until the matching gain callback. */
    private boolean windowFocusLost;
    String previewText;
    char[] previewChars;
    int previewCursor = -1;

    TerminalViewImeConnection(TerminalView view) {
        mView = view;
    }

    /** Return to ABSENT and make every deferred runnable of the old connection stale. */
    void invalidate() {
        // An uncommitted preview belongs to its original editor/session, never a new pane.
        if (composingEnabled && connection != null) connection.getEditable().clear();
        connection = null;
        adoptedInitialSession = null;
        acceptedWriteConnection = null;
        generation++;
        composingEnabled = false;
        charBased = false;
        honeyboard = false;
        setComposingTextPreview(null, -1);
    }

    /** Make the connection just created by {@link #onCreateInputConnection(EditorInfo)} current. */
    private void adopt(BaseInputConnection served, boolean composing, boolean unboundEligible,
                       boolean charBased, boolean honeyboard) {
        connection = served;
        adoptedInitialSession = null;
        acceptedWriteConnection = null;
        composingEnabled = composing;
        initialUnboundEligible = unboundEligible;
        this.charBased = charBased;
        this.honeyboard = honeyboard;
        restartAfterSessionChange = served != null;
        invalidateOnWindowFocusLoss = composing;
    }

    /** Adopt the very first session onto a cold-start connection created while unbound. */
    private boolean adoptInitialSession(TerminalSession session) {
        if (connection == null || composingEnabled || hadBoundSession || !initialUnboundEligible ||
            mView.mClient == null || mView.mClient.shouldEnableImeComposing() || !mView.hasFocus() ||
            !mView.mClient.isTerminalViewSelected() ||
            charBased != mView.mClient.shouldEnforceCharBasedInput() ||
            honeyboard != isSamsungHoneyboardInputMethod()) return false;
        connection.getEditable().clear();
        adoptedInitialSession = session;
        return true;
    }

    void onSessionAttaching(TerminalSession previousSession, TerminalSession nextSession) {
        missedRebind = false;
        boolean adopted = previousSession == null && nextSession != null &&
            !hadBoundSession && adoptInitialSession(nextSession);
        if (!adopted) invalidate();
    }

    void markBoundSession() {
        hadBoundSession = true;
    }

    void onWindowFocusChanged(boolean hasWindowFocus) {
        if (!hasWindowFocus) {
            windowFocusLost = true;
            // Android can keep serving the same ordinary OFF editor across a window focus round trip.
            if (invalidateOnWindowFocusLoss) invalidate();
            else if (honeyboard && connection != null) connection.getEditable().clear();
        } else {
            windowFocusLost = false;
            // Non-IME windows can leave Android serving the invalidated connection on return.
            // Rebind the selected editor without asking the keyboard to become visible.
            if (mView.hasWindowFocus()) refreshComposingPreference();
        }
    }

    char[] getActivePreviewChars() {
        return composingEnabled && mView.hasFocus() ? previewChars : null;
    }

    int getPreviewCursor() {
        return previewCursor;
    }

    private boolean hasConfirmedReplacement() {
        return connection != null && acceptedWriteConnection == connection;
    }

    private boolean needsRestart(boolean enableComposing, boolean charBased, boolean honeyboard) {
        if (connection == null) return restartAfterSessionChange;
        if (composingEnabled != enableComposing) return true;
        return !enableComposing && (this.charBased != charBased || this.honeyboard != honeyboard);
    }

    /** Queue at most one restart per generation. @return whether a restart was queued. */
    private boolean queueRestart(long currentGeneration) {
        if (queuedRestartGeneration == currentGeneration) return false;
        queuedRestartGeneration = currentGeneration;
        return true;
    }

    private boolean canRequestRestart() {
        return mView.mTermSession != null && mView.mClient != null && mView.hasFocus() && mView.isAttachedToWindow() &&
            mView.mClient.isTerminalViewSelected() && (!windowFocusLost || mView.hasWindowFocus());
    }

    private boolean needsImeRestart(boolean invalidateCurrent) {
        if (invalidateCurrent) {
            return needsRestart(mView.mClient.shouldEnableImeComposing(),
                mView.mClient.shouldEnforceCharBasedInput(), isSamsungHoneyboardInputMethod());
        }
        return missedRebind && !hasConfirmedReplacement() && previewText == null;
    }

    void scheduleRestart(boolean invalidateCurrent) {
        if (!canRequestRestart() || !needsImeRestart(invalidateCurrent)) return;
        final long currentGeneration = generation;
        final TerminalSession session = mView.mTermSession;
        final BaseInputConnection expectedConnection = connection;
        if (!queueRestart(currentGeneration)) return;
        mView.post(() -> {
            // An obsolete runnable must not release a newer generation's queued restart.
            if (queuedRestartGeneration == currentGeneration) queuedRestartGeneration = -1;
            if (currentGeneration != generation || mView.mTermSession != session ||
                connection != expectedConnection || !canRequestRestart() ||
                !needsImeRestart(invalidateCurrent)) return;
            InputMethodManager imm = (InputMethodManager) mView.getContext().getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) {
                // Base closure can run synchronously inside restartInput, before the replacement callback.
                // Skip pre-invalidation for stale-write retries so a healthy newer editor stays intact.
                if (invalidateCurrent && connection != null) invalidate();
                imm.restartInput(mView);
            }
        });
    }

    void restartInvalidated() {
        scheduleRestart(true);
    }

    private void setComposingTextPreview(String text, int cursor) {
        if (text != previewText) {
            previewText = text;
            previewChars = text == null ? null : text.toCharArray();
        } else if (cursor == previewCursor) {
            return;
        }
        previewCursor = cursor;
        mView.invalidate();
    }

    private void updateComposingTextPreview(BaseInputConnection activeConnection) {
        if (!composingEnabled || activeConnection != connection) return;
        Editable editable = activeConnection.getEditable();
        int start = BaseInputConnection.getComposingSpanStart(editable);
        int end = BaseInputConnection.getComposingSpanEnd(editable);
        if (start < 0 || end <= start || end > editable.length()) {
            setComposingTextPreview(null, -1);
        } else {
            int selection = Selection.getSelectionStart(editable);
            String preview = previewText;
            int length = end - start;
            if (preview == null || preview.length() != length ||
                !TextUtils.regionMatches(editable, start, preview, 0, length))
                preview = TextUtils.substring(editable, start, end);
            setComposingTextPreview(preview,
                selection >= start && selection <= end ? selection - start : -1);
        }
    }

    void finalizeComposingIfActive() {
        BaseInputConnection activeConnection = connection;
        if (!composingEnabled || previewText == null || activeConnection == null || !mView.hasFocus()) return;
        long currentGeneration = generation;
        activeConnection.finishComposingText();
        mView.post(() -> {
            if (connection != activeConnection || currentGeneration != generation ||
                !composingEnabled || previewText != null || !mView.hasFocus() || !mView.isAttachedToWindow() ||
                !mView.mClient.isTerminalViewSelected()) return;
            InputMethodManager imm = (InputMethodManager) mView.getContext().getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.restartInput(mView);
        });
    }

    /** Apply a changed opt-in setting on return without stealing focus from a native editor. */
    void refreshComposingPreference() {
        if (!canRequestRestart()) return;
        // Keep an ordinary OFF editor current until a requested ON restart is actually admitted.
        if (composingEnabled && !mView.mClient.shouldEnableImeComposing()) invalidate();
        scheduleRestart(true);
    }

    /** Match the selected IME, not a device model: other keyboards retain their normal context. */
    private boolean isSamsungHoneyboardInputMethod() {
        try {
            String imeId = Settings.Secure.getString(mView.getContext().getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD);
            return imeId != null && (imeId.equals("com.samsung.android.honeyboard") ||
                imeId.startsWith("com.samsung.android.honeyboard/"));
        } catch (Exception ignored) {
            return false;
        }
    }

    InputConnection onCreateInputConnection(EditorInfo outAttrs) {
        invalidate();
        final boolean selected = mView.mClient.isTerminalViewSelected();
        final boolean focused = mView.hasFocus();
        final boolean enforceCharBased = mView.mClient.shouldEnforceCharBasedInput();
        final boolean composing = selected && focused && mView.mClient.shouldEnableImeComposing();
        // Ensure that inputType is only set if TerminalView is selected view with the keyboard and
        // an alternate view is not selected, like an EditText. This is necessary if an activity is
        // initially started with the alternate view or if activity is returned to from another app
        // and the alternate view was the one selected the last time.
        if (selected) {
            if (composing) {
                outAttrs.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_NORMAL |
                    InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
                outAttrs.initialSelStart = outAttrs.initialSelEnd = 0;
                outAttrs.setInitialSurroundingText("");
            } else if (enforceCharBased) {
                // Some keyboards seems do not reset the internal state on TYPE_NULL.
                // Affects mostly Samsung stock keyboards.
                // https://github.com/termux/termux-app/issues/686
                // However, this is not a valid value as per AOSP since `InputType.TYPE_CLASS_*` is
                // not set and it logs a warning:
                // W/InputAttributes: Unexpected input class: inputType=0x00080090 imeOptions=0x02000000
                // https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:packages/inputmethods/LatinIME/java/src/com/android/inputmethod/latin/InputAttributes.java;l=79
                outAttrs.inputType = InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
            } else {
                // Using InputType.NULL is the most correct input type and avoids issues with other hacks.
                //
                // Previous keyboard issues:
                // https://github.com/termux/termux-packages/issues/25
                // https://github.com/termux/termux-app/issues/87.
                // https://github.com/termux/termux-app/issues/126.
                // https://github.com/termux/termux-app/issues/137 (japanese chars and TYPE_NULL).
                outAttrs.inputType = InputType.TYPE_NULL;
            }
        } else {
            // Corresponds to android:inputType="text"
            outAttrs.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_NORMAL;
        }

        // Note that IME_ACTION_NONE cannot be used as that makes it impossible to input newlines using the on-screen
        // keyboard on Android TV (see https://github.com/termux/termux-app/issues/221).
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN;

        // Honeyboard may suppress RIGHT before emitting a DPAD event if an empty terminal
        // Editable looks like its right boundary. This virtual context is metadata only.
        // The opt-in composing editor exposes its actual Editable, never Honeyboard's sentinels.
        final boolean isHoneyboard = !composing && selected && focused && isSamsungHoneyboardInputMethod();
        if (isHoneyboard) {
            outAttrs.initialSelStart = outAttrs.initialSelEnd = 1;
            outAttrs.setInitialSurroundingText("xx");
        }
        final long connGeneration = ++generation;
        final TerminalSession boundSession = mView.mTermSession;
        BaseInputConnection servedConnection = new BaseInputConnection(mView, true) {
            private boolean mClosed;
            private boolean mClosing;
            private boolean mRequestedStaleRestart;
            private int mExtractedTextToken = -1;
            private boolean mExtractedTextMonitor;
            private boolean mEditorUpdatePending;

            private boolean isCurrentConnection() {
                return !mClosed && connection == this && connGeneration == generation &&
                    (boundSession == mView.mTermSession ||
                        (boundSession == null && mView.mTermSession != null && adoptedInitialSession == mView.mTermSession));
            }

            private boolean isActiveComposingConnection() {
                return isCurrentConnection() && mView.hasFocus() && mView.isAttachedToWindow() && mView.mClient.isTerminalViewSelected();
            }

            private boolean canWrite() {
                return composing ? isActiveComposingConnection() :
                    (isCurrentConnection() && (!isHoneyboard || !windowFocusLost || mView.hasWindowFocus()));
            }

            private boolean canWriteOrRecover(boolean confirmsWrite) {
                if (canWrite()) {
                    if (confirmsWrite && !mClosing) {
                        acceptedWriteConnection = this;
                        missedRebind = false;
                    }
                    return true;
                }
                if (confirmsWrite) recoverStaleConnection();
                return false;
            }

            private void recoverStaleConnection() {
                if (mClosed || mClosing || !canRequestRestart() || !mView.hasWindowFocus() ||
                    hasConfirmedReplacement()) return;
                // Record missed-rebind evidence on the active session so a dropped or coalesced
                // restart still allows an explicit tap retry until session change or real input.
                missedRebind = true;
                if (mRequestedStaleRestart) return;
                mRequestedStaleRestart = true;
                scheduleRestart(false);
            }

            @Override
            public boolean sendKeyEvent(KeyEvent event) {
                return canWriteOrRecover(event != null) && super.sendKeyEvent(event);
            }

            private boolean hasNonEmptyComposingSpan() {
                Editable editable = getEditable();
                int start = BaseInputConnection.getComposingSpanStart(editable);
                int end = BaseInputConnection.getComposingSpanEnd(editable);
                // An empty framework COMPOSING marker is not an active preedit.
                return start >= 0 && end > start && end <= editable.length();
            }

            private boolean finishComposingTextIfNoPreedit() {
                if (!composing || !isActiveComposingConnection() || hasNonEmptyComposingSpan() ||
                    getEditable().length() == 0) return false;
                finishComposingText();
                return true;
            }

            private boolean useHoneyboardVirtualEditor() {
                return isHoneyboard && isCurrentConnection() && mView.hasFocus() && mView.isAttachedToWindow() &&
                    (!windowFocusLost || mView.hasWindowFocus()) &&
                    mView.mClient.isTerminalViewSelected() && isSamsungHoneyboardInputMethod();
            }

            private ExtractedText honeyboardExtractedText() {
                ExtractedText result = new ExtractedText();
                result.text = "xx";
                result.startOffset = 0;
                result.partialStartOffset = result.partialEndOffset = -1;
                result.selectionStart = result.selectionEnd = 1;
                return result;
            }

            private ExtractedText composingExtractedText() {
                Editable editable = getEditable();
                ExtractedText result = new ExtractedText();
                result.text = editable.toString();
                result.startOffset = 0;
                result.partialStartOffset = result.partialEndOffset = -1;
                result.selectionStart = Selection.getSelectionStart(editable);
                result.selectionEnd = Selection.getSelectionEnd(editable);
                return result;
            }

            private void synchronizeComposingEditor() {
                if (!composing || !isActiveComposingConnection()) return;
                updateComposingTextPreview(this);
                queueEditorUpdate();
            }

            private void synchronizeHoneyboardVirtualEditor() {
                if (!mEditorUpdatePending && useHoneyboardVirtualEditor()) queueEditorUpdate();
            }

            // This connection owns its own pending update. Preview changes are synchronous,
            // but only the latest selection and monitored text need to cross into the IME.
            private void queueEditorUpdate() {
                if (mEditorUpdatePending) return;
                mEditorUpdatePending = true;
                mView.post(() -> {
                    mEditorUpdatePending = false;
                    if (composing ? !isActiveComposingConnection() : !useHoneyboardVirtualEditor()) return;
                    InputMethodManager imm = mView.getContext().getSystemService(InputMethodManager.class);
                    if (imm == null) return;
                    if (composing) {
                        Editable editable = getEditable();
                        imm.updateSelection(mView, Selection.getSelectionStart(editable),
                            Selection.getSelectionEnd(editable), BaseInputConnection.getComposingSpanStart(editable),
                            BaseInputConnection.getComposingSpanEnd(editable));
                    } else {
                        imm.updateSelection(mView, 1, 1, -1, -1);
                    }
                    if (mExtractedTextMonitor && mExtractedTextToken >= 0)
                        imm.updateExtractedText(mView, mExtractedTextToken,
                            composing ? composingExtractedText() : honeyboardExtractedText());
                });
            }

            @Override
            public CharSequence getTextBeforeCursor(int length, int flags) {
                if (useHoneyboardVirtualEditor()) return length > 0 ? "x" : "";
                return isHoneyboard ? "" : super.getTextBeforeCursor(length, flags);
            }

            @Override
            public CharSequence getTextAfterCursor(int length, int flags) {
                if (useHoneyboardVirtualEditor()) return length > 0 ? "x" : "";
                return isHoneyboard ? "" : super.getTextAfterCursor(length, flags);
            }

            @Override
            public CharSequence getSelectedText(int flags) {
                return isHoneyboard ? null : super.getSelectedText(flags);
            }

            @Override
            public ExtractedText getExtractedText(ExtractedTextRequest request, int flags) {
                if (composing && !isActiveComposingConnection()) return null;
                if (!composing && !useHoneyboardVirtualEditor())
                    return isHoneyboard ? null : super.getExtractedText(request, flags);
                if (request != null) {
                    mExtractedTextToken = request.token;
                    mExtractedTextMonitor = (flags & InputConnection.GET_EXTRACTED_TEXT_MONITOR) != 0;
                }
                return composing ? composingExtractedText() : honeyboardExtractedText();
            }

            @Override
            public boolean setSelection(int start, int end) {
                if (!canWrite()) return false;
                if (!composing) return useHoneyboardVirtualEditor() || super.setSelection(start, end);
                boolean result = super.setSelection(start, end);
                synchronizeComposingEditor();
                Editable editable = getEditable();
                int composingStart = BaseInputConnection.getComposingSpanStart(editable);
                int composingEnd = BaseInputConnection.getComposingSpanEnd(editable);
                if (result && composingStart >= 0 && composingEnd >= composingStart &&
                    (start < composingStart || start > composingEnd || end < composingStart || end > composingEnd))
                    finalizeComposingIfActive();
                return result;
            }

            @Override
            public boolean setComposingText(CharSequence text, int newCursorPosition) {
                if (!canWriteOrRecover(text != null && text.length() > 0)) return false;
                boolean result = super.setComposingText(text, newCursorPosition);
                if (!finishComposingTextIfNoPreedit()) synchronizeComposingEditor();
                synchronizeHoneyboardVirtualEditor();
                return result;
            }

            @Override
            public boolean setComposingRegion(int start, int end) {
                if (!canWrite()) return false;
                boolean result = super.setComposingRegion(start, end);
                if (!finishComposingTextIfNoPreedit()) synchronizeComposingEditor();
                synchronizeHoneyboardVirtualEditor();
                return result;
            }

            @Override
            public void closeConnection() {
                if (mClosed) return;
                mExtractedTextMonitor = false;
                // Base closure calls finishComposingText. Only a current OFF editor may flush.
                if (composing || !isCurrentConnection() || (isHoneyboard && windowFocusLost && !mView.hasWindowFocus()))
                    getEditable().clear();
                mClosing = true;
                try {
                    super.closeConnection();
                } finally {
                    mClosed = true;
                }
                if (connection == this) invalidate();
            }

            @Override
            public boolean finishComposingText() {
                if (TerminalView.TERMINAL_VIEW_KEY_LOGGING_ENABLED)
                    mView.mClient.logInfo(TerminalView.LOG_TAG, "IME: finishComposingText()");
                if (!canWriteOrRecover(!mClosing && getEditable().length() > 0)) return false;
                super.finishComposingText();
                if (composing) setComposingTextPreview(null, -1);

                sendTextToTerminal(getEditable());
                getEditable().clear();
                synchronizeComposingEditor();
                synchronizeHoneyboardVirtualEditor();
                return true;
            }

            @Override
            public boolean commitText(CharSequence text, int newCursorPosition) {
                if (TerminalView.TERMINAL_VIEW_KEY_LOGGING_ENABLED) {
                    mView.mClient.logInfo(TerminalView.LOG_TAG, "IME: commitText(\"" + text + "\", " + newCursorPosition + ")");
                }
                if (text == null || !canWriteOrRecover(text.length() > 0)) return false;

                Editable content = getEditable();
                if (mView.mEmulator == null) {
                    removeComposingSpans(content);
                    content.clear();
                    synchronizeComposingEditor();
                    synchronizeHoneyboardVirtualEditor();
                    return true;
                }

                super.commitText(text, newCursorPosition);
                if (composing) setComposingTextPreview(null, -1);
                // IMEs can commit a multiline paste at once; a lone newline is still Enter.
                if (mView.mEmulator.isBracketedPasteModeEnabled() && text.length() > 1 &&
                    (TextUtils.indexOf(text, '\n') >= 0 || TextUtils.indexOf(text, '\r') >= 0)) {
                    mView.stopTextSelectionMode();
                    mView.mEmulator.paste(content.toString());
                } else {
                    sendTextToTerminal(content);
                }
                content.clear();
                synchronizeComposingEditor();
                synchronizeHoneyboardVirtualEditor();
                return true;
            }

            @Override
            public boolean deleteSurroundingText(int leftLength, int rightLength) {
                if (TerminalView.TERMINAL_VIEW_KEY_LOGGING_ENABLED) {
                    mView.mClient.logInfo(TerminalView.LOG_TAG, "IME: deleteSurroundingText(" + leftLength + ", " + rightLength + ")");
                }
                if (!canWriteOrRecover(leftLength > 0 || rightLength > 0)) return false;
                if (composing && hasNonEmptyComposingSpan()) {
                    boolean result = super.deleteSurroundingText(leftLength, rightLength);
                    synchronizeComposingEditor();
                    return result;
                }
                // The stock Samsung keyboard with 'Auto check spelling' enabled sends leftLength > 1.
                KeyEvent deleteKey = new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL);
                for (int i = 0; i < leftLength; i++) sendKeyEvent(deleteKey);
                boolean result = super.deleteSurroundingText(leftLength, rightLength);
                synchronizeHoneyboardVirtualEditor();
                return result;
            }

            @Override
            public boolean deleteSurroundingTextInCodePoints(int beforeLength, int afterLength) {
                boolean validRange = beforeLength >= 0 && afterLength >= 0;
                if (!canWriteOrRecover(validRange && (beforeLength > 0 || afterLength > 0)) || !validRange) return false;
                if (composing && !hasNonEmptyComposingSpan())
                    return deleteSurroundingText(beforeLength, afterLength);
                boolean result = super.deleteSurroundingTextInCodePoints(beforeLength, afterLength);
                synchronizeComposingEditor();
                synchronizeHoneyboardVirtualEditor();
                return result;
            }

            void sendTextToTerminal(CharSequence text) {
                if (mView.mEmulator == null) return;
                mView.stopTextSelectionMode();
                final int textLengthInChars = text.length();
                for (int i = 0; i < textLengthInChars; i++) {
                    int codePoint = Character.codePointAt(text, i);
                    if (Character.isSupplementaryCodePoint(codePoint)) i++;
                    else if (Character.isSurrogate((char) codePoint))
                        codePoint = TerminalEmulator.UNICODE_REPLACEMENT_CHAR;

                    // Check onKeyDown() for details.
                    boolean shiftDown = mView.mClient.readShiftKey();
                    if (shiftDown) codePoint = Character.toUpperCase(codePoint);

                    boolean ctrlHeld = false;
                    if (codePoint <= 31 && codePoint != 27) {
                        if (codePoint == '\n') {
                            // The AOSP keyboard and descendants seems to send \n as text when the enter key is pressed,
                            // instead of a key event like most other keyboard apps. A terminal expects \r for the enter
                            // key (although when icrnl is enabled this doesn't make a difference - run 'stty -icrnl' to
                            // check the behaviour).
                            codePoint = '\r';
                        }

                        // E.g. penti keyboard for ctrl input.
                        ctrlHeld = true;
                        switch (codePoint) {
                            case 31:
                                codePoint = '_';
                                break;
                            case 30:
                                codePoint = '^';
                                break;
                            case 29:
                                codePoint = ']';
                                break;
                            case 28:
                                codePoint = '\\';
                                break;
                            case 0:
                                codePoint = ' ';
                                break;
                            default:
                                codePoint += 96;
                                break;
                        }
                    }

                    // ctrlHeld above reverses a literal C0 byte through the legacy Ctrl mapping;
                    // it is not evidence that the IME supplied a physical Ctrl+letter identity.
                    mView.mKittyKeys.inputCodePoint(TerminalView.KEY_EVENT_SOURCE_SOFT_KEYBOARD, codePoint,
                        ctrlHeld || mView.mClient.readControlKey(), mView.mClient.readAltKey(), null,
                        shiftDown ? KeyHandler.KEYMOD_SHIFT : 0, null, ctrlHeld);
                }
            }

        };
        adopt(servedConnection, composing, boundSession == null && !composing && selected && focused,
            enforceCharBased, isHoneyboard);
        return servedConnection;
    }
}
