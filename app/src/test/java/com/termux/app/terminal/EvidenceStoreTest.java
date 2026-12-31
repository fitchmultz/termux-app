package com.termux.app.terminal;

import android.app.Application;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Looper;

import com.termux.R;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class)
public class EvidenceStoreTest {
    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    private Context context;
    private SharedPreferences preferences;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        preferences = context.getSharedPreferences("evidence-drafts", Context.MODE_PRIVATE);
        preferences.edit().clear().commit();
    }

    private EvidenceStore syncStore(File directory) {
        return new EvidenceStore(context, directory, Runnable::run, Runnable::run);
    }

    private void registerStream(Uri uri, byte[] bytes) {
        Shadows.shadowOf(context.getContentResolver()).registerInputStream(uri, new ByteArrayInputStream(bytes));
    }

    private static void idleMain() {
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    @Test
    public void sessionDraftsRemainSeparateAndRecoverableAfterProcessRecreation() throws Exception {
        File directory = temp.newFolder("drafts");
        EvidenceStore store = syncStore(directory);
        store.get("a").text = "Explain this screenshot";
        store.get("a").label = "Agent A";
        store.get("a").files.add("/private/evidence/capture.png");
        store.get("b").text = "npm test";
        store.save("a");
        store.save("b");
        store.flush();
        EvidenceStore restored = syncStore(directory);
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
    public void ungrantedFileUrisAndOversizedDraftsFailWithoutChangingTheOriginal() throws Exception {
        EvidenceStore store = syncStore(temp.newFolder("rejected"));
        store.get("a").text = "keep me";
        store.importEvidence("a", "A", "new text", new ArrayList<>(List.of(Uri.parse("file:///private/secret"))));
        assertEquals("keep me", store.get("a").text);
        assertTrue(store.get("a").files.isEmpty());
        assertFalse(store.isImporting());
        assertNotNull(store.takeNotice());
        String oversized = "x".repeat(EvidenceDraft.MAX_TEXT + 1);
        store.importEvidence("a", "A", oversized, new ArrayList<>());
        assertEquals("keep me", store.get("a").text);
        assertFalse(store.isImporting());
    }

    @Test
    public void realImportCompletesWithoutAViewAndPublishesTheDraftAtomically() throws Exception {
        File directory = temp.newFolder("evidence");
        EvidenceStore store = syncStore(directory);
        store.get("a").text = "original";
        store.save("a");
        Uri uri = Uri.parse("content://pictures/photo");
        byte[] content = new byte[]{1, 2, 3};
        registerStream(uri, content);
        store.importEvidence("a", "Agent", "shared note", new ArrayList<>(List.of(uri)));
        publishImport(store);
        EvidenceStore restored = syncStore(directory);
        assertEquals("original\n\nshared note", restored.get("a").text);
        assertEquals(1, restored.get("a").files.size());
        assertArrayEquals(content, Files.readAllBytes(new File(restored.get("a").files.get(0)).toPath()));
        assertNull(restored.takeNotice());
        assertNotNull(store.takeNotice());
    }

    @Test
    public void aFailedBatchDoesNotPublishAnEarlierSuccessfulFile() throws Exception {
        File directory = temp.newFolder("failed-evidence");
        EvidenceStore store = syncStore(directory);
        store.get("a").text = "original";
        Uri first = Uri.parse("content://pictures/first"), second = Uri.parse("content://pictures/second");
        registerStream(first, new byte[]{1});
        Shadows.shadowOf(context.getContentResolver()).registerInputStream(second, new InputStream() {
            @Override public int read() throws IOException { throw new IOException("synthetic read failure"); }
        });
        store.importEvidence("a", "Agent", "shared note", new ArrayList<>(List.of(first, second)));
        publishImport(store);
        assertEquals("original", store.get("a").text);
        assertTrue(store.get("a").files.isEmpty());
        assertEquals(0, directory.list().length);
        assertNotNull(store.takeNotice());
    }

    private void publishImport(EvidenceStore store) {
        assertTrue(store.isImporting());
        assertTrue(preferences.contains("import_pending"));
        assertEquals("original", store.get("a").text);
        assertTrue(store.get("a").files.isEmpty());
        idleMain();
        assertFalse(store.isImporting());
        assertFalse(preferences.contains("import_pending"));
    }

    @Test
    public void publishMergesTheLatestSelectionAndRechecksLimits() throws Exception {
        File directory = temp.newFolder("merge");
        EvidenceStore store = syncStore(directory);
        Uri uri = Uri.parse("content://files/first");
        registerStream(uri, new byte[]{1});
        store.get("a").text = "before";
        store.importEvidence("a", "Agent", "note", new ArrayList<>(List.of(uri)));
        store.get("a").text = "before\n\nnew selection";
        store.save("a");
        idleMain();
        EvidenceDraft saved = syncStore(directory).get("a");
        assertEquals("before\n\nnew selection\n\nnote", saved.text);
        assertEquals(1, saved.files.size());
        assertTrue(new File(saved.files.get(0)).exists());
        registerStream(uri, new byte[]{2});
        store.importEvidence("a", "Agent", "more", new ArrayList<>(List.of(uri)));
        store.get("a").text = "x".repeat(EvidenceDraft.MAX_TEXT);
        store.save("a");
        idleMain();
        assertEquals(EvidenceDraft.MAX_TEXT, store.get("a").text.length());
        assertEquals(saved.files, store.get("a").files);
        assertEquals(1, directory.list().length);
    }

    @Test
    public void interruptedBatchOwnsOnlyItsStagingAndPublishedDirectories() throws Exception {
        File directory = temp.newFolder("recovery");
        EvidenceStore store = syncStore(directory);
        Uri first = Uri.parse("content://files/first"), second = Uri.parse("content://files/second");
        registerStream(first, new byte[]{1});
        store.importEvidence("a", "Agent", "published", new ArrayList<>(List.of(first)));
        idleMain();
        File published = new File(store.get("a").files.get(0));
        registerStream(first, new byte[]{2});
        registerStream(second, new byte[]{3});
        store.importEvidence("a", "Agent", "unpublished", new ArrayList<>(List.of(first, second)));
        assertEquals(2, directory.list().length);
        // Simulate process death after the directory rename but before the UI publishes the draft.
        EvidenceStore recovered = syncStore(directory);
        assertNotNull(recovered.takeNotice());
        assertEquals("published", recovered.get("a").text);
        assertArrayEquals(new byte[]{1}, Files.readAllBytes(published.toPath()));
        assertEquals(1, directory.list().length);
    }

    @Test
    public void savingAfterFailedPublicationCannotLeaveARecoverableBatchMarkedPending() throws Exception {
        AtomicBoolean failNextEdit = new AtomicBoolean();
        SharedPreferences faultInjected = (SharedPreferences) Proxy.newProxyInstance(
            getClass().getClassLoader(), new Class<?>[]{SharedPreferences.class}, (proxy, method, args) -> {
                if (method.getName().equals("edit") && failNextEdit.getAndSet(false)) {
                    throw new IllegalStateException("Preference write could not start");
                }
                return method.invoke(preferences, args);
            });
        Context withWriteFailure = new ContextWrapper(context) {
            @Override public SharedPreferences getSharedPreferences(String name, int mode) {
                return faultInjected;
            }
        };
        File directory = temp.newFolder("failed-publication");
        ArrayDeque<Runnable> writes = new ArrayDeque<>();
        EvidenceStore store = new EvidenceStore(withWriteFailure, directory, Runnable::run, writes::add);
        Uri uri = Uri.parse("content://pictures/first");
        registerStream(uri, new byte[]{7});
        store.importEvidence("original", "Agent", "imported", new ArrayList<>(List.of(uri)));
        writes.remove().run(); // Records the marker, copies, and queues main-thread publication.
        idleMain();
        failNextEdit.set(true);
        writes.remove().run();
        idleMain();
        assertFalse(store.isImporting());
        assertTrue(preferences.contains("import_pending"));
        assertEquals(context.getString(R.string.evidence_save_failed), store.takeNotice());

        // Recover the live draft to a different session, as the dock permits after a save failure.
        store.get("recovered").files.addAll(store.get("original").files);
        store.get("recovered").text = "edited";
        store.save("recovered");
        writes.remove().run();

        EvidenceStore restored = syncStore(directory);
        assertEquals("edited", restored.get("recovered").text);
        assertEquals(1, restored.get("recovered").files.size());
        assertArrayEquals(new byte[]{7}, Files.readAllBytes(new File(restored.get("recovered").files.get(0)).toPath()));
        assertEquals(restored.get("recovered").files, restored.get("original").files);
        assertNull(restored.takeNotice());
    }

    @Test
    public void interruptedLegacyImportMarkerIsReportedOnce() throws Exception {
        preferences.edit().putBoolean("import_pending", true).commit();
        EvidenceStore store = syncStore(temp.newFolder("legacy-interrupted"));
        assertFalse(store.isImporting());
        assertFalse(preferences.contains("import_pending"));
        assertNotNull(store.takeNotice());
        assertNull(store.takeNotice());
    }

    @Test
    public void aDraftCanFlushWhileInterruptedBatchRecoveryHasNotRun() throws Exception {
        String id = UUID.randomUUID().toString();
        preferences.edit().putString("import_pending", id).commit();
        File directory = temp.newFolder("recovery-not-run");
        var interrupted = Files.createDirectories(directory.toPath().resolve(".pending-" + id));
        Files.writeString(interrupted.resolve("partial"), "unfinished");
        ArrayDeque<Runnable> imports = new ArrayDeque<>();
        Executor deferredImports = imports::add;
        EvidenceStore store = new EvidenceStore(context, directory, deferredImports, Runnable::run);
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

    @Test
    public void malformedRecoveryMarkerDoesNotPoisonFlushOrFutureImports() throws Exception {
        preferences.edit().putString("import_pending", "not-a-uuid").commit();
        EvidenceStore store = syncStore(temp.newFolder("malformed-marker"));
        store.flush();
        assertFalse(preferences.contains("import_pending"));
        store.importEvidence("agent", "Agent", "new note", new ArrayList<>());
        idleMain();
        store.flush();
        assertFalse(preferences.contains("import_pending"));
        assertEquals("new note", store.get("agent").text);
    }

    @Test
    public void publishingNewEvidenceKeepsFailedCleanupOwnedUntilItCanBeRetried() throws Exception {
        String id = UUID.randomUUID().toString();
        preferences.edit().putString("import_pending", id).commit();
        File directory = temp.newFolder("uncleaned");
        var interrupted = Files.createDirectories(directory.toPath().resolve("batch-" + id));
        var nonEmpty = Files.createDirectory(interrupted.resolve("nested"));
        var obstruction = Files.writeString(nonEmpty.resolve("attachment"), "not deletable by flat batch cleanup");
        EvidenceStore store = syncStore(directory);
        store.importEvidence("a", "Agent", "new note", new ArrayList<>());
        idleMain();
        assertFalse(store.isImporting());
        assertEquals(Set.of(id), preferences.getStringSet("import_pending", Set.of()));
        assertTrue(Files.exists(interrupted));
        assertEquals("new note", store.get("a").text);

        Files.delete(obstruction);
        EvidenceStore restarted = syncStore(directory);
        assertFalse(preferences.contains("import_pending"));
        assertFalse(Files.exists(interrupted));
        assertEquals("new note", restarted.get("a").text);
    }
}
