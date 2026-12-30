package com.termux.app.terminal;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import com.termux.R;
import com.termux.app.TermuxExecutors;
import com.termux.shared.termux.TermuxConstants;

import org.json.JSONException;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/** App-owned drafts and import work survive activity replacement; private preferences survive process death. */
public final class EvidenceStore {
    private final Context context;
    private final SharedPreferences saved;
    private final File directory;
    private final Executor imports;
    private final Executor writer;
    private final Handler main = new Handler(Looper.getMainLooper());
    private CompletableFuture<Void> lastWrite = CompletableFuture.completedFuture(null);
    // Main-thread snapshots include queued writes, so replacement views see edits immediately.
    private final Map<String, EvidenceDraft> snapshots = new LinkedHashMap<>();
    private final Map<String, EvidenceDraft> drafts = new LinkedHashMap<>();
    /** Writer-owned: a failed publication must be retried with its marker removal. */
    private record Publication(String handle, EvidenceDraft draft) {}
    private Publication unpublished;
    /** The pending batch ID survives process death until the draft commit. */
    private enum ImportState { IDLE, RUNNING }
    private ImportState importState = ImportState.IDLE;

    private Runnable listener;
    private String notice;

    public EvidenceStore(Context context) {
        this(context, new File(TermuxConstants.TERMUX_HOME_DIR_PATH, ".local/share/termux/evidence"));
    }

    EvidenceStore(Context context, File directory) {
        this(context, directory,
            TermuxExecutors.newSingleDaemonExecutor("TermuxEvidenceImport"),
            TermuxExecutors.newSingleDaemonExecutor("TermuxEvidenceDraftWriter"));
    }

    EvidenceStore(Context context, File directory, Executor imports, Executor writer) {
        this.writer = writer;
        this.imports = imports;
        this.context = context.getApplicationContext();
        this.directory = directory;
        saved = context.getSharedPreferences("evidence-drafts", Context.MODE_PRIVATE);
        if (saved.contains("import_pending")) {
            notice = context.getString(R.string.evidence_import_interrupted);
            Object pending = saved.getAll().get("import_pending");
            lastWrite = CompletableFuture.runAsync(() -> {
                // Older releases stored only a boolean, with no ownership information.
                if (pending instanceof String id && !new EvidenceFiles.Batch(directory, UUID.fromString(id)).discard()) return;
                saved.edit().remove("import_pending").commit();
            }, writer);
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
        if (finishImport || (unpublished != null && unpublished.handle().equals(handle))) {
            unpublished = new Publication(handle, draft);
        }
        try {
            SharedPreferences.Editor edit = saved.edit();
            if (unpublished != null) {
                // Another draft can now contain paths from this batch, e.g. through Recover.
                if (!unpublished.handle().equals(handle)) writeDraft(edit, unpublished.handle(), unpublished.draft());
                edit.remove("import_pending");
            }
            writeDraft(edit, handle, draft);
            if (!edit.commit()) return false;
            unpublished = null;
            return true;
        } catch (JSONException | RuntimeException ignored) {
            return false;
        }
    }

    private static void writeDraft(SharedPreferences.Editor edit, String handle, EvidenceDraft draft) throws JSONException {
        if (draft.isEmpty()) edit.remove("draft:" + handle);
        else edit.putString("draft:" + handle, draft.toJson());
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
        if (target.withTextAppended(text).length() > EvidenceDraft.MAX_TEXT || target.files.size() + files.size() > EvidenceDraft.MAX_FILES) {
            notifyResult(R.string.evidence_limits);
            return;
        }
        for (Uri uri : files) {
            if (uri == null || !"content".equals(uri.getScheme())) { notifyResult(R.string.evidence_import_failed); return; }
        }
        importState = ImportState.RUNNING;
        save(handle);
        if (listener != null) listener.run();
        EvidenceFiles.Batch batch = new EvidenceFiles.Batch(directory, UUID.randomUUID());
        List<Uri> sources = List.copyOf(files);
        Runnable copy = () -> {
            List<String> imported;
            try {
                imported = batch.copy(context.getContentResolver(), sources);
            } catch (Exception ignored) {
                main.post(() -> failImport(batch, R.string.evidence_import_failed));
                return;
            }
            main.post(() -> {
                // The user can keep typing and stage selections while the provider streams.
                String combined = target.withTextAppended(text);
                if (combined.length() > EvidenceDraft.MAX_TEXT || target.files.size() + imported.size() > EvidenceDraft.MAX_FILES) {
                    failImport(batch, R.string.evidence_limits);
                    return;
                }
                target.text = combined;
                target.label = label;
                target.files.addAll(imported);
                enqueueSave(handle, target, true);
                if (listener != null) listener.run();
            });
        };
        lastWrite = CompletableFuture.runAsync(() -> {
            // Don't replace the previous batch's recovery marker until its draft is durable.
            if ((unpublished != null && !persist(unpublished.handle(), unpublished.draft(), false))
                || !saved.edit().putString("import_pending", batch.id().toString()).commit()) {
                main.post(() -> {
                    importState = ImportState.IDLE;
                    notifyResult(R.string.evidence_save_failed);
                });
                return;
            }
            try {
                imports.execute(copy);
            } catch (RuntimeException e) {
                main.post(() -> failImport(batch, R.string.evidence_import_failed));
            }
        }, writer);
    }

    private void failImport(EvidenceFiles.Batch batch, int message) {
        lastWrite = CompletableFuture.runAsync(() -> {
            boolean cleared = batch.discard() && saved.edit().remove("import_pending").commit();
            main.post(() -> {
                importState = ImportState.IDLE;
                notifyResult(cleared ? message : R.string.evidence_save_failed);
            });
        }, writer);
    }

    private void notifyResult(int message) {
        notice = context.getString(message);
        if (listener != null) listener.run();
    }
}
