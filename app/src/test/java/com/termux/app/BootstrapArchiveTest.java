package com.termux.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.res.AssetManager;
import android.content.res.Resources;
import android.net.Uri;
import android.os.Looper;
import android.view.View;

import com.termux.app.terminal.TestActivities;
import com.termux.shared.file.FileUtils;
import com.termux.shared.termux.file.TermuxFileUtils;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowDialog;
import org.robolectric.util.ReflectionHelpers;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = TestApplication.class)
public class BootstrapArchiveTest {
    @Rule public final TestActivities activities = new TestActivities();
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    @Implements(value = FileUtils.class, isInAndroidSdk = false)
    public static class ExistingPrefix {
        @Implementation protected static boolean directoryFileExists(String path, boolean followLinks) {
            return com.termux.shared.termux.TermuxConstants.TERMUX_PREFIX_DIR_PATH.equals(path);
        }
    }

    @Implements(value = TermuxFileUtils.class, isInAndroidSdk = false)
    public static class PopulatedPrefix {
        @Implementation protected static com.termux.shared.errors.Error isTermuxFilesDirectoryAccessible(
            Context context, boolean create, boolean permissions) { return null; }
        @Implementation protected static boolean isTermuxPrefixDirectoryEmpty() { return false; }
    }

    @Test @Config(shadows = {ExistingPrefix.class, PopulatedPrefix.class})
    public void populatedPrefixCompletesSynchronouslyWithoutAnArchive() {
        Activity activity = activities.build(Activity.class).setup().get();
        boolean[] complete = {false};
        TermuxInstaller.setupBootstrapIfNeeded(activity, () -> complete[0] = true);
        assertTrue(complete[0]);
        assertNull(ShadowDialog.getLatestDialog());
    }

    @Test public void oversizedRecoveryStopsReadingAndDeletesCacheBeforeDigestComparison() {
        InputStream oversized = new InputStream() {
            private int remaining = 256 * 1024 * 1024 + 1;

            @Override public int read() {
                if (remaining-- <= 0) throw new AssertionError("Read past the first excess byte");
                return 0;
            }

            @Override public int read(byte[] bytes, int offset, int length) {
                if (remaining <= 0) throw new AssertionError("Read past the first excess byte");
                int count = Math.min(length, remaining);
                remaining -= count;
                return count;
            }
        };
        IOException error = assertThrows(IOException.class, () ->
            BootstrapArchive.verifiedRecovery(oversized, temporary.getRoot(), "0".repeat(64)));
        assertTrue(error.getMessage().contains("256 MiB"));
        assertArrayEquals(new String[0], temporary.getRoot().list());
    }

    @Test public void fatalBootstrapErrorReleasesJobAndProgressDialog() {
        Activity activity = activities.build(Activity.class).setup().get();
        OutOfMemoryError failure = new OutOfMemoryError("opening bootstrap");
        Context context = new ContextWrapper(activity.getApplication()) {
            @Override public Context getApplicationContext() { return this; }
            @Override public AssetManager getAssets() { throw failure; }
        };
        TermuxInstaller installer = new TermuxInstaller(context);
        ReflectionHelpers.setField(activity.getApplication(), "mBootstrapInstaller", installer);
        TermuxInstaller.BootstrapJob job = installer.new BootstrapJob();
        ReflectionHelpers.setField(installer, "mJob", job);
        installer.attach(activity, () -> fail("Fatal error reported success"));
        android.app.Dialog progress = ShadowDialog.getLatestDialog();
        assertTrue(progress.isShowing());
        job.run(null);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertNull(ReflectionHelpers.getField(installer, "mJob"));
        assertFalse(progress.isShowing());
        AlertDialog dialog = (AlertDialog) ShadowDialog.getLatestDialog();
        assertTrue(dialog.isShowing());
        assertEquals(activity.getString(com.termux.R.string.bootstrap_error_body), Shadows.shadowOf(dialog).getMessage());
        assertEquals(View.VISIBLE, dialog.getButton(AlertDialog.BUTTON_NEUTRAL).getVisibility());
        TermuxInstaller.detachBootstrapObserver(activity);
        assertFalse(dialog.isShowing());
        TermuxInstaller.setupBootstrapIfNeeded(activity, () -> fail("Failure reported success"));
        assertNull(ReflectionHelpers.getField(installer, "mJob"));
        AlertDialog restored = (AlertDialog) ShadowDialog.getLatestDialog();
        assertTrue(restored.isShowing());
        TermuxInstaller.detachBootstrapObserver(activity);
    }

    @Test public void verifiedRecoveryPublishesCompletePrefixAtomically() throws Exception {
        File staging = temporary.newFolder("staging");
        File prefix = new File(temporary.getRoot(), "usr");
        byte[] bytes = zip(fixture("var/service/sshd/run\n"));
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        try (InputStream verified = BootstrapArchive.verifiedRecovery(
                new ByteArrayInputStream(bytes), temporary.getRoot(), digest)) {
            assertFalse(prefix.exists());
            BootstrapArchive.install(verified, staging, prefix);
        }
        assertFalse(staging.exists());
        File link = new File(prefix, "bin/service-link");
        assertEquals("../var/service/sshd/run", Files.readSymbolicLink(link.toPath()).toString());
        assertTrue(link.canExecute());
        assertEquals("not executed by extraction", Files.readString(link.toPath()));
        assertFalse(new File(prefix, "bin/non-executable").canExecute());
        assertEquals("documentation", Files.readString(new File(prefix, "share/doc/readme").toPath()));
    }

    @Implements(value = FileUtils.class, isInAndroidSdk = false)
    public static class NoPrefixWrites {
        @Implementation protected static com.termux.shared.errors.Error deleteFile(String label, String path, boolean ignore) {
            throw new AssertionError("Unverified bootstrap touched " + path);
        }
    }

    private AlertDialog recoveryPrompt(Activity activity, Uri selected) {
        Context thin = new ContextWrapper(RuntimeEnvironment.getApplication()) {
            @Override public Context getApplicationContext() { return this; }
            @Override public AssetManager getAssets() { return Resources.getSystem().getAssets(); }
            @Override public File getExternalFilesDir(String type) { return temporary.getRoot(); }
        };
        TermuxInstaller installer = new TermuxInstaller(thin);
        TermuxInstaller.BootstrapJob job = installer.new BootstrapJob();
        ReflectionHelpers.setField(installer, "mJob", job);
        installer.attach(activity, () -> fail("Recovery unexpectedly completed"));
        job.run(selected);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        AlertDialog dialog = (AlertDialog) ShadowDialog.getLatestDialog();
        assertTrue(dialog.isShowing());
        return dialog;
    }

    @Test @Config(shadows = NoPrefixWrites.class)
    public void missingRecoveryPromptsInsteadOfStartingExtraction() {
        Activity activity = activities.build(Activity.class).setup().get();
        AlertDialog dialog = recoveryPrompt(activity, null);
        String message = Shadows.shadowOf(dialog).getMessage().toString();
        assertTrue(message.contains("termux-fold-bootstrap-aarch64.zip"));
        assertEquals(View.VISIBLE, dialog.getButton(AlertDialog.BUTTON_POSITIVE).getVisibility());
        assertEquals(View.VISIBLE, dialog.getButton(AlertDialog.BUTTON_NEUTRAL).getVisibility());
        dialog.dismiss();
    }

    @Test @Config(shadows = NoPrefixWrites.class)
    public void tamperedLocalAndSelectedArchivesAreRejectedBeforeTouchingStagingOrPrefix() throws Exception {
        File archive = temporary.newFile("bootstrap-aarch64.zip");
        byte[] bytes = zip(fixture("var/service/sshd/run\n"));
        Files.write(archive.toPath(), bytes);
        String actual = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        Activity activity = activities.build(Activity.class).setup().get();
        for (Uri selected : new Uri[] {null, Uri.fromFile(archive)}) {
            AlertDialog dialog = recoveryPrompt(activity, selected);
            String message = Shadows.shadowOf(dialog).getMessage().toString();
            assertTrue(message, message.contains("Expected: " + com.termux.BuildConfig.FOLD_BOOTSTRAP_SHA256.substring(0, 16)));
            assertTrue(message, message.contains("Actual: " + actual.substring(0, 16)));
            dialog.dismiss();
        }
    }

    @Test public void deliversExecutableScriptsAndGitHooksWithoutStartingServicesOrBroadeningFiles() throws Exception {
        File root = temporary.newFolder("staging").getCanonicalFile();
        File marker = new File(root, "started");
        String shell = new File("/system/bin/sh").exists() ? "/system/bin/sh" : "/bin/sh";
        Map<String, String> files = fixture("var/service/sshd/run\nshare/git-core/templates/hooks/fold.sample\n");
        files.put("var/service/sshd/run", "#!" + shell + "\nprintf started > \"$MARKER\"\n");
        files.put("share/git-core/templates/hooks/fold.sample", "#!" + shell + "\nprintf hook-delivered\n");
        Map<File, String> links = BootstrapArchive.extract(new ByteArrayInputStream(zip(files)), root);
        assertEquals("../var/service/sshd/run", links.get(new File(root, "bin/service-link")));
        assertFalse("Extraction must not run services", marker.exists());
        assertTrue(new File(root, "var/service/sshd/down").isFile());
        assertFalse("A bin/ path alone must not grant execute", new File(root, "bin/non-executable").canExecute());
        assertFalse(new File(root, "share/doc/readme").canExecute());
        ProcessBuilder service = new ProcessBuilder(new File(root, "var/service/sshd/run").getPath());
        service.environment().put("MARKER", marker.getPath());
        assertEquals(0, service.start().waitFor());
        assertEquals("started", Files.readString(marker.toPath()));
        assertTrue("Explicit execution must not enable autostart", new File(root, "var/service/sshd/down").isFile());

        File repository = temporary.newFolder("repository");
        ProcessBuilder git = new ProcessBuilder("git", "init", "--quiet", "--template=" +
            new File(root, "share/git-core/templates").getPath(), repository.getPath()).redirectErrorStream(true);
        git.environment().keySet().removeIf(name -> name.startsWith("GIT_"));
        git.environment().put("HOME", temporary.newFolder("home").getPath());
        git.environment().put("GIT_CONFIG_NOSYSTEM", "1");
        git.environment().put("GIT_CONFIG_GLOBAL", "/dev/null");
        Process process = git.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(output, 0, process.waitFor());
        File hook = new File(repository, ".git/hooks/fold.sample");
        Process hookProcess = new ProcessBuilder(hook.getPath()).start();
        assertEquals("hook-delivered", new String(hookProcess.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        assertEquals(0, hookProcess.waitFor());
    }

    @Test public void rejectsMissingOrUnsafeExecutableMetadataBeforeLinksAreInstalled() throws Exception {
        String[][] cases = {{null, "No EXECUTABLES.txt"}, {"../outside\n", "Bootstrap path escapes staging"},
            {"bin/service-link\n", "Invalid executable file"}, {"missing\n", "Invalid executable file"}};
        for (String[] test : cases) {
            Map<String, String> files = fixture(test[0]);
            File root = temporary.newFolder();
            try {
                BootstrapArchive.extract(new ByteArrayInputStream(zip(files)), root);
                fail("Missing/unsafe executable metadata must fail: " + test[0]);
            } catch (IOException expected) {
                assertTrue(expected.getMessage(), expected.getMessage().contains(test[1]));
                assertFalse(new File(root, "bin/service-link").exists());
            }
        }
    }

    @Test public void rejectsSymlinkTargetsEscapingPrefixWhileAllowingIntraPrefixTargets() throws Exception {
        String[] escapingTargets = {
            "../../etc/passwd",
            "/etc/passwd",
            com.termux.shared.termux.TermuxConstants.TERMUX_PREFIX_DIR_PATH + "2/bin/sh",
            com.termux.shared.termux.TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/../home/secret"
        };
        for (String target : escapingTargets) {
            Map<String, String> files = fixture("var/service/sshd/run\n");
            files.put("SYMLINKS.txt", target + "←./bin/escape-link\n");
            File root = temporary.newFolder();
            IOException error = assertThrows(IOException.class, () ->
                BootstrapArchive.extract(new ByteArrayInputStream(zip(files)), root));
            assertTrue(error.getMessage(), error.getMessage().contains("escapes prefix"));
        }

        Map<String, String> valid = fixture("var/service/sshd/run\n");
        String absInsidePrefix = com.termux.shared.termux.TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/bin/non-executable";
        valid.put("SYMLINKS.txt",
            "../var/service/sshd/run←./bin/service-link\n"
                + absInsidePrefix + "←./bin/abs-ok\n"
                + "service-link←./bin/chained-ok\n");
        File root = temporary.newFolder().getCanonicalFile();
        Map<File, String> links = BootstrapArchive.extract(new ByteArrayInputStream(zip(valid)), root);
        assertEquals("../var/service/sshd/run", links.get(new File(root, "bin/service-link")));
        assertEquals(absInsidePrefix, links.get(new File(root, "bin/abs-ok")));
        assertEquals("service-link", links.get(new File(root, "bin/chained-ok")));
    }

    @Test public void rejectsMultiHopSymlinkChainEscapingPrefixAndCycles() throws Exception {
        String prefix = com.termux.shared.termux.TermuxConstants.TERMUX_PREFIX_DIR_PATH;

        // Exact 2-entry absolute symlink chain: bin/a/b/c/link -> prefix root,
        // bin/escape -> prefix/bin/a/b/c/link/../../../../.. (lexically normalized inside prefix,
        // but left-to-right symlink resolution escapes to /).
        Map<String, String> absChain = fixture("var/service/sshd/run\n");
        absChain.put("SYMLINKS.txt",
            prefix + "←./bin/a/b/c/link\n"
                + prefix + "/bin/a/b/c/link/../../../../..←./bin/escape\n");
        File root1 = temporary.newFolder();
        IOException err1 = assertThrows(IOException.class, () ->
            BootstrapArchive.extract(new ByteArrayInputStream(zip(absChain)), root1));
        assertTrue(err1.getMessage(), err1.getMessage().contains("escapes prefix"));

        // 2-entry relative symlink chain escaping prefix after following intermediate symlink.
        Map<String, String> relChain = fixture("var/service/sshd/run\n");
        relChain.put("SYMLINKS.txt",
            "../../../..←./bin/a/b/c/link\n"
                + "a/b/c/link/../../etc/passwd←./bin/escape\n");
        File root2 = temporary.newFolder();
        IOException err2 = assertThrows(IOException.class, () ->
            BootstrapArchive.extract(new ByteArrayInputStream(zip(relChain)), root2));
        assertTrue(err2.getMessage(), err2.getMessage().contains("escapes prefix"));

        // Symlink cycle must be rejected cleanly instead of looping infinitely.
        Map<String, String> cycle = fixture("var/service/sshd/run\n");
        cycle.put("SYMLINKS.txt",
            "loop2←./bin/loop1\n"
                + "loop1←./bin/loop2\n");
        File root3 = temporary.newFolder();
        IOException err3 = assertThrows(IOException.class, () ->
            BootstrapArchive.extract(new ByteArrayInputStream(zip(cycle)), root3));
        assertTrue(err3.getMessage(), err3.getMessage().contains("maximum symlink depth"));
    }

    @Test public void rejectsFileDirectoryAndSymlinkPathCollisionsDuringExtract() throws Exception {
        // Explicit empty directory vs symlink collision
        Map<String, String> dirVsLink = fixture("var/service/sshd/run\n");
        dirVsLink.put("empty-dir/", "");
        dirVsLink.put("SYMLINKS.txt",
            "../var/service/sshd/run←./bin/service-link\n"
                + "var/service/sshd/run←./empty-dir\n");
        File root1 = temporary.newFolder();
        IOException err1 = assertThrows(IOException.class, () ->
            BootstrapArchive.extract(new ByteArrayInputStream(zip(dirVsLink)), root1));
        assertTrue(err1.getMessage(), err1.getMessage().contains("collides with directory"));

        // Implicit directory (from regular file) vs symlink collision
        Map<String, String> implicitDirVsLink = fixture("var/service/sshd/run\n");
        implicitDirVsLink.put("sub/nested", "hello");
        implicitDirVsLink.put("SYMLINKS.txt",
            "../var/service/sshd/run←./bin/service-link\n"
                + "var/service/sshd/run←./sub\n");
        File root2 = temporary.newFolder();
        IOException err2 = assertThrows(IOException.class, () ->
            BootstrapArchive.extract(new ByteArrayInputStream(zip(implicitDirVsLink)), root2));
        assertTrue(err2.getMessage(), err2.getMessage().contains("collides with directory"));

        // Implicit parent directory (from empty nested directory entry) vs symlink collision
        Map<String, String> nestedEmptyDirVsLink = fixture("var/service/sshd/run\n");
        nestedEmptyDirVsLink.put("nested/empty/", "");
        nestedEmptyDirVsLink.put("SYMLINKS.txt",
            "../var/service/sshd/run←./bin/service-link\n"
                + "var/service/sshd/run←./nested\n");
        File root2b = temporary.newFolder();
        IOException err2b = assertThrows(IOException.class, () ->
            BootstrapArchive.extract(new ByteArrayInputStream(zip(nestedEmptyDirVsLink)), root2b));
        assertTrue(err2b.getMessage(), err2b.getMessage().contains("collides with directory"));

        // Directory entry then regular file at same path
        Map<String, String> dirThenFile = fixture("var/service/sshd/run\n");
        dirThenFile.put("collide/", "");
        dirThenFile.put("collide", "regular");
        File root3 = temporary.newFolder();
        IOException err3 = assertThrows(IOException.class, () ->
            BootstrapArchive.extract(new ByteArrayInputStream(zip(dirThenFile)), root3));
        assertTrue(err3.getMessage(), err3.getMessage().contains("collides with directory"));

        // Regular file then directory at same path
        Map<String, String> fileThenDir = fixture("var/service/sshd/run\n");
        fileThenDir.put("collide", "regular");
        fileThenDir.put("collide/child", "inside");
        File root4 = temporary.newFolder();
        IOException err4 = assertThrows(IOException.class, () ->
            BootstrapArchive.extract(new ByteArrayInputStream(zip(fileThenDir)), root4));
        assertTrue(err4.getMessage(), err4.getMessage().contains("collides with regular file"));
    }

    @Test public void failedInstallPreservesExistingPrefixAndCleansUpStaging() throws Exception {
        File staging = temporary.newFolder("staging-fail");
        File prefix = temporary.newFolder("existing-usr");
        File sentinel = new File(prefix, "sentinel.txt");
        Files.writeString(sentinel.toPath(), "keep-me");

        Map<String, String> badArchive = fixture("var/service/sshd/run\n");
        badArchive.put("SYMLINKS.txt", "../../etc/passwd←./bin/evil\n");

        AtomicBoolean beforeMoveCalled = new AtomicBoolean(false);
        assertThrows(IOException.class, () -> BootstrapArchive.install(
            new ByteArrayInputStream(zip(badArchive)), staging, prefix, () -> beforeMoveCalled.set(true)));

        assertFalse("Prefix deletion callback must not run on failed extraction", beforeMoveCalled.get());
        assertTrue("Existing prefix must remain intact", sentinel.isFile());
        assertEquals("keep-me", Files.readString(sentinel.toPath()));
        assertFalse("Staging must be cleaned up in finally", staging.exists());
    }

    @Test public void successfulInstallCompletesStagingSymlinksBeforeRunningPrefixDeletionCallback() throws Exception {
        File staging = temporary.newFolder("staging-ok");
        File prefix = temporary.newFolder("old-usr");
        Files.writeString(new File(prefix, "old.txt").toPath(), "old");

        byte[] bytes = zip(fixture("var/service/sshd/run\n"));
        AtomicBoolean stagingReadyAtCallback = new AtomicBoolean(false);
        BootstrapArchive.install(new ByteArrayInputStream(bytes), staging, prefix, () -> {
            File stagedLink = new File(staging, "bin/service-link");
            stagingReadyAtCallback.set(Files.isSymbolicLink(stagedLink.toPath()));
            BootstrapArchive.deleteRecursively(prefix.toPath());
        });

        assertTrue("Symlinks must already exist in staging before old prefix is deleted", stagingReadyAtCallback.get());
        assertFalse(staging.exists());
        assertFalse(new File(prefix, "old.txt").exists());
        assertTrue(Files.isSymbolicLink(new File(prefix, "bin/service-link").toPath()));
    }

    @Test public void verifiedRecoveryCleansStaleBootstrapTempFilesBeforeCopying() throws Exception {
        File cache = temporary.newFolder("recovery-cache");
        File stale1 = new File(cache, "bootstrap-11111.zip");
        File stale2 = new File(cache, "bootstrap-22222.zip");
        File unrelated = new File(cache, "other.zip");
        File dirNamedLikeZip = new File(cache, "bootstrap-dir.zip");
        Files.writeString(stale1.toPath(), "stale-1");
        Files.writeString(stale2.toPath(), "stale-2");
        Files.writeString(unrelated.toPath(), "keep");
        assertTrue(dirNamedLikeZip.mkdir());

        byte[] bytes = zip(fixture("var/service/sshd/run\n"));
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        try (InputStream stream = BootstrapArchive.verifiedRecovery(new ByteArrayInputStream(bytes), cache, digest)) {
            assertArrayEquals(bytes, stream.readAllBytes());
        }

        assertFalse("Stale temp file 1 must be removed", stale1.exists());
        assertFalse("Stale temp file 2 must be removed", stale2.exists());
        assertTrue("Unrelated cache file must remain", unrelated.isFile());
        assertTrue("Directory matching glob must not be deleted", dirNamedLikeZip.isDirectory());
    }

    private static Map<String, String> fixture(String executable) {
        Map<String, String> files = new LinkedHashMap<>();
        if (executable != null) files.put("EXECUTABLES.txt", executable);
        files.put("SYMLINKS.txt", "../var/service/sshd/run←./bin/service-link\n");
        files.put("var/service/sshd/run", "not executed by extraction");
        files.put("var/service/sshd/down", "");
        files.put("bin/non-executable", "not executable");
        files.put("share/doc/readme", "documentation");
        return files;
    }

    private static byte[] zip(Map<String, String> files) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (Map.Entry<String, String> file : files.entrySet()) {
                ZipEntry entry = new ZipEntry(file.getKey());
                zip.putNextEntry(entry);
                if (!entry.isDirectory()) {
                    zip.write(file.getValue().getBytes(StandardCharsets.UTF_8));
                }
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }
}
