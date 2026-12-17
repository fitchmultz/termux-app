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
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/** App-owned drafts and import work survive activity replacement; private preferences survive process death. */
public final class EvidenceStore {
    private final Context context;
    private final SharedPreferences saved;
    private final File directory;
    private final Executor imports;
    private static final Executor DRAFT_WRITER = Executors.newSingleThreadExecutor();
    private final Executor writer;
    private final Handler main = new Handler(Looper.getMainLooper());
    private CompletableFuture<Void> lastWrite = CompletableFuture.completedFuture(null);
    // Main-thread snapshots include queued writes, so replacement views see edits immediately.
    private final Map<String, EvidenceDraft> snapshots = new LinkedHashMap<>();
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
        this(context, directory, task -> new Thread(task, "TermuxEvidenceImport").start(),
            DRAFT_WRITER);
    }

    EvidenceStore(Context context, File directory, Executor imports, Executor writer) {
        this.writer = writer;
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
            snapshots.put(handle, snapshot(draft));
        }
        return draft;
    }

    private static EvidenceDraft snapshot(EvidenceDraft source) {
        EvidenceDraft copy = new EvidenceDraft();
        copy.text = source.text;
        copy.label = source.label;
        copy.files.addAll(source.files);
        return copy;
    }

    public void save(String handle) {
        EvidenceDraft draft = get(handle);
        EvidenceDraft previous = snapshots.get(handle);
        if (previous != null && draft.text.equals(previous.text) && draft.files.equals(previous.files)
            && (draft.isEmpty() || draft.label.equals(previous.label))) return;
        enqueueSave(handle, draft, false);
    }

    private void enqueueSave(String handle, EvidenceDraft draft, boolean finishImport) {
        EvidenceDraft copy = snapshot(draft);
        snapshots.put(handle, copy);
        lastWrite = CompletableFuture.runAsync(() -> {
            boolean success = persist(handle, copy, finishImport);
            if (!success || finishImport) main.post(() -> {
                if (finishImport) importState = ImportState.IDLE;
                if (!success) {
                    snapshots.remove(handle, copy); // Allow a retry unless a newer edit is queued.
                    notifyResult(R.string.evidence_save_failed);
                } else {
                    notice = context.getString(R.string.evidence_imported, copy.label);
                    if (listener != null) listener.run();
                }
            });
        }, writer);
    }

    /** Only process-death state needs to wait for queued drafts; never wait for file copies. */
    public void flush() {
        lastWrite.join();
    }

    private boolean persist(String handle, EvidenceDraft draft, boolean finishImport) {
        try {
            SharedPreferences.Editor edit = saved.edit();
            if (finishImport) edit.remove("import_pending");
            if (draft.isEmpty()) edit.remove("draft:" + handle);
            else edit.putString("draft:" + handle, draft.toJson());
            return edit.commit();
        } catch (JSONException | RuntimeException ignored) {
            return false;
        }
    }

    public ArrayList<String> savedHandles() {
        LinkedHashSet<String> result = new LinkedHashSet<>();
        for (String key : saved.getAll().keySet()) if (key.startsWith("draft:")) result.add(key.substring(6));
        snapshots.forEach((handle, draft) -> {
            if (draft.isEmpty()) result.remove(handle);
            else result.add(handle);
        });
        return new ArrayList<>(result);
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
        importState = ImportState.RUNNING;
        if (listener != null) listener.run();
        Runnable copy = () -> {
            // The worker starts only after the draft and marker are durable.
            ArrayList<File> imported = new ArrayList<>();
            boolean success = false;
            try {
                for (Uri uri : files) imported.add(EvidenceFiles.importFile(context.getContentResolver(), uri, directory));
                success = true;
            } catch (Exception ignored) {
                for (File file : imported) file.delete();
            }
            final boolean complete = success;
            main.post(() -> {
                if (complete) {
                    target.text = combined;
                    target.label = label;
                    for (File file : imported) target.files.add(file.getAbsolutePath());
                    enqueueSave(handle, target, true);
                } else {
                    failImport();
                }
            });
        };
        lastWrite = CompletableFuture.runAsync(() -> {
            if (!saved.edit().putBoolean("import_pending", true).commit()) {
                main.post(() -> {
                    importState = ImportState.IDLE;
                    notifyResult(R.string.evidence_save_failed);
                });
                return;
            }
            try {
                imports.execute(copy);
            } catch (RuntimeException e) {
                main.post(this::failImport);
            }
        }, writer);
    }

    private void failImport() {
        lastWrite = CompletableFuture.runAsync(() -> {
            boolean cleared = saved.edit().remove("import_pending").commit();
            main.post(() -> {
                importState = ImportState.IDLE;
                notifyResult(cleared ? R.string.evidence_import_failed : R.string.evidence_save_failed);
            });
        }, writer);
    }

    private void notifyResult(int message) {
        notice = context.getString(message);
        if (listener != null) listener.run();
    }
}
