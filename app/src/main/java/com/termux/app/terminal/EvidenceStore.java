package com.termux.app.terminal;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import com.termux.R;
import com.termux.shared.termux.TermuxConstants;

import org.json.JSONException;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executor;

/** App-owned drafts and import work survive activity replacement; private preferences survive process death. */
public final class EvidenceStore {
    private final Context context;
    private final SharedPreferences saved;
    private final File directory;
    private final Executor imports;
    private final Map<String, EvidenceDraft> drafts = new LinkedHashMap<>();
    /**
     * The import's in-memory state. A process death during {@link #ImportState#RUNNING} leaves the
     * {@code import_pending} preference behind, which the constructor turns into one notice; the
     * files it had already copied are never added to a draft.
     */
    private enum ImportState { IDLE, RUNNING }
    private ImportState importState = ImportState.IDLE;

    private Runnable listener;
    private String notice;

    public EvidenceStore(Context context) {
        this(context, new File(TermuxConstants.TERMUX_HOME_DIR_PATH, ".local/share/termux/evidence"));
    }

    EvidenceStore(Context context, File directory) {
        this(context, directory, task -> new Thread(task, "TermuxEvidenceImport").start());
    }

    EvidenceStore(Context context, File directory, Executor imports) {
        this.imports = imports;
        this.context = context.getApplicationContext();
        this.directory = directory;
        saved = context.getSharedPreferences("evidence-drafts", Context.MODE_PRIVATE);
        if (saved.contains("import_pending")) {
            notice = context.getString(R.string.evidence_import_interrupted);
            saved.edit().remove("import_pending").apply();
        }
    }

    /**
     * Borrows the store's live mutable draft for {@code handle}, loading it on first access.
     * Access and edits belong on the main thread, as do import-result publication and listeners.
     * Repeated calls share the same object for this store's lifetime, including activity replacement.
     * Edits require {@link #save(String)} to persist. A caller needing independent work must copy
     * the fields and file list; a borrowed draft is not a saved snapshot or a transfer of file ownership.
     */
    public EvidenceDraft get(String handle) {
        EvidenceDraft draft = drafts.get(handle);
        if (draft == null) {
            String json = saved.getString("draft:" + handle, null);
            try { draft = json == null ? new EvidenceDraft() : EvidenceDraft.fromJson(json); }
            catch (JSONException e) {
                notice = context.getString(R.string.evidence_save_failed);
                draft = new EvidenceDraft();
            }
            drafts.put(handle, draft);
        }
        return draft;
    }

    public boolean save(String handle) { return save(handle, false); }

    private boolean save(String handle, boolean finishImport) {
        EvidenceDraft draft = get(handle);
        try {
            SharedPreferences.Editor edit = saved.edit();
            if (finishImport) edit.remove("import_pending");
            if (draft.isEmpty()) edit.remove("draft:" + handle);
            else edit.putString("draft:" + handle, draft.toJson());
            if (edit.commit()) return true;
        } catch (JSONException ignored) { }
        notice = context.getString(R.string.evidence_save_failed);
        return false;
    }

    public ArrayList<String> savedHandles() {
        ArrayList<String> result = new ArrayList<>();
        for (String key : saved.getAll().keySet()) if (key.startsWith("draft:")) result.add(key.substring(6));
        return result;
    }

    public boolean isImporting() { return importState == ImportState.RUNNING; }
    public void listen(Runnable callback) { listener = callback; }
    public void unlisten(Runnable callback) { if (listener == callback) listener = null; }
    public String takeNotice() { String value = notice; notice = null; return value; }

    public void importEvidence(String handle, String label, String text, ArrayList<Uri> files) {
        if (isImporting()) { notifyResult(R.string.evidence_import_busy); return; }
        if (text.isEmpty() && files.isEmpty()) { notifyResult(R.string.evidence_empty); return; }
        EvidenceDraft target = get(handle);
        String combined = target.text.isEmpty() ? text : text.isEmpty() ? target.text : target.text + "\n\n" + text;
        if (combined.length() > EvidenceDraft.MAX_TEXT || target.files.size() + files.size() > EvidenceDraft.MAX_FILES) {
            notifyResult(R.string.evidence_limits);
            return;
        }
        for (Uri uri : files) {
            if (uri == null || !"content".equals(uri.getScheme())) { notifyResult(R.string.evidence_import_failed); return; }
        }
        if (!saved.edit().putBoolean("import_pending", true).commit()) { notifyResult(R.string.evidence_save_failed); return; }
        importState = ImportState.RUNNING;
        if (listener != null) listener.run();
        Runnable copy = () -> {
            ArrayList<File> imported = new ArrayList<>();
            boolean success = false;
            try {
                for (Uri uri : files) imported.add(EvidenceFiles.importFile(context.getContentResolver(), uri, directory));
                success = true;
            } catch (Exception ignored) {
                for (File file : imported) file.delete();
            }
            final boolean complete = success;
            new Handler(Looper.getMainLooper()).post(() -> {
                importState = ImportState.IDLE;
                if (complete) {
                    target.text = combined;
                    target.label = label;
                    for (File file : imported) target.files.add(file.getAbsolutePath());
                    if (save(handle, true)) notice = context.getString(R.string.evidence_imported, label);
                } else {
                    saved.edit().remove("import_pending").commit();
                    notice = context.getString(R.string.evidence_import_failed);
                }
                if (listener != null) listener.run();
            });
        };
        try {
            imports.execute(copy);
        } catch (RuntimeException e) {
            importState = ImportState.IDLE;
            saved.edit().remove("import_pending").commit();
            if (listener != null) listener.run();
            throw e;
        }
    }

    private void notifyResult(int message) {
        notice = context.getString(message);
        if (listener != null) listener.run();
    }
}
