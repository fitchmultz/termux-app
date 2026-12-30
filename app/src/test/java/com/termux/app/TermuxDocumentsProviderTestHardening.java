package com.termux.app;

import android.app.Application;
import android.content.pm.ProviderInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Point;
import android.provider.DocumentsContract.Document;

import com.termux.filepicker.TermuxDocumentsProvider;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

import java.io.File;
import java.io.FileNotFoundException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;

import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class TermuxDocumentsProviderTestHardening {
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();
    private Path home;
    private TermuxDocumentsProvider provider;

    @Before public void setUp() throws Exception {
        home = temporary.newFolder("home").toPath();
        provider = ReflectionHelpers.callConstructor(TermuxDocumentsProvider.class, ClassParameter.from(File.class, home.toFile()));
        ProviderInfo info = new ProviderInfo();
        info.authority = "com.termux.test.documents";
        info.exported = true;
        info.grantUriPermissions = true;
        info.readPermission = info.writePermission = android.Manifest.permission.MANAGE_DOCUMENTS;
        provider.attachInfo(RuntimeEnvironment.getApplication(), info);
    }

    @Test public void openRejectsNonRegularFilesWithoutAdvertisingThumbnails() throws Exception {
        Path directory = Files.createDirectory(home.resolve("directory.png"));
        Path fifo = home.resolve("pipe.png");
        assertEquals(0, new ProcessBuilder("mkfifo", fifo.toString()).start().waitFor());
        try (var open = FileChannel.open(fifo, READ, WRITE)) {
            assertTrue(open.isOpen());
            for (Path path : new Path[]{directory, fifo}) {
                assertThrows(FileNotFoundException.class, () -> provider.openDocument(path.toString(), "r", null));
                assertThrows(FileNotFoundException.class,
                    () -> provider.openDocumentThumbnail(path.toString(), new Point(32, 32), null));
                assertFalse(advertisesThumbnail(path));
            }
        }
    }

    @Test public void thumbnailDecodesRasterContentAndFitsTheRequestedBounds() throws Exception {
        Path png = home.resolve("large.png");
        Bitmap original = Bitmap.createBitmap(640, 320, Bitmap.Config.ARGB_8888);
        original.eraseColor(android.graphics.Color.RED);
        try (var out = Files.newOutputStream(png)) {
            assertTrue(original.compress(Bitmap.CompressFormat.PNG, 100, out));
        } finally {
            original.recycle();
        }
        assertTrue(advertisesThumbnail(png));
        try (var thumbnail = provider.openDocumentThumbnail(png.toString(), new Point(96, 48), null);
             var data = thumbnail.createInputStream()) {
            Bitmap decoded = BitmapFactory.decodeStream(data);
            assertNotNull(decoded);
            assertEquals(96, decoded.getWidth());
            assertEquals(48, decoded.getHeight());
            assertEquals(android.graphics.Color.RED, decoded.getPixel(0, 0));
            decoded.recycle();
        }

        Path svg = Files.writeString(home.resolve("drawing.svg"), "<svg xmlns=\"http://www.w3.org/2000/svg\"/>");
        Path brokenPng = Files.writeString(home.resolve("broken.png"), "not a bitmap");
        assertFalse(advertisesThumbnail(svg));
        for (Path file : new Path[]{svg, brokenPng})
            assertThrows(FileNotFoundException.class,
                () -> provider.openDocumentThumbnail(file.toString(), new Point(32, 32), null));
    }

    @Test public void collisionSuffixPreservesMimeAndRecursiveDeleteDoesNotFollowLinks() throws Exception {
        Path outside = temporary.newFolder("outside").toPath();
        Path sentinel = Files.writeString(outside.resolve("keep.txt"), "keep");
        Files.createFile(home.resolve("report.pdf"));
        String copy = provider.createDocument(home.toString(), "application/pdf", "report.pdf");
        assertEquals("report (2).pdf", Path.of(copy).getFileName().toString());
        assertEquals("application/pdf", provider.getDocumentType(copy));
        Path outer = Files.createDirectory(home.resolve("outer"));
        Path nested = Files.createDirectory(outer.resolve("nested"));
        Files.createFile(nested.resolve("file"));
        Files.createSymbolicLink(nested.resolve("escape"), outside);
        provider.deleteDocument(outer.toString());
        assertFalse(Files.exists(outer));
        assertEquals("keep", Files.readString(sentinel));
    }

    @Test public void searchDoesNotEnqueueUnboundedEntriesWhenMatchesAreRare() throws Exception {
        Files.createFile(home.resolve("match.txt"));
        Path wide = Files.createDirectory(home.resolve("wide"));
        Path deep = Files.createDirectory(wide.resolve("deep"));
        Files.createFile(deep.resolve("match.txt"));
        for (int index = 0; index < 4100; index++) Files.createFile(wide.resolve("entry-" + index));
        try (var cursor = provider.querySearchDocuments(home.toString(), "match", new String[]{Document.COLUMN_DOCUMENT_ID})) {
            assertEquals(1, cursor.getCount());
            assertTrue(cursor.moveToFirst());
            assertEquals(home.resolve("match.txt").toString(), cursor.getString(0));
        }
    }

    private boolean advertisesThumbnail(Path path) throws Exception {
        try (var cursor = provider.queryDocument(path.toString(), new String[]{Document.COLUMN_FLAGS})) {
            assertTrue(cursor.moveToFirst());
            return (cursor.getInt(0) & Document.FLAG_SUPPORTS_THUMBNAIL) != 0;
        }
    }
}
