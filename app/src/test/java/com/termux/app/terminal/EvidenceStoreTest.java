package com.termux.app.terminal;

import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.content.ClipData;
import android.net.Uri;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.file.Files;
import java.util.List;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class)
public class EvidenceStoreTest {
    @Test
    public void sessionDraftsRemainSeparateAndRecoverableAfterProcessRecreation() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        context.getSharedPreferences("evidence-drafts", 0).edit().clear().commit();
        EvidenceStore store = new EvidenceStore(context);
        store.get("a").text = "Explain this screenshot";
        store.get("a").label = "Agent A";
        store.get("a").files.add("/private/evidence/capture.png");
        store.get("b").text = "npm test";
        store.save("a");
        store.save("b");
        store.flush();
        EvidenceStore restored = new EvidenceStore(context);
        assertEquals("Explain this screenshot\n/private/evidence/capture.png", restored.get("a").payload());
        assertEquals("npm test", restored.get("b").payload());
        assertEquals(2, restored.savedHandles().size());
        restored.get("b").text = "";
        restored.save("b");
        restored.flush();
        assertEquals(1, restored.savedHandles().size());
        assertTrue(EvidenceDraft.needsBracketedPaste(restored.get("a").payload()));
        assertTrue(EvidenceDraft.needsBracketedPaste("a\rb"));
        assertFalse(EvidenceDraft.needsBracketedPaste("npm test"));
        assertEquals(restored.get("a").payload(), EvidenceDraft.fromJson(restored.get("a").toJson()).payload());
    }

    @Test
    public void ungrantedFileUrisAndOversizedDraftsFailWithoutChangingTheOriginal() {
        Context context = RuntimeEnvironment.getApplication();
        context.getSharedPreferences("evidence-drafts", 0).edit().clear().commit();
        EvidenceStore store = new EvidenceStore(context);
        store.get("a").text = "keep me";
        ArrayList<Uri> files = new ArrayList<>();
        files.add(Uri.parse("file:///private/secret"));
        store.importEvidence("a", "A", "new text", files);
        assertEquals("keep me", store.get("a").text);
        assertTrue(store.get("a").files.isEmpty());
        assertFalse(store.isImporting());
        assertNotNull(store.takeNotice());
        String oversized = new String(new char[EvidenceDraft.MAX_TEXT + 1]).replace('\0', 'x');
        store.importEvidence("a", "A", oversized, new ArrayList<>());
        assertEquals("keep me", store.get("a").text);
        assertFalse(store.isImporting());
    }

    @Test
    public void realImportCompletesWithoutAViewAndPublishesTheDraftAtomically() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        context.getSharedPreferences("evidence-drafts", 0).edit().clear().commit();
        java.io.File directory = new java.io.File(context.getCacheDir(), "evidence");
        EvidenceStore store = new EvidenceStore(context, directory, Runnable::run, Runnable::run);
        store.get("a").text = "original";
        store.save("a");
        Uri uri = Uri.parse("content://pictures/photo");
        byte[] content = new byte[]{1, 2, 3};
        org.robolectric.Shadows.shadowOf(context.getContentResolver()).registerInputStream(uri, new java.io.ByteArrayInputStream(content));
        ArrayList<Uri> files = new ArrayList<>();
        files.add(uri);
        store.importEvidence("a", "Agent", "shared note", files);
        publishImport(store);
        EvidenceStore restored = new EvidenceStore(context, directory);
        assertEquals("original\n\nshared note", restored.get("a").text);
        assertEquals(1, restored.get("a").files.size());
        assertArrayEquals(content, java.nio.file.Files.readAllBytes(new java.io.File(restored.get("a").files.get(0)).toPath()));
        assertNull(restored.takeNotice());
        assertNotNull(store.takeNotice());
    }

    @Test
    public void aFailedBatchDoesNotPublishAnEarlierSuccessfulFile() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        context.getSharedPreferences("evidence-drafts", 0).edit().clear().commit();
        java.io.File directory = new java.io.File(context.getCacheDir(), "failed-evidence");
        EvidenceStore store = new EvidenceStore(context, directory, Runnable::run, Runnable::run);
        store.get("a").text = "original";
        Uri first = Uri.parse("content://pictures/first"), second = Uri.parse("content://pictures/second");
        org.robolectric.Shadows.shadowOf(context.getContentResolver()).registerInputStream(first, new java.io.ByteArrayInputStream(new byte[]{1}));
        org.robolectric.Shadows.shadowOf(context.getContentResolver()).registerInputStream(second, new java.io.InputStream() {
            public int read() throws java.io.IOException { throw new java.io.IOException("synthetic read failure"); }
        });
        ArrayList<Uri> files = new ArrayList<>();
        files.add(first);
        files.add(second);
        store.importEvidence("a", "Agent", "shared note", files);
        publishImport(store);
        assertEquals("original", store.get("a").text);
        assertTrue(store.get("a").files.isEmpty());
        assertEquals(0, directory.list().length);
        assertNotNull(store.takeNotice());
    }

    private void publishImport(EvidenceStore store) {
        var saved = RuntimeEnvironment.getApplication().getSharedPreferences("evidence-drafts", 0);
        assertTrue(store.isImporting());
        assertTrue(saved.contains("import_pending"));
        assertEquals("original", store.get("a").text);
        assertTrue(store.get("a").files.isEmpty());
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        assertFalse(store.isImporting());
        assertFalse(saved.contains("import_pending"));
    }

    @Test public void publishMergesTheLatestSelectionAndRechecksLimits() {
        Context context = RuntimeEnvironment.getApplication();
        File directory = new File(context.getCacheDir(), "merge");
        EvidenceStore store = new EvidenceStore(context, directory, Runnable::run, Runnable::run);
        Uri uri = Uri.parse("content://files/first");
        org.robolectric.Shadows.shadowOf(context.getContentResolver()).registerInputStream(uri, new ByteArrayInputStream(new byte[]{1}));
        store.get("a").text = "before";
        store.importEvidence("a", "Agent", "note", new ArrayList<>(List.of(uri)));
        store.get("a").text = "before\n\nnew selection";
        store.save("a");
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        EvidenceDraft saved = new EvidenceStore(context, directory).get("a");
        assertEquals("before\n\nnew selection\n\nnote", saved.text);
        assertEquals(1, saved.files.size());
        assertTrue(new File(saved.files.get(0)).exists());
        org.robolectric.Shadows.shadowOf(context.getContentResolver()).registerInputStream(uri, new ByteArrayInputStream(new byte[]{2}));
        store.importEvidence("a", "Agent", "more", new ArrayList<>(List.of(uri)));
        store.get("a").text = "x".repeat(EvidenceDraft.MAX_TEXT);
        store.save("a");
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        assertEquals(EvidenceDraft.MAX_TEXT, store.get("a").text.length());
        assertEquals(saved.files, store.get("a").files);
        assertEquals(1, directory.list().length);
    }

    @Test public void interruptedBatchOwnsOnlyItsStagingAndPublishedDirectories() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        File directory = new File(context.getCacheDir(), "recovery");
        EvidenceStore store = new EvidenceStore(context, directory, Runnable::run, Runnable::run);
        Uri first = Uri.parse("content://files/first"), second = Uri.parse("content://files/second");
        var resolver = org.robolectric.Shadows.shadowOf(context.getContentResolver());
        resolver.registerInputStream(first, new ByteArrayInputStream(new byte[]{1}));
        store.importEvidence("a", "Agent", "published", new ArrayList<>(List.of(first)));
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        File published = new File(store.get("a").files.get(0));
        resolver.registerInputStream(first, new ByteArrayInputStream(new byte[]{2}));
        resolver.registerInputStream(second, new ByteArrayInputStream(new byte[]{3}));
        store.importEvidence("a", "Agent", "unpublished", new ArrayList<>(List.of(first, second)));
        assertEquals(2, directory.list().length);
        // Simulate process death after the directory rename but before the UI publishes the draft.
        EvidenceStore recovered = new EvidenceStore(context, directory, Runnable::run, Runnable::run);
        assertNotNull(recovered.takeNotice());
        assertEquals("published", recovered.get("a").text);
        assertArrayEquals(new byte[]{1}, Files.readAllBytes(published.toPath()));
        assertEquals(1, directory.list().length);
    }

    @Test
    public void savingAfterFailedPublicationCannotLeaveARecoverableBatchMarkedPending() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        var preferences = context.getSharedPreferences("evidence-drafts", Context.MODE_PRIVATE);
        var failNextEdit = new java.util.concurrent.atomic.AtomicBoolean();
        var faultInjected = (android.content.SharedPreferences) java.lang.reflect.Proxy.newProxyInstance(
            getClass().getClassLoader(), new Class<?>[]{android.content.SharedPreferences.class}, (proxy, method, args) -> {
                if (method.getName().equals("edit") && failNextEdit.getAndSet(false)) {
                    throw new IllegalStateException("Preference write could not start");
                }
                return method.invoke(preferences, args);
            });
        Context withWriteFailure = new android.content.ContextWrapper(context) {
            @Override public android.content.SharedPreferences getSharedPreferences(String name, int mode) {
                return faultInjected;
            }
        };
        File directory = new File(context.getCacheDir(), "failed-publication");
        var writes = new java.util.ArrayDeque<Runnable>();
        EvidenceStore store = new EvidenceStore(withWriteFailure, directory, Runnable::run, writes::add);
        Uri uri = Uri.parse("content://pictures/first");
        org.robolectric.Shadows.shadowOf(context.getContentResolver())
            .registerInputStream(uri, new ByteArrayInputStream(new byte[]{7}));
        store.importEvidence("original", "Agent", "imported", new ArrayList<>(List.of(uri)));
        writes.remove().run(); // Records the marker, copies, and queues main-thread publication.
        var main = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper());
        main.idle();
        failNextEdit.set(true);
        writes.remove().run();
        main.idle();
        assertFalse(store.isImporting());
        assertTrue(preferences.contains("import_pending"));
        assertEquals(context.getString(com.termux.R.string.evidence_save_failed), store.takeNotice());

        // Recover the live draft to a different session, as the dock permits after a save failure.
        store.get("recovered").files.addAll(store.get("original").files);
        store.get("recovered").text = "edited";
        store.save("recovered");
        writes.remove().run();

        EvidenceStore restored = new EvidenceStore(context, directory, Runnable::run, Runnable::run);
        assertEquals("edited", restored.get("recovered").text);
        assertEquals(1, restored.get("recovered").files.size());
        assertArrayEquals(new byte[]{7}, Files.readAllBytes(new File(restored.get("recovered").files.get(0)).toPath()));
        assertEquals(restored.get("recovered").files, restored.get("original").files);
        assertNull(restored.takeNotice());
    }

    @Test
    public void duplicateShareUrisAreNotImportedTwiceAndInterruptedWorkIsReported() {
        Uri uri = Uri.parse("content://pictures/photo");
        Intent intent = new Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uri);
        intent.setClipData(ClipData.newRawUri("photo", uri));
        assertEquals(1, EvidenceDock.uris(intent).size());
        Context context = RuntimeEnvironment.getApplication();
        context.getSharedPreferences("evidence-drafts", 0).edit().clear().putBoolean("import_pending", true).commit();
        EvidenceStore store = new EvidenceStore(context);
        assertFalse(store.isImporting());
        assertNotNull(store.takeNotice());
        assertNull(store.takeNotice());
    }

    @Test public void aDraftCanFlushWhileInterruptedBatchRecoveryHasNotRun() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        var preferences = context.getSharedPreferences("evidence-drafts", Context.MODE_PRIVATE);
        String id = java.util.UUID.randomUUID().toString();
        preferences.edit().putString("import_pending", id).commit();
        File directory = new File(context.getCacheDir(), "recovery-not-run");
        var interrupted = Files.createDirectories(directory.toPath().resolve(".pending-" + id));
        Files.writeString(interrupted.resolve("partial"), "unfinished");
        var imports = new java.util.ArrayDeque<Runnable>();
        EvidenceStore store = new EvidenceStore(context, directory, imports::add, Runnable::run);
        assertTrue(Files.isDirectory(interrupted));
        store.get("agent").text = "new draft";
        store.save("agent");
        store.flush();
        assertTrue(preferences.getString("draft:agent", "").contains("new draft"));
        assertTrue(Files.isDirectory(interrupted));
        imports.remove().run();
        assertFalse(Files.exists(interrupted));
        assertFalse(preferences.contains("import_pending"));
    }

    @Test public void malformedRecoveryMarkerDoesNotPoisonFlushOrFutureImports() {
        Context context = RuntimeEnvironment.getApplication();
        var preferences = context.getSharedPreferences("evidence-drafts", Context.MODE_PRIVATE);
        preferences.edit().putString("import_pending", "not-a-uuid").commit();
        EvidenceStore store = new EvidenceStore(context, context.getCacheDir(), Runnable::run, Runnable::run);
        store.flush();
        assertFalse(preferences.contains("import_pending"));
        store.importEvidence("agent", "Agent", "new note", new ArrayList<>());
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        store.flush();
        assertFalse(preferences.contains("import_pending"));
        assertEquals("new note", store.get("agent").text);
    }

    @Test public void publishingNewEvidenceKeepsFailedCleanupOwnedUntilItCanBeRetried() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        var preferences = context.getSharedPreferences("evidence-drafts", Context.MODE_PRIVATE);
        String id = java.util.UUID.randomUUID().toString();
        preferences.edit().putString("import_pending", id).commit();
        File directory = new File(context.getCacheDir(), "uncleaned");
        var interrupted = Files.createDirectories(directory.toPath().resolve("batch-" + id));
        var nonEmpty = Files.createDirectory(interrupted.resolve("nested"));
        var obstruction = Files.writeString(nonEmpty.resolve("attachment"), "not deletable by flat batch cleanup");
        EvidenceStore store = new EvidenceStore(context, directory, Runnable::run, Runnable::run);
        store.importEvidence("a", "Agent", "new note", new ArrayList<>());
        var main = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper());
        main.idle();
        assertFalse(store.isImporting());
        assertEquals(java.util.Set.of(id), preferences.getStringSet("import_pending", java.util.Set.of()));
        assertTrue(Files.exists(interrupted));
        assertEquals("new note", store.get("a").text);

        Files.delete(obstruction);
        EvidenceStore restarted = new EvidenceStore(context, directory, Runnable::run, Runnable::run);
        assertFalse(preferences.contains("import_pending"));
        assertFalse(Files.exists(interrupted));
        assertEquals("new note", restarted.get("a").text);
    }
}
