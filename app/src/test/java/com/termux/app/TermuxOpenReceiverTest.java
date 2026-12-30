package com.termux.app;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;

import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.settings.properties.TermuxAppSharedProperties;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowApplication;
import org.robolectric.util.ReflectionHelpers;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Locale;
import java.util.Map;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = TestApplication.class)
public class TermuxOpenReceiverTest {

    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    private Map<String, Object> propertiesMap;
    private Object previousAllowExternalApps;
    private boolean hadPreviousAllowExternalApps;

    @Before
    public void setUp() {
        Context context = RuntimeEnvironment.getApplication();
        TermuxAppSharedProperties properties = TermuxAppSharedProperties.init(context);
        Object shared = ReflectionHelpers.getField(properties, "mSharedProperties");
        propertiesMap = ReflectionHelpers.getField(shared, "mMap");
        hadPreviousAllowExternalApps = propertiesMap.containsKey(TermuxConstants.PROP_ALLOW_EXTERNAL_APPS);
        previousAllowExternalApps = propertiesMap.get(TermuxConstants.PROP_ALLOW_EXTERNAL_APPS);
    }

    @After
    public void tearDown() {
        if (propertiesMap != null) {
            if (hadPreviousAllowExternalApps) {
                propertiesMap.put(TermuxConstants.PROP_ALLOW_EXTERNAL_APPS, previousAllowExternalApps);
            } else {
                propertiesMap.remove(TermuxConstants.PROP_ALLOW_EXTERNAL_APPS);
            }
        }
    }

    private TermuxOpenReceiver.ContentProvider createProvider() {
        ProviderInfo info = new ProviderInfo();
        info.authority = TermuxConstants.TERMUX_FILE_SHARE_URI_AUTHORITY;
        return Robolectric.buildContentProvider(TermuxOpenReceiver.ContentProvider.class)
            .create(info)
            .get();
    }

    private static Uri contentUriFor(String filePath) {
        return new Uri.Builder()
            .scheme("content")
            .authority(TermuxConstants.TERMUX_FILE_SHARE_URI_AUTHORITY)
            .path(filePath)
            .build();
    }

    @Test
    public void invalidActionFallsBackToActionViewForUrlsAndFiles() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        ShadowApplication shadowApp = Shadows.shadowOf(RuntimeEnvironment.getApplication());
        TermuxOpenReceiver receiver = new TermuxOpenReceiver();

        Intent urlIntent = new Intent("com.example.BOGUS_ACTION", Uri.parse("https://example.com/docs"));
        receiver.onReceive(context, urlIntent);
        Intent launchedUrl = shadowApp.getNextStartedActivity();
        assertNotNull(launchedUrl);
        assertEquals(Intent.ACTION_VIEW, launchedUrl.getAction());
        assertEquals(Uri.parse("https://example.com/docs"), launchedUrl.getData());

        File localFile = temporary.newFile("note.txt");
        Files.writeString(localFile.toPath(), "hello");
        Intent fileIntent = new Intent("com.example.BOGUS_ACTION", Uri.fromFile(localFile));
        receiver.onReceive(context, fileIntent);
        Intent launchedFile = shadowApp.getNextStartedActivity();
        assertNotNull(launchedFile);
        assertEquals(Intent.ACTION_VIEW, launchedFile.getAction());
        assertEquals("text/plain", launchedFile.getType());
    }

    @Test
    public void fileExtensionFallbackRejectsDotlessNamesAndNormalizesEmptyContentType() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        ShadowApplication shadowApp = Shadows.shadowOf(RuntimeEnvironment.getApplication());
        TermuxOpenReceiver receiver = new TermuxOpenReceiver();

        File dotlessJpg = temporary.newFile("jpg");
        Files.writeString(dotlessJpg.toPath(), "not-a-jpeg");
        receiver.onReceive(context, new Intent(Intent.ACTION_VIEW, Uri.fromFile(dotlessJpg)));
        Intent launchedDotless = shadowApp.getNextStartedActivity();
        assertNotNull(launchedDotless);
        assertEquals("application/octet-stream", launchedDotless.getType());

        File hiddenDotfile = temporary.newFile(".jpg");
        Files.writeString(hiddenDotfile.toPath(), "dotfile");
        receiver.onReceive(context, new Intent(Intent.ACTION_VIEW, Uri.fromFile(hiddenDotfile)));
        Intent launchedHidden = shadowApp.getNextStartedActivity();
        assertNotNull(launchedHidden);
        assertEquals("application/octet-stream", launchedHidden.getType());

        File trailingDot = temporary.newFile("photo.");
        Files.writeString(trailingDot.toPath(), "trailing");
        receiver.onReceive(context, new Intent(Intent.ACTION_VIEW, Uri.fromFile(trailingDot)));
        Intent launchedTrailing = shadowApp.getNextStartedActivity();
        assertNotNull(launchedTrailing);
        assertEquals("application/octet-stream", launchedTrailing.getType());

        File report = temporary.newFile("report.txt");
        Files.writeString(report.toPath(), "body");
        Intent emptyContentType = new Intent(Intent.ACTION_VIEW, Uri.fromFile(report))
            .putExtra("content-type", "");
        receiver.onReceive(context, emptyContentType);
        Intent launchedFallback = shadowApp.getNextStartedActivity();
        assertNotNull(launchedFallback);
        assertEquals("text/plain", launchedFallback.getType());
    }

    @Test
    public void actionSendForNonFileUrlSetsMimeTypeAlongsideExtraText() {
        Context context = RuntimeEnvironment.getApplication();
        ShadowApplication shadowApp = Shadows.shadowOf(RuntimeEnvironment.getApplication());
        TermuxOpenReceiver receiver = new TermuxOpenReceiver();

        receiver.onReceive(context, new Intent(Intent.ACTION_SEND, Uri.parse("https://example.com/share")));
        Intent defaultType = shadowApp.getNextStartedActivity();
        assertNotNull(defaultType);
        assertEquals(Intent.ACTION_SEND, defaultType.getAction());
        assertNull(defaultType.getData());
        assertEquals("https://example.com/share", defaultType.getStringExtra(Intent.EXTRA_TEXT));
        assertEquals("text/plain", defaultType.getType());

        receiver.onReceive(context, new Intent(Intent.ACTION_SEND, Uri.parse("https://example.com/empty"))
            .putExtra("content-type", ""));
        Intent emptyType = shadowApp.getNextStartedActivity();
        assertNotNull(emptyType);
        assertEquals("text/plain", emptyType.getType());

        receiver.onReceive(context, new Intent(Intent.ACTION_SEND, Uri.parse("https://example.com/html"))
            .putExtra("content-type", "text/html"));
        Intent explicitType = shadowApp.getNextStartedActivity();
        assertNotNull(explicitType);
        assertEquals("text/html", explicitType.getType());
    }

    @Test
    public void contentProviderEnforcesAllowedRootsCanonicalizationAndExternalAppsPolicyAcrossAllMethods() throws Exception {
        TermuxOpenReceiver.ContentProvider provider = createProvider();
        File storageRoot = Environment.getExternalStorageDirectory();
        assertTrue(storageRoot.isDirectory() || storageRoot.mkdirs());

        File report = new File(storageRoot, "report.txt");
        File gif = new File(storageRoot, "image.GIF");
        File noExt = new File(storageRoot, "no-extension");
        File outside = temporary.newFile("outside-secret.txt");
        File escapeSymlink = new File(storageRoot, "escape-link.txt");
        File siblingDir = new File(storageRoot.getParentFile(), storageRoot.getName() + "-evil");
        File siblingFile = new File(siblingDir, "secret.txt");
        try {
            Files.writeString(report.toPath(), "hello-content");
            Files.writeString(gif.toPath(), "gif-bytes");
            Files.writeString(noExt.toPath(), "plain");
            Files.writeString(outside.toPath(), "top-secret");
            Files.deleteIfExists(escapeSymlink.toPath());
            Files.createSymbolicLink(escapeSymlink.toPath(), outside.toPath());
            assertTrue(siblingDir.isDirectory() || siblingDir.mkdirs());
            Files.writeString(siblingFile.toPath(), "sibling-secret");

            // External apps disabled: query, getType, and openFile must ALL reject even allowed paths.
            propertiesMap.put(TermuxConstants.PROP_ALLOW_EXTERNAL_APPS, false);
            Uri reportUri = contentUriFor(report.getAbsolutePath());
            assertThrows(IllegalArgumentException.class, () -> provider.query(reportUri, null, null, null, null));
            assertThrows(IllegalArgumentException.class, () -> provider.getType(reportUri));
            assertThrows(IllegalArgumentException.class, () -> provider.openFile(reportUri, "r"));

            // External apps enabled: allowed paths succeed in query, getType, and openFile.
            propertiesMap.put(TermuxConstants.PROP_ALLOW_EXTERNAL_APPS, true);
            assertEquals("text/plain", provider.getType(reportUri));
            assertNull(provider.getType(contentUriFor(noExt.getAbsolutePath())));
            Locale previous = Locale.getDefault();
            try {
                Locale.setDefault(new Locale("tr", "TR"));
                assertEquals("image/gif", provider.getType(contentUriFor(gif.getAbsolutePath())));
            } finally {
                Locale.setDefault(previous);
            }

            try (Cursor cursor = provider.query(reportUri, null, null, null, null)) {
                assertNotNull(cursor);
                assertTrue(cursor.moveToFirst());
                assertEquals("report.txt", cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)));
                assertEquals("hello-content".length(), cursor.getInt(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)));
            }

            try (ParcelFileDescriptor pfd = provider.openFile(reportUri, "r");
                 FileInputStream in = new FileInputStream(pfd.getFileDescriptor())) {
                assertEquals("hello-content", new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }

            // Disallowed paths: root URI, outside file, symlink escaping root, and sibling prefix bypasses.
            Uri[] disallowedUris = {
                Uri.parse("content://com.termux.files/"),
                contentUriFor(outside.getAbsolutePath()),
                contentUriFor(escapeSymlink.getAbsolutePath()),
                contentUriFor(siblingFile.getAbsolutePath()),
                contentUriFor(TermuxConstants.TERMUX_FILES_DIR_PATH + "2/secret.txt")
            };
            for (Uri badUri : disallowedUris) {
                assertThrows("query must reject " + badUri, IllegalArgumentException.class,
                    () -> provider.query(badUri, null, null, null, null));
                assertThrows("getType must reject " + badUri, IllegalArgumentException.class,
                    () -> provider.getType(badUri));
                assertThrows("openFile must reject " + badUri, IllegalArgumentException.class,
                    () -> provider.openFile(badUri, "r"));
            }
        } finally {
            Files.deleteIfExists(escapeSymlink.toPath());
            Files.deleteIfExists(report.toPath());
            Files.deleteIfExists(gif.toPath());
            Files.deleteIfExists(noExt.toPath());
            Files.deleteIfExists(siblingFile.toPath());
            Files.deleteIfExists(siblingDir.toPath());
        }
    }
}
