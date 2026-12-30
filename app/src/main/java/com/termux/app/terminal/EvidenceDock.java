package com.termux.app.terminal;

import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.text.InputFilter;
import android.text.Editable;
import android.text.TextWatcher;
import android.text.TextUtils;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.TextView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;

import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.app.TermuxApplication;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.net.uri.UriUtils;
import com.termux.shared.termux.shell.command.runner.terminal.TermuxSession;
import com.termux.terminal.TerminalSession;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/** Native composition and evidence staging. Only explicit Insert/Send writes to a PTY. */
public final class EvidenceDock {
    private final ActivityResultLauncher<String[]> pickDocuments;
    private final TermuxActivity activity;
    private final EditText editor;
    private final TextView targetView;
    private final LinearLayout attachments;
    private final View addFilesButton;
    private final View insertButton;
    private final View sendButton;
    private final View moreButton;
    private final EvidenceStore store;
    private final Runnable storeChanged = this::refreshFromStore;
    private final Runnable checkpoint = this::saveDraft;
    private boolean checkpointScheduled;
    private boolean editorDirty;
    private String attachmentHandle;
    private TerminalSession session;

    /** The file picker in flight, or {@code null} when none was started. */
    private static final class PickerRequest {
        final String handle;
        final String label;

        PickerRequest(String handle, String label) {
            this.handle = handle;
            this.label = label;
        }
    }
    private PickerRequest mPicker;

    /** True while {@link #bindText(String)} stores editor text that must not be written back as a draft. */
    private boolean bindingStoredText;
    /** Whether this activity instance already consumed the share intent that created it. */
    private boolean creationIntentHandled;
    /** A share waiting for the user to choose its target; survives activity recreation. */
    private Intent pendingShare;
    private AlertDialog activeDialog;
    private boolean choosingShare;

    public EvidenceDock(TermuxActivity activity) {
        this.activity = activity;
        pickDocuments = activity.registerForActivityResult(new ActivityResultContracts.OpenMultipleDocuments(),
            this::onDocumentsPicked);
        editor = activity.findViewById(R.id.terminal_toolbar_stacked_text_input);
        targetView = activity.findViewById(R.id.evidence_target);
        attachments = activity.findViewById(R.id.evidence_attachments);
        store = ((TermuxApplication) activity.getApplication()).getEvidenceStore();
        editor.setFilters(new InputFilter[]{(source, start, end, dest, dstart, dend) -> {
            if (dest.length() - (dend - dstart) + end - start <= EvidenceDraft.MAX_TEXT) return null;
            message(R.string.evidence_limits);
            return dest.subSequence(dstart, dend);
        }});
        editor.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence text, int start, int count, int after) {}
            public void onTextChanged(CharSequence text, int start, int before, int count) {
                if (bindingStoredText || session == null) return;
                if (store.isImporting()) {
                    draft(session.mHandle).text = text.toString();
                    editorDirty = false;
                } else {
                    editorDirty = true;
                }
                // Coalesce bursts without postponing persistence for the duration of a long edit.
                if (!checkpointScheduled) checkpointScheduled = editor.postDelayed(checkpoint, 300);
            }
            public void afterTextChanged(Editable text) {}
        });
        editor.setOnFocusChangeListener((view, focused) -> {
            if (activity.getTermuxTerminalExtraKeys() != null)
                activity.getTermuxTerminalExtraKeys().onComposeFocusChanged();
        });
        addFilesButton = activity.findViewById(R.id.evidence_add_files);
        insertButton = activity.findViewById(R.id.evidence_insert);
        sendButton = activity.findViewById(R.id.evidence_send);
        moreButton = activity.findViewById(R.id.evidence_more);
        addFilesButton.setOnClickListener(v -> pickFiles());
        insertButton.setOnClickListener(v -> insert(false));
        sendButton.setOnClickListener(v -> insert(true));
        moreButton.setOnClickListener(this::showMore);
        attachments.setContentDescription(activity.getString(R.string.evidence_file_note));
        refreshTarget();
    }

    private EvidenceDraft draft(String handle) { return store.get(handle); }

    public EditText focusedEditor() { return editor.hasFocus() ? editor : null; }

    public void onStart() {
        store.listen(storeChanged);
        refreshFromStore();
        if (pendingShare != null) handleSharedIntent(null);
    }
    public void onStop() { saveDraft(); dispose(); }
    public void dispose() {
        if (checkpointScheduled || editorDirty) saveDraft();
        store.unlisten(storeChanged);
        dismissDialog();
    }

    private void showDialog(AlertDialog.Builder builder) {
        dismissDialog();
        activeDialog = builder.create();
        activeDialog.setOnDismissListener(dialog -> {
            if (dialog == activeDialog) {
                activeDialog = null;
                choosingShare = false;
            }
        });
        activeDialog.show();
    }

    private void dismissDialog() {
        AlertDialog dialog = activeDialog;
        activeDialog = null;
        choosingShare = false;
        if (dialog != null) dialog.dismiss();
    }

    private void syncDraftFromEditor() {
        if (!editorDirty || session == null) return;
        draft(session.mHandle).text = editor.getText().toString();
        editorDirty = false;
    }

    private void bindText(String text) {
        bindingStoredText = true;
        try {
            editor.setText(text);
            editorDirty = false;
        } finally { bindingStoredText = false; }
    }

    private void refreshFromStore() {
        syncDraftFromEditor();
        if (session != null && !TextUtils.equals(editor.getText(), draft(session.mHandle).text))
            bindText(draft(session.mHandle).text);
        refreshTarget();
        refreshAttachments();
        String notice = store.takeNotice();
        if (notice != null) activity.showToast(notice, true);
    }

    public void setSession(TerminalSession target) {
        if (session == target) { refreshTarget(); return; }
        if (editor.hasFocus() && activity.getTerminalView() != null) activity.getTerminalView().requestFocus();
        editor.clearComposingText();
        saveDraft();
        session = target;
        bindText(session == null ? "" : draft(session.mHandle).text);
        refreshTarget();
        refreshAttachments();
    }

    private String label(TerminalSession target) {
        String name = target.mSessionName;
        if (TextUtils.isEmpty(name)) name = target.getTitle();
        int index = activity.getTermuxService() == null ? -1 : activity.getTermuxService().getIndexOfSession(target);
        return (index >= 0 ? "[" + (index + 1) + "] " : "") + (TextUtils.isEmpty(name) ? activity.getString(R.string.split_session) : name);
    }

    public void refreshTarget() {
        targetView.setText(store.isImporting() ? activity.getString(R.string.evidence_importing) : session == null
            ? activity.getString(R.string.evidence_no_session) : activity.getString(R.string.evidence_target, label(session)));
        boolean ready = session != null && session.isRunning() && !store.isImporting();
        editor.setEnabled(session != null);
        insertButton.setEnabled(ready);
        sendButton.setEnabled(ready);
        addFilesButton.setEnabled(ready);
        moreButton.setEnabled(!store.isImporting());
        // The service refreshes targets when a session is added, even if it isn't focused.
        if (pendingShare != null && activity.isVisible() && !store.isImporting()) handleSharedIntent(null);
    }

    public void saveDraft() {
        if (checkpointScheduled) {
            editor.removeCallbacks(checkpoint);
            checkpointScheduled = false;
        }
        if (session == null) return;
        syncDraftFromEditor();
        EvidenceDraft draft = draft(session.mHandle);
        draft.label = label(session);
        store.save(session.mHandle);
    }

    public void stageSelection(String text) {
        if (text == null || text.isEmpty() || session == null) return;
        syncDraftFromEditor();
        String combined = draft(session.mHandle).withTextAppended(text);
        if (combined.length() > EvidenceDraft.MAX_TEXT) { message(R.string.evidence_limits); return; }
        editor.setText(combined);
        saveDraft();
        activity.showEvidenceDock();
    }

    private void insert(boolean send) {
        if (session == null || !session.isRunning() || session.getEmulator() == null) { message(R.string.evidence_no_session); return; }
        TerminalSession target = session;
        if (!send) {
            deliver(target, false);
        } else if (deliveryPayload(target) != null) {
            showDialog(new AlertDialog.Builder(activity).setMessage(activity.getString(R.string.evidence_send_confirm, label(target)))
                .setPositiveButton(R.string.evidence_send, (dialog, which) -> {
                    if (dialog == activeDialog) deliver(target, true);
                }).setNegativeButton(android.R.string.cancel, null));
        }
    }

    private String deliveryPayload(TerminalSession target) {
        saveDraft();
        if (store.isImporting()) { message(R.string.evidence_import_busy); return null; }
        String payload = draft(target.mHandle).payload();
        if (payload.isEmpty()) { message(R.string.evidence_empty); return null; }
        if (EvidenceDraft.needsBracketedPaste(payload) && !target.getEmulator().isBracketedPasteModeEnabled()) {
            message(R.string.evidence_no_bracketed_paste);
            return null;
        }
        return payload;
    }

    private void deliver(TerminalSession target, boolean send) {
        if (session != target || activity.getCurrentSession() != target || !target.isRunning() || target.getEmulator() == null) {
            message(R.string.evidence_changed_target);
            return;
        }
        String payload = deliveryPayload(target);
        if (payload == null) return;
        if (!target.getEmulator().tryPaste(payload, send ? "\r" : null)) {
            message(R.string.evidence_delivery_failed);
            return;
        }
        syncDraftFromEditor();
        if (session == target && draft(target.mHandle).payload().equals(payload)) {
            editor.setText("");
            draft(target.mHandle).files.clear();
            saveDraft();
            refreshAttachments();
        }
        activity.getTerminalView().requestFocus();
        message(R.string.evidence_delivered);
    }

    private void pickFiles() {
        if (session == null || store.isImporting()) return;
        saveDraft();
        mPicker = new PickerRequest(session.mHandle, label(session));
        try {
            pickDocuments.launch(new String[]{"*/*"});
        } catch (ActivityNotFoundException e) {
            mPicker = null;
            message(R.string.evidence_import_failed);
        }
    }

    private void onDocumentsPicked(List<Uri> files) {
        PickerRequest request = mPicker;
        mPicker = null;
        if (request == null || files == null || files.isEmpty()) return;
        importEvidence(request.handle, request.label, "", new ArrayList<>(files));
    }

    private void importEvidence(String handle, String label, String text, ArrayList<Uri> files) {
        try {
            store.importEvidence(handle, label, text, files);
        } catch (RuntimeException e) {
            message(R.string.evidence_import_failed);
        }
    }

    public void handleNewSharedIntent(Intent intent) {
        if (intent == null || !(Intent.ACTION_SEND.equals(intent.getAction()) || Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction()))) return;
        if (pendingShare != null) { message(R.string.evidence_import_busy); return; }
        creationIntentHandled = false;
        handleSharedIntent(intent);
    }

    private void finishSharedIntent() { pendingShare = null; creationIntentHandled = true; }

    public void handleSharedIntent(Intent intent) {
        boolean retry = pendingShare != null;
        if (retry) intent = pendingShare;
        else if (creationIntentHandled) return;
        if (intent == null || !(Intent.ACTION_SEND.equals(intent.getAction()) || Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction()))) return;
        if (choosingShare) return;
        if (store.isImporting()) { message(R.string.evidence_import_busy); return; }
        final String text;
        final ArrayList<Uri> files;
        try {
            CharSequence shared = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
            text = shared == null ? "" : shared.toString();
            files = uris(intent);
        } catch (RuntimeException e) { finishSharedIntent(); message(R.string.evidence_import_failed); return; }
        if (text.length() > EvidenceDraft.MAX_TEXT || files.size() > EvidenceDraft.MAX_FILES) { finishSharedIntent(); message(R.string.evidence_limits); return; }
        if (text.isEmpty() && files.isEmpty()) { finishSharedIntent(); message(R.string.evidence_empty); return; }
        pendingShare = new Intent(Intent.ACTION_SEND_MULTIPLE).putExtra(Intent.EXTRA_TEXT, text)
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, files);
        if (activity.getTermuxService() == null) return;
        List<String> targets = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        for (TermuxSession candidate : activity.getTermuxService().getTermuxSessions()) {
            if (!candidate.getTerminalSession().isRunning()) continue;
            targets.add(candidate.getTerminalSession().mHandle);
            labels.add(label(candidate.getTerminalSession()));
        }
        if (targets.isEmpty()) {
            if (!retry) message(R.string.evidence_no_session);
            return;
        }
        showDialog(new AlertDialog.Builder(activity).setTitle(R.string.evidence_choose_target).setItems(labels.toArray(new String[0]), (dialog, which) -> {
            if (dialog != activeDialog) return;
            TerminalSession target = activity.getTermuxService() == null ? null
                : activity.getTermuxService().getTerminalSessionForHandle(targets.get(which));
            if (target == null || !target.isRunning()) {
                message(R.string.evidence_no_session);
                dismissDialog();
                handleSharedIntent(null);
                return;
            }
            finishSharedIntent();
            activity.getTermuxTerminalSessionClient().setCurrentSession(target);
            activity.showEvidenceDock();
            saveDraft();
            importEvidence(target.mHandle, label(target), text, files);
        }).setNegativeButton(android.R.string.cancel, (dialog, which) -> {
            if (dialog == activeDialog) finishSharedIntent();
        }).setOnCancelListener(dialog -> {
            if (dialog == activeDialog) finishSharedIntent();
        }));
        choosingShare = true;
    }

    public static ArrayList<Uri> uris(Intent intent) {
        ArrayList<Uri> uris = new ArrayList<>();
        if (Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction())) {
            ArrayList<Uri> streams = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri.class);
            if (streams != null) uris.addAll(streams);
        } else {
            Uri stream = intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class);
            if (stream != null) uris.add(stream);
        }
        if (intent.getClipData() != null) {
            for (int i = 0; i < intent.getClipData().getItemCount(); i++) {
                Uri uri = intent.getClipData().getItemAt(i).getUri();
                if (uri != null && !uris.contains(uri)) uris.add(uri);
            }
        }
        if (intent.getData() != null && !uris.contains(intent.getData())) uris.add(intent.getData());
        return uris;
    }

    private void refreshAttachments() {
        if (session == null) {
            if (attachments.getChildCount() > 0) attachments.removeAllViews();
            attachmentHandle = null;
            return;
        }
        final String handle = session.mHandle;
        final List<String> paths = draft(handle).files;
        if (!handle.equals(attachmentHandle)) {
            if (attachments.getChildCount() > 0) attachments.removeAllViews();
            attachmentHandle = handle;
        }
        if (paths.isEmpty()) {
            if (attachments.getChildCount() > 0) attachments.removeAllViews();
            return;
        }
        if (paths.size() == attachments.getChildCount()) {
            boolean same = true;
            for (int i = 0; i < paths.size(); i++) {
                if (!paths.get(i).equals(attachments.getChildAt(i).getTag())) {
                    same = false;
                    break;
                }
            }
            if (same) return;
        }
        for (int i = 0; i < paths.size(); i++) {
            String path = paths.get(i);
            if (i < attachments.getChildCount() && path.equals(attachments.getChildAt(i).getTag())) continue;
            int match = -1;
            for (int j = i + 1; j < attachments.getChildCount(); j++) {
                if (path.equals(attachments.getChildAt(j).getTag())) {
                    match = j;
                    break;
                }
            }
            if (match >= 0) {
                View existing = attachments.getChildAt(match);
                attachments.removeViewAt(match);
                attachments.addView(existing, i);
            } else {
                attachments.addView(createAttachmentButton(handle, path), i);
            }
        }
        while (attachments.getChildCount() > paths.size()) {
            attachments.removeViewAt(attachments.getChildCount() - 1);
        }
    }

    private Button createAttachmentButton(String handle, String path) {
        Button button = new Button(activity);
        button.setTag(path);
        button.setText(new File(path).getName());
        button.setAllCaps(false);
        button.setContentDescription(path + "; " + activity.getString(R.string.evidence_remove));
        button.setOnClickListener(v -> showDialog(new AlertDialog.Builder(activity).setMessage(path).setPositiveButton(R.string.evidence_remove, (dialog, which) -> {
            if (dialog != activeDialog || store.isImporting()) return;
            if (session != null && session.mHandle.equals(handle)) syncDraftFromEditor();
            draft(handle).files.remove(path);
            store.save(handle);
            refreshAttachments();
        }).setNeutralButton(R.string.evidence_open, (dialog, which) -> {
            if (dialog != activeDialog) return;
            Uri uri = UriUtils.getContentUri(TermuxConstants.TERMUX_FILE_SHARE_URI_AUTHORITY, path);
            String mime = activity.getContentResolver().getType(uri);
            Intent open = new Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime == null ? "application/octet-stream" : mime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            try { activity.startActivity(open); }
            catch (ActivityNotFoundException | SecurityException e) { message(R.string.evidence_import_failed); }
        }).setNegativeButton(android.R.string.cancel, null)));
        return button;
    }

    private void showMore(View anchor) {
        if (store.isImporting()) return;
        final TerminalSession target = session;
        PopupMenu menu = new PopupMenu(activity, anchor);
        menu.getMenu().add(0, 1, 0, R.string.evidence_clear);
        menu.getMenu().add(0, 2, 0, R.string.evidence_saved);
        menu.getMenu().add(0, 3, 0, R.string.evidence_file_note);
        menu.setOnMenuItemClickListener(item -> {
            if (item.getItemId() == 1 && session != null) showDialog(new AlertDialog.Builder(activity).setMessage(R.string.evidence_clear_confirm)
                .setPositiveButton(R.string.evidence_clear, (dialog, which) -> {
                    if (dialog != activeDialog || session != target || store.isImporting()) return;
                    editor.setText("");
                    draft(session.mHandle).files.clear();
                    saveDraft();
                    refreshAttachments();
                }).setNegativeButton(android.R.string.cancel, null));
            else if (item.getItemId() == 2) recoverDraft();
            else if (item.getItemId() == 3) showDialog(new AlertDialog.Builder(activity)
                .setMessage(R.string.evidence_file_note).setPositiveButton(android.R.string.ok, null));
            return true;
        });
        menu.show();
    }

    private void recoverDraft() {
        if (session == null) { message(R.string.evidence_no_session); return; }
        saveDraft();
        final TerminalSession target = session;
        ArrayList<String> handles = new ArrayList<>();
        ArrayList<String> labels = new ArrayList<>();
        for (String handle : store.savedHandles()) {
            if (handle.equals(session.mHandle)) continue;
            EvidenceDraft candidate = draft(handle);
            if (candidate.isEmpty()) continue;
            handles.add(handle);
            labels.add(candidate.label + " · " + candidate.text.length() + " chars · " + candidate.files.size() + " files");
        }
        if (handles.isEmpty()) { message(R.string.evidence_no_saved); return; }
        showDialog(new AlertDialog.Builder(activity).setTitle(R.string.evidence_saved).setItems(labels.toArray(new String[0]), (dialog, which) -> {
            if (dialog != activeDialog) return;
            String handle = handles.get(which);
            showDialog(new AlertDialog.Builder(activity).setMessage(R.string.evidence_recover_confirm)
                .setPositiveButton(android.R.string.ok, (confirm, index) -> {
                    if (confirm != activeDialog) return;
                    if (session != target || store.isImporting()) { message(R.string.evidence_changed_target); return; }
                    EvidenceDraft recovered = draft(handle);
                    editor.setText(recovered.text);
                    EvidenceDraft current = draft(session.mHandle);
                    current.files.clear();
                    current.files.addAll(recovered.files);
                    saveDraft();
                    refreshAttachments();
                }).setNeutralButton(R.string.evidence_delete_saved, (confirm, index) -> {
                    if (confirm != activeDialog) return;
                    showDialog(new AlertDialog.Builder(activity).setMessage(activity.getString(R.string.evidence_delete_saved_confirm, draft(handle).label))
                        .setPositiveButton(R.string.evidence_delete_saved, (deletion, button) -> {
                            if (deletion != activeDialog) return;
                            if (store.isImporting()) { message(R.string.evidence_import_busy); return; }
                            draft(handle).text = "";
                            draft(handle).files.clear();
                            store.save(handle);
                        }).setNegativeButton(android.R.string.cancel, null));
                }).setNegativeButton(android.R.string.cancel, null));
        }));
    }

    public void saveState(Bundle state) {
        saveDraft();
        state.putBoolean("evidence_share_handled", creationIntentHandled);
        state.putParcelable("evidence_pending_share", pendingShare);
        state.putString("evidence_picker_target", mPicker == null ? null : mPicker.handle);
        state.putString("evidence_picker_label", mPicker == null ? null : mPicker.label);
        state.putBoolean("evidence_visible", activity.isEvidenceDockVisible());
    }

    public void restoreState(Bundle state) {
        creationIntentHandled = state.getBoolean("evidence_share_handled");
        pendingShare = state.getParcelable("evidence_pending_share", Intent.class);
        String pickerHandle = state.getString("evidence_picker_target");
        String pickerLabel = state.getString("evidence_picker_label");
        mPicker = pickerHandle == null ? null : new PickerRequest(pickerHandle, pickerLabel);
        if (state.getBoolean("evidence_visible")) activity.showEvidenceDock();
    }

    private void message(int resource) { activity.showToast(activity.getString(resource), true); }
}
