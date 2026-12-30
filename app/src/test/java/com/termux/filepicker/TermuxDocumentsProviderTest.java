package com.termux.filepicker;

import android.app.Application;
import android.provider.DocumentsContract.Document;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.FileNotFoundException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class)
public class TermuxDocumentsProviderTest {
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();
    private Path home;
    private Path adjacent;
    private TermuxDocumentsProvider provider;

    @Before public void setUp() throws Exception {
        home = temporary.newFolder("home").toPath();
        adjacent = temporary.newFolder("home-other").toPath();
        provider = new TermuxDocumentsProvider(home.toFile());
    }

    @Test public void childAncestryUsesCanonicalComponentBoundaries() throws Exception {
        Path parent = Files.createDirectory(home.resolve("parent"));
        Path child = Files.createFile(parent.resolve("child"));
        Path prefixSibling = Files.createFile(home.resolve("parent-other"));
        Path external = Files.createFile(adjacent.resolve("child"));
        Path alias = Files.createSymbolicLink(home.resolve("alias"), parent);
        assertTrue(provider.isChildDocument(home.toString(), child.toString()));
        assertTrue(provider.isChildDocument(alias.toString(), child.toString()));
        assertFalse(provider.isChildDocument(parent.toString(), prefixSibling.toString()));
        assertFalse(provider.isChildDocument(home.toString(), external.toString()));
        assertTrue(provider.isChildDocument(home.toString(), home.toString()));
        assertFalse(provider.isChildDocument(home.toString(), parent.resolve("../parent/child").toString()));
        assertFalse(provider.isChildDocument(home.toString(), null));
        assertFalse(provider.isChildDocument(null, child.toString()));
    }

    @Test public void treeGrantRequiresBothTheNamedEntryAndItsTargetToBeInside() throws Exception {
        Path shared = Files.createDirectory(home.resolve("shared"));
        Path other = Files.createDirectory(home.resolve("other"));
        Path sharedFile = Files.createFile(shared.resolve("note.txt"));
        Path otherFile = Files.createFile(other.resolve("note.txt"));
        Path outsideLink = Files.createSymbolicLink(other.resolve("link"), sharedFile);
        Path insideLink = Files.createSymbolicLink(shared.resolve("link"), otherFile);
        Path localLink = Files.createSymbolicLink(shared.resolve("local"), sharedFile);
        Path scopeLink = Files.createSymbolicLink(shared.resolve("scope"), shared);

        assertFalse(provider.isChildDocument(shared.toString(), outsideLink.toString()));
        assertFalse(provider.isChildDocument(shared.toString(), insideLink.toString()));
        assertTrue(provider.isChildDocument(shared.toString(), localLink.toString()));
        assertTrue(provider.isChildDocument(shared.toString(), scopeLink.toString()));
        assertTrue(provider.isChildDocument(home.toString(), outsideLink.toString()));
    }

    @Test public void everyDocumentOperationRejectsOutOfRootPathsAndHomeCannotBeDeleted() throws Exception {
        Path external = Files.writeString(adjacent.resolve("note.txt"), "outside");
        Path link = Files.createSymbolicLink(home.resolve("linked"), adjacent);
        for (Path candidate : new Path[]{external, link.resolve("note.txt")}) {
            String id = candidate.toString();
            assertThrows(FileNotFoundException.class, () -> provider.queryDocument(id, null));
            assertThrows(FileNotFoundException.class, () -> provider.openDocument(id, "r", null));
            assertThrows(FileNotFoundException.class, () -> provider.openDocumentThumbnail(id, null, null));
            assertThrows(FileNotFoundException.class, () -> provider.getDocumentType(id));
            assertThrows(FileNotFoundException.class, () -> provider.deleteDocument(id));
        }
        assertThrows(FileNotFoundException.class, () -> provider.queryChildDocuments(link.toString(), null, (String) null));
        assertThrows(FileNotFoundException.class, () -> provider.createDocument(link.toString(), "text/plain", "child"));
        try (var cursor = provider.queryChildDocuments(home.toString(), null, (String) null)) {
            assertEquals(0, cursor.getCount());
        }
        try (var cursor = provider.queryDocument(home.toString(), new String[]{Document.COLUMN_FLAGS})) {
            assertTrue(cursor.moveToFirst());
            assertEquals(0, cursor.getInt(0) & Document.FLAG_SUPPORTS_DELETE);
        }
        Files.delete(link);
        assertThrows(FileNotFoundException.class, () -> provider.deleteDocument(home.toString()));
        assertTrue(Files.isDirectory(home));
        assertEquals("outside", Files.readString(external));
    }

    @Test public void createRejectsInvalidNamesAndNeverFollowsExistingLinks() throws Exception {
        for (String name : new String[]{null, "", ".", "..", "dir/file", "dir\\file", "bad\0name"}) {
            assertThrows(FileNotFoundException.class,
                () -> provider.createDocument(home.toString(), "text/plain", name));
        }
        Path folder = Files.createDirectory(home.resolve("folder"));
        Path alias = Files.createSymbolicLink(home.resolve("alias"), folder);
        Path dangling = adjacent.resolve("missing");
        Files.createSymbolicLink(folder.resolve("note"), dangling);

        String id = provider.createDocument(alias.toString(), "text/plain", "note");
        assertEquals(folder.toRealPath().resolve("note (2)").toString(), id);
        assertTrue(Files.isRegularFile(Path.of(id)));
        assertFalse(Files.exists(dangling));
        assertTrue(Files.isDirectory(Path.of(provider.createDocument(alias.toString(), Document.MIME_TYPE_DIR, "dir"))));
        assertThrows(FileNotFoundException.class, () -> provider.queryChildDocuments(id, null, (String) null));
    }

    @Test public void listingAndDeletingAnInternalAliasKeepsTheTarget() throws Exception {
        Path file = Files.writeString(home.resolve("note"), "keep this");
        Path alias = Files.createSymbolicLink(home.resolve("alias.txt"), file);
        try (var cursor = provider.queryDocument(alias.toString(),
                new String[]{Document.COLUMN_DISPLAY_NAME, Document.COLUMN_FLAGS})) {
            assertTrue(cursor.moveToFirst());
            assertEquals("alias.txt", cursor.getString(0));
            assertNotEquals(0, cursor.getInt(1) & Document.FLAG_SUPPORTS_DELETE);
        }
        provider.deleteDocument(alias.toString());
        assertFalse(Files.isSymbolicLink(alias));
        assertEquals("keep this", Files.readString(file));
    }

    @Test public void searchVisitsCyclesOnceAndIgnoresEscapesAndUnresolvableLinks() throws Exception {
        Path dir = Files.createDirectory(home.resolve("subdir"));
        Path file = Files.createFile(dir.resolve("note.txt"));
        Files.createFile(adjacent.resolve("outside-note.txt"));
        Files.createSymbolicLink(home.resolve("linked"), adjacent);
        Files.createSymbolicLink(dir.resolve("loop"), home);
        Files.createSymbolicLink(dir.resolve("broken"), Path.of("broken"));
        try (var cursor = provider.querySearchDocuments(home.toString(), "NOTE",
                new String[]{Document.COLUMN_DOCUMENT_ID})) {
            assertEquals(1, cursor.getCount());
            assertTrue(cursor.moveToFirst());
            assertEquals(file.toString(), cursor.getString(0));
        }
    }
}
