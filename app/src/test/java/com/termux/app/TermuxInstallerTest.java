package com.termux.app;

import android.content.Context;
import android.content.ContextWrapper;
import android.os.Environment;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = TestApplication.class)
public class TermuxInstallerTest {

    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void readBootstrapStateResolvesSymlinkedPrefixTargetsForEmptiness() throws Exception {
        File emptyTarget = temporary.newFolder("empty-target");
        Path emptyLink = temporary.getRoot().toPath().resolve("prefix-empty-link");
        Files.createSymbolicLink(emptyLink, emptyTarget.toPath());
        assertEquals(TermuxInstaller.BootstrapState.EMPTY_PREFIX,
            TermuxInstaller.readBootstrapState(emptyLink.toString()));
        assertFalse(TermuxInstaller.isBootstrapInstalled(emptyLink.toString()));

        // Only ignored prefix entries (tmp/ and etc/termux/termux.env) still classify as EMPTY_PREFIX.
        File ignoredOnlyTarget = temporary.newFolder("ignored-only-target");
        assertTrue(new File(ignoredOnlyTarget, "tmp").mkdirs());
        File envDir = new File(ignoredOnlyTarget, "etc/termux");
        assertTrue(envDir.mkdirs());
        Files.writeString(new File(envDir, "termux.env").toPath(), "HOME=/tmp\n");
        Path ignoredLink = temporary.getRoot().toPath().resolve("prefix-ignored-link");
        Files.createSymbolicLink(ignoredLink, ignoredOnlyTarget.toPath());
        assertEquals(TermuxInstaller.BootstrapState.EMPTY_PREFIX,
            TermuxInstaller.readBootstrapState(ignoredLink.toString()));
        assertFalse(TermuxInstaller.isBootstrapInstalled(ignoredLink.toString()));

        // Non-empty symlink target classifies as INSTALLED.
        File populatedTarget = temporary.newFolder("populated-target");
        File binDir = new File(populatedTarget, "bin");
        assertTrue(binDir.mkdirs());
        Files.writeString(new File(binDir, "sh").toPath(), "#!/bin/sh\n");
        Path populatedLink = temporary.getRoot().toPath().resolve("prefix-populated-link");
        Files.createSymbolicLink(populatedLink, populatedTarget.toPath());
        assertEquals(TermuxInstaller.BootstrapState.INSTALLED,
            TermuxInstaller.readBootstrapState(populatedLink.toString()));
        assertTrue(TermuxInstaller.isBootstrapInstalled(populatedLink.toString()));

        // Broken symlink classifies as PATH_NOT_DIRECTORY.
        Path brokenLink = temporary.getRoot().toPath().resolve("prefix-broken-link");
        Files.createSymbolicLink(brokenLink, temporary.getRoot().toPath().resolve("does-not-exist"));
        assertEquals(TermuxInstaller.BootstrapState.PATH_NOT_DIRECTORY,
            TermuxInstaller.readBootstrapState(brokenLink.toString()));
        assertFalse(TermuxInstaller.isBootstrapInstalled(brokenLink.toString()));

        // Missing path classifies as MISSING.
        assertEquals(TermuxInstaller.BootstrapState.MISSING,
            TermuxInstaller.readBootstrapState(new File(temporary.getRoot(), "missing-prefix").getAbsolutePath()));
    }

    @Test
    public void setupStorageSymlinksBuildsInSiblingStagingAndReplacesWithoutFollowingOldSymlinks() throws Exception {
        File homeDir = temporary.newFolder("home");
        File storageDir = new File(homeDir, "storage");
        File extDataDir = temporary.newFolder("ext-data-0");
        File mediaDir = temporary.newFolder("media-0");
        File existingTargetDir = temporary.newFolder("user-dcim");
        File userPhoto = new File(existingTargetDir, "vacation.jpg");
        Files.writeString(userPhoto.toPath(), "precious-photo");

        Context appContext = new ContextWrapper(RuntimeEnvironment.getApplication()) {
            @Override public Context getApplicationContext() { return this; }
            @Override public File[] getExternalFilesDirs(String type) { return new File[]{extDataDir}; }
            @Override public File[] getExternalMediaDirs() { return new File[]{mediaDir}; }
        };

        // Pre-populate an existing ~/storage containing a symlink to user data.
        assertTrue(storageDir.mkdirs());
        Files.createSymbolicLink(new File(storageDir, "old-link").toPath(), existingTargetDir.toPath());

        TermuxInstaller.setupStorageSymlinks(appContext, storageDir, Runnable::run);

        assertTrue(storageDir.isDirectory());
        assertFalse("Old symlink must be replaced", Files.exists(new File(storageDir, "old-link").toPath()));
        assertTrue("Target directory contents must never be touched during backup cleanup", userPhoto.isFile());
        assertEquals("precious-photo", Files.readString(userPhoto.toPath()));

        assertEquals(Environment.getExternalStorageDirectory().toPath(),
            Files.readSymbolicLink(new File(storageDir, "shared").toPath()));
        assertEquals(extDataDir.toPath(),
            Files.readSymbolicLink(new File(storageDir, "external-0").toPath()));
        assertEquals(mediaDir.toPath(),
            Files.readSymbolicLink(new File(storageDir, "media-0").toPath()));

        String[] homeEntries = homeDir.list();
        assertArrayEquals("No leftover temp or backup sibling directories", new String[]{"storage"}, homeEntries);
    }

    @Test
    public void setupStorageSymlinksCleansStagingAndPreservesExistingStorageOnFailure() throws Exception {
        File homeDir = temporary.newFolder("home-fail");
        File storageDir = new File(homeDir, "storage");
        File existingTarget = temporary.newFolder("existing-target");
        assertTrue(storageDir.mkdirs());
        Files.createSymbolicLink(new File(storageDir, "preserved").toPath(), existingTarget.toPath());

        Context failingAppContext = new ContextWrapper(RuntimeEnvironment.getApplication()) {
            @Override public Context getApplicationContext() { return this; }
            @Override public File[] getExternalFilesDirs(String type) {
                throw new RuntimeException("Simulated external storage failure");
            }
        };

        TermuxInstaller.setupStorageSymlinks(failingAppContext, storageDir, Runnable::run);

        assertTrue("Existing storage must remain intact on failure",
            Files.isSymbolicLink(new File(storageDir, "preserved").toPath()));
        String[] homeEntries = homeDir.list();
        assertArrayEquals("Failed staging directory must be cleaned up", new String[]{"storage"}, homeEntries);
    }

    @Test
    public void setupStorageSymlinksSerializesOnDedicatedSingleThreadDaemonExecutor() throws Exception {
        File homeDir = temporary.newFolder("home-serial");
        File storageDir = new File(homeDir, "storage");
        File extDataDir = temporary.newFolder("ext-serial-0");
        File mediaDir = temporary.newFolder("media-serial-0");

        Executor storageExecutor = ReflectionHelpers.getStaticField(TermuxInstaller.class, "sStorageExecutor");
        AtomicBoolean sawNonDaemonOrWrongName = new AtomicBoolean(false);
        AtomicReference<Thread> workerThread = new AtomicReference<>();

        Context appContext = new ContextWrapper(RuntimeEnvironment.getApplication()) {
            @Override public Context getApplicationContext() { return this; }
            @Override public File[] getExternalFilesDirs(String type) {
                Thread current = Thread.currentThread();
                workerThread.set(current);
                if (!current.isDaemon() || !"TermuxStorageSetup".equals(current.getName())) {
                    sawNonDaemonOrWrongName.set(true);
                }
                return new File[]{extDataDir};
            }
            @Override public File[] getExternalMediaDirs() { return new File[]{mediaDir}; }
        };

        TermuxInstaller.setupStorageSymlinks(appContext, storageDir, storageExecutor);
        TermuxInstaller.setupStorageSymlinks(appContext, storageDir, storageExecutor);

        CountDownLatch drained = new CountDownLatch(1);
        storageExecutor.execute(drained::countDown);
        assertTrue("Storage executor did not drain in time", drained.await(5, TimeUnit.SECONDS));

        assertNotNull(workerThread.get());
        assertFalse("Worker must run on TermuxStorageSetup daemon thread", sawNonDaemonOrWrongName.get());
        assertTrue(Files.isSymbolicLink(new File(storageDir, "shared").toPath()));
        assertTrue(Files.isSymbolicLink(new File(storageDir, "external-0").toPath()));
        assertArrayEquals(new String[]{"storage"}, homeDir.list());
    }

    @Test
    public void setupStorageSymlinksCapturesApplicationContextAndDoesNotRetainActivityContext() throws Exception {
        File homeDir = temporary.newFolder("home-ctx");
        File storageDir = new File(homeDir, "storage");
        File extDataDir = temporary.newFolder("ext-ctx-0");
        File mediaDir = temporary.newFolder("media-ctx-0");

        Context appContext = new ContextWrapper(RuntimeEnvironment.getApplication()) {
            @Override public Context getApplicationContext() { return this; }
            @Override public File[] getExternalFilesDirs(String type) { return new File[]{extDataDir}; }
            @Override public File[] getExternalMediaDirs() { return new File[]{mediaDir}; }
        };

        Context activityLikeContext = new ContextWrapper(appContext) {
            @Override public Context getApplicationContext() { return appContext; }
            @Override public File[] getExternalFilesDirs(String type) {
                throw new AssertionError("Background worker retained Activity context");
            }
            @Override public File[] getExternalMediaDirs() {
                throw new AssertionError("Background worker retained Activity context");
            }
        };

        List<Runnable> queued = new ArrayList<>();
        TermuxInstaller.setupStorageSymlinks(activityLikeContext, storageDir, queued::add);
        assertEquals(1, queued.size());

        Runnable task = queued.get(0);
        for (Field field : task.getClass().getDeclaredFields()) {
            field.setAccessible(true);
            Object captured = field.get(task);
            assertNotSame("Queued task must not retain caller Activity context", activityLikeContext, captured);
        }

        task.run();
        assertTrue(Files.isSymbolicLink(new File(storageDir, "external-0").toPath()));
    }

    @Test
    public void setupStorageSymlinksPreservesBackupWhenBothSwapAndRollbackFail() throws Exception {
        File homeDir = temporary.newFolder("home-rollback-fail");
        File storageDir = new File(homeDir, "storage");
        File existingTarget = temporary.newFolder("preserved-target");
        File extDataDir = temporary.newFolder("ext-rollback-0");
        File mediaDir = temporary.newFolder("media-rollback-0");
        assertTrue(storageDir.mkdirs());
        Files.createSymbolicLink(new File(storageDir, "preserved").toPath(), existingTarget.toPath());

        Context appContext = new ContextWrapper(RuntimeEnvironment.getApplication()) {
            @Override public Context getApplicationContext() { return this; }
            @Override public File[] getExternalFilesDirs(String type) { return new File[]{extDataDir}; }
            @Override public File[] getExternalMediaDirs() { return new File[]{mediaDir}; }
        };

        AtomicInteger moveCalls = new AtomicInteger();
        AtomicReference<Path> capturedBackup = new AtomicReference<>();
        TermuxInstaller.PathMover failingSwapAndRollback = (source, target) -> {
            int call = moveCalls.incrementAndGet();
            if (call == 1) {
                capturedBackup.set(target);
                Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
            } else if (call == 2) {
                throw new IOException("Simulated swap failure");
            } else {
                throw new IOException("Simulated rollback failure");
            }
        };

        TermuxInstaller.setupStorageSymlinks(appContext, storageDir, Runnable::run, failingSwapAndRollback);

        assertEquals(3, moveCalls.get());
        Path backupPath = capturedBackup.get();
        assertNotNull("Backup path must have been created", backupPath);
        assertTrue("Backup directory must be preserved when rollback fails", Files.isDirectory(backupPath));
        assertTrue("Original storage symlink must survive inside preserved backup",
            Files.isSymbolicLink(backupPath.resolve("preserved")));
        assertEquals(existingTarget.toPath(), Files.readSymbolicLink(backupPath.resolve("preserved")));
        String[] remaining = homeDir.list();
        assertArrayEquals("Failed staging must be cleaned up while backup remains",
            new String[]{backupPath.getFileName().toString()}, remaining);
    }
}
