package com.termux.app.terminal;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import com.termux.R;
import com.termux.app.TermuxExecutors;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import org.json.JSONException;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/** App-owned drafts and import work survive activity replacement; private preferences survive process death. */
public final class EvidenceStore {
    private static final String IMPORT_PENDING = "import_pending";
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
    private record Publication(String handle, EvidenceDraft draft, String batchId) {}
    private Publication unpublished;
    /** Pending batch IDs survive process death until their draft commit or successful discard. */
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
        if (saved.contains(IMPORT_PENDING)) {
            notice = context.getString(R.string.evidence_import_interrupted);
            Set<String> interrupted = pendingBatchIds();
            imports.execute(() -> recoverBatches(interrupted));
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
        enqueueSave(handle, draft, null);
    }

    private void enqueueSave(String handle, EvidenceDraft draft, String batchId) {
        EvidenceDraft copy = snapshot(draft);
        snapshots.put(handle, copy);
        boolean finishImport = batchId != null;
        lastWrite = CompletableFuture.runAsync(() -> {
            boolean success = persist(handle, copy, batchId);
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

    private boolean persist(String handle, EvidenceDraft draft, String batchId) {
        if (batchId != null || (unpublished != null && unpublished.handle().equals(handle))) {
            unpublished = new Publication(handle, draft, batchId != null ? batchId : unpublished.batchId());
        }
        try {
            SharedPreferences.Editor edit = saved.edit();
            if (unpublished != null) {
                // Another draft can now contain paths from this batch, e.g. through Recover.
                if (!unpublished.handle().equals(handle)) writeDraft(edit, unpublished.handle(), unpublished.draft());
                updatePending(edit, null, Set.of(unpublished.batchId()));
            }
            writeDraft(edit, handle, draft);
            if (!edit.commit()) return false;
            unpublished = null;
            return true;
        } catch (JSONException | RuntimeException ignored) {
            return false;
        }
    }

    private Set<String> pendingBatchIds() {
        Object pending = saved.getAll().get(IMPORT_PENDING);
        // Booleans from older releases did not identify a batch; a single String identified one.
        Set<?> values = pending instanceof Set<?> ids ? ids : pending instanceof String id ? Set.of(id) : Set.of();
        Set<String> ids = new LinkedHashSet<>();
        for (Object value : values) {
            if (value instanceof String id) {
                try {
                    String canonical = UUID.fromString(id).toString();
                    if (canonical.equalsIgnoreCase(id)) ids.add(canonical);
                } catch (IllegalArgumentException ignored) {
                    // A corrupt marker owns no batch directory.
                }
            }
        }
        return ids;
    }

    /** Preference edits are serialized on the writer; this does no attachment filesystem I/O. */
    private void updatePending(SharedPreferences.Editor edit, String added, Set<String> removed) {
        Set<String> ids = pendingBatchIds();
        ids.removeAll(removed);
        if (added != null) ids.add(added);
        if (ids.isEmpty()) edit.remove(IMPORT_PENDING);
        else edit.putStringSet(IMPORT_PENDING, ids);
    }

    private boolean commitPending(String added, Set<String> removed) {
        try {
            SharedPreferences.Editor edit = saved.edit();
            updatePending(edit, added, removed);
            return edit.commit();
        } catch (RuntimeException e) {
            Logger.logStackTraceWithMessage("EvidenceStore", "Cannot write evidence recovery markers", e);
            return false;
        }
    }

    private boolean discard(EvidenceFiles.Batch batch) {
        try {
            return batch.discard();
        } catch (RuntimeException e) {
            Logger.logStackTraceWithMessage("EvidenceStore", "Cannot discard evidence batch " + batch.id(), e);
            return false;
        }
    }

    /** Runs on the import worker, independently of draft flushes. */
    private void recoverBatches(Set<String> interrupted) {
        Set<String> cleaned = new LinkedHashSet<>();
        for (String id : interrupted) {
            if (discard(new EvidenceFiles.Batch(directory, UUID.fromString(id)))) cleaned.add(id);
        }
        writer.execute(() -> commitPending(null, cleaned));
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
                enqueueSave(handle, target, batch.id().toString());
                if (listener != null) listener.run();
            });
        };
        writer.execute(() -> {
            // Repair failed publications first; remaining markers own only discardable batches.
            if (unpublished != null && !persist(unpublished.handle(), unpublished.draft(), null)) {
                main.post(() -> finishFailedImport(R.string.evidence_save_failed));
                return;
            }
            Set<String> interrupted = pendingBatchIds();
            if (!commitPending(batch.id().toString(), Set.of())) {
                main.post(() -> finishFailedImport(R.string.evidence_save_failed));
                return;
            }
            try {
                imports.execute(() -> {
                    if (!interrupted.isEmpty()) recoverBatches(interrupted);
                    copy.run();
                });
            } catch (RuntimeException e) {
                commitPending(null, Set.of(batch.id().toString()));
                main.post(() -> finishFailedImport(R.string.evidence_import_failed));
            }
        });
    }

    private void failImport(EvidenceFiles.Batch batch, int message) {
        imports.execute(() -> {
            boolean discarded = discard(batch);
            writer.execute(() -> {
                boolean cleared = discarded && commitPending(null, Set.of(batch.id().toString()));
                main.post(() -> finishFailedImport(cleared ? message : R.string.evidence_save_failed));
            });
        });
    }

    private void finishFailedImport(int message) {
        importState = ImportState.IDLE;
        notifyResult(message);
    }

    private void notifyResult(int message) {
        notice = context.getString(message);
        if (listener != null) listener.run();
    }
}
