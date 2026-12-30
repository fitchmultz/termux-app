package com.termux.shared.termux.file;

import android.app.Application;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.os.Environment;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.errors.Error;
import com.termux.shared.file.FilePublicationTest;
import com.termux.shared.file.FileUtils;
import com.termux.shared.file.FileUtilsErrno;
import com.termux.shared.shell.command.ExecutionCommand;
import com.termux.shared.shell.command.environment.IShellEnvironment;
import com.termux.shared.shell.command.runner.app.AppShell;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.TermuxUtils;

import org.junit.Before;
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
import org.robolectric.shadows.ShadowPackageManager;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = {
    TermuxFileAndUtilsHardeningTest.ShadowAppShell.class,
    TermuxFileAndUtilsHardeningTest.ShadowTermuxFilesAccessibility.class,
    FilePublicationTest.HostStat.class
})
public class TermuxFileAndUtilsHardeningTest {

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    @Before
    public void setUp() {
        ShadowAppShell.lastCommand = null;
        ShadowAppShell.fakeStdout = "ok\n";
        ShadowTermuxFilesAccessibility.reset();
    }

    // --- R12-6: Literal prefix expansion without mangling ~user or regex metachars ---

    @Test
    public void r12_6_getExpandedTermuxPathUsesLiteralPrefixes() {
        assertNull(TermuxFileUtils.getExpandedTermuxPath(null));
        assertEquals("", TermuxFileUtils.getExpandedTermuxPath(""));

        // Bare and prefixed ~
        assertEquals(TermuxConstants.TERMUX_HOME_DIR_PATH, TermuxFileUtils.getExpandedTermuxPath("~"));
        assertEquals(TermuxConstants.TERMUX_HOME_DIR_PATH, TermuxFileUtils.getExpandedTermuxPath("~/"));
        assertEquals(TermuxConstants.TERMUX_HOME_DIR_PATH + "/projects/app",
            TermuxFileUtils.getExpandedTermuxPath("~/projects/app"));

        // ~user must not be mangled
        assertEquals("~user", TermuxFileUtils.getExpandedTermuxPath("~user"));
        assertEquals("~user/docs", TermuxFileUtils.getExpandedTermuxPath("~user/docs"));

        // Bare and prefixed $PREFIX
        assertEquals(TermuxConstants.TERMUX_PREFIX_DIR_PATH, TermuxFileUtils.getExpandedTermuxPath("$PREFIX"));
        assertEquals(TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/bin/sh",
            TermuxFileUtils.getExpandedTermuxPath("$PREFIX/bin/sh"));
        assertEquals("$PREFIX2/bin", TermuxFileUtils.getExpandedTermuxPath("$PREFIX2/bin"));

        // Literal $ and \ inside path must not be treated as regex backreferences
        assertEquals(TermuxConstants.TERMUX_HOME_DIR_PATH + "/dir/$1\\tail",
            TermuxFileUtils.getExpandedTermuxPath("~/dir/$1\\tail"));
    }

    // --- R12-7: Canonicalized matching & exact roots for allowed working directories ---

    @Test
    public void r12_7_allowedWorkingDirectoryParentCanonicalizesAndMatchesExactRoots() throws IOException {
        // Exact ~/storage must resolve to TERMUX_FILES_DIR_PATH so FileUtils.isPathInDirPath succeeds
        // and validateDirectoryFileExistenceAndPermissions can create ~/storage if absent.
        String storageRootParent = TermuxFileUtils.getMatchedAllowedTermuxWorkingDirectoryParentPathForPath("~/storage");
        assertEquals(TermuxConstants.TERMUX_FILES_DIR_PATH, storageRootParent);
        assertEquals(TermuxConstants.TERMUX_FILES_DIR_PATH,
            TermuxFileUtils.getMatchedAllowedTermuxWorkingDirectoryParentPathForPath(
                TermuxConstants.TERMUX_STORAGE_HOME_DIR_PATH));
        assertTrue("Exact ~/storage must be strictly inside its matched parent for mkdirs to succeed",
            FileUtils.isPathInDirPath(TermuxConstants.TERMUX_STORAGE_HOME_DIR_PATH, storageRootParent, false));

        // Strict children under ~/storage resolve to TERMUX_STORAGE_HOME_DIR_PATH
        String storageChildParent = TermuxFileUtils.getMatchedAllowedTermuxWorkingDirectoryParentPathForPath("~/storage/shared");
        assertEquals(TermuxConstants.TERMUX_STORAGE_HOME_DIR_PATH, storageChildParent);
        assertTrue("Child under ~/storage must be strictly inside TERMUX_STORAGE_HOME_DIR_PATH",
            FileUtils.isPathInDirPath(TermuxConstants.TERMUX_STORAGE_HOME_DIR_PATH + "/shared", storageChildParent, false));

        // Exact /sdcard root and subpath
        String sdcardMatch = TermuxFileUtils.getMatchedAllowedTermuxWorkingDirectoryParentPathForPath("/sdcard");
        String sdcardSubMatch = TermuxFileUtils.getMatchedAllowedTermuxWorkingDirectoryParentPathForPath("/sdcard/Download");
        assertEquals(sdcardMatch, sdcardSubMatch);
        assertFalse("/sdcard must not fall back to TERMUX_FILES_DIR_PATH",
            TermuxConstants.TERMUX_FILES_DIR_PATH.equals(sdcardMatch));

        // Parent traversal and lookalike sibling prefixes must never match allowed storage roots
        assertEquals(TermuxConstants.TERMUX_FILES_DIR_PATH,
            TermuxFileUtils.getMatchedAllowedTermuxWorkingDirectoryParentPathForPath("/sdcard/../etc"));
        assertEquals(TermuxConstants.TERMUX_FILES_DIR_PATH,
            TermuxFileUtils.getMatchedAllowedTermuxWorkingDirectoryParentPathForPath("~/storage/../.termux"));
        assertEquals(TermuxConstants.TERMUX_FILES_DIR_PATH,
            TermuxFileUtils.getMatchedAllowedTermuxWorkingDirectoryParentPathForPath("~/storage-evil"));
        assertEquals(TermuxConstants.TERMUX_FILES_DIR_PATH,
            TermuxFileUtils.getMatchedAllowedTermuxWorkingDirectoryParentPathForPath("/sdcard2/foo"));
        String filesEvilPath = TermuxConstants.TERMUX_FILES_DIR_PATH + "-evil";
        String filesEvilParent = TermuxFileUtils.getMatchedAllowedTermuxWorkingDirectoryParentPathForPath(filesEvilPath);
        assertFalse("Sibling lookalike /data/data/com.termux/files-evil must not be in TERMUX_FILES_DIR_PATH",
            FileUtils.isPathInDirPath(filesEvilPath, filesEvilParent, false));

        // Direct validateDirectoryFileExistenceAndPermissions with createDirectoryIfMissing=true:
        // creates absent directory inside an allowed root, refuses absent lookalike sibling outside allowed roots.
        File extRoot = Environment.getExternalStorageDirectory();
        assertNotNull(extRoot);
        assertTrue(extRoot.isDirectory() || extRoot.mkdirs());
        File allowedAbsentDir = new File(extRoot, "r12_7_created_child_" + System.nanoTime());
        assertFalse(allowedAbsentDir.exists());
        try {
            Error createErr = TermuxFileUtils.validateDirectoryFileExistenceAndPermissions(
                "working", allowedAbsentDir.getAbsolutePath() + "/sub/..", true, false, false, false, false);
            assertNull("Absent dir under allowed external storage root must be created: " + createErr, createErr);
            assertTrue("Directory under allowed root must exist after mkdirs", allowedAbsentDir.isDirectory());
        } finally {
            allowedAbsentDir.delete();
        }

        File evilSiblingDir = new File(extRoot.getParentFile(), extRoot.getName() + "-evil-" + System.nanoTime());
        assertFalse(evilSiblingDir.exists());
        try {
            Error evilErr = TermuxFileUtils.validateDirectoryFileExistenceAndPermissions(
                "working", evilSiblingDir.getAbsolutePath(), true, false, false, false, false);
            assertNotNull("Absent lookalike sibling outside allowed root must fail", evilErr);
            assertTrue("Expected ERRNO_FILE_NOT_FOUND_AT_PATH, got " + evilErr,
                FileUtilsErrno.ERRNO_FILE_NOT_FOUND_AT_PATH.equalsErrorTypeAndCode(evilErr));
            assertFalse("Lookalike sibling outside allowed root must NOT be created", evilSiblingDir.exists());
        } finally {
            evilSiblingDir.delete();
        }

        // validateDirectoryFileExistenceAndPermissions handles .. paths consistently and preserves empty-path error
        File sub = tempFolder.newFolder("a", "b");
        String dottedPath = sub.getAbsolutePath() + "/../b";
        Error err = TermuxFileUtils.validateDirectoryFileExistenceAndPermissions(
            "test", dottedPath, false, false, false, false, false);
        assertNull("Canonicalized existing directory should validate cleanly: " + err, err);

        Error emptyErr = TermuxFileUtils.validateDirectoryFileExistenceAndPermissions(
            "test", "", false, false, false, false, false);
        assertNotNull("Empty path must still return an error", emptyErr);
    }

    // --- R12-8: Stat script removes non-existent /data/user/com.termux/files and fixes heading ---

    @Test
    public void r12_8_termuxFilesStatMarkdownRemovesBrokenPathAndPrefixMislabel() {
        Application app = RuntimeEnvironment.getApplication();
        Context ctx = createMultiPackageContext(app, TermuxConstants.TERMUX_PACKAGE_NAME);

        String markdown = TermuxFileUtils.getTermuxFilesStatMarkdownString(ctx);
        assertNotNull(markdown);
        assertNotNull(ShadowAppShell.lastCommand);
        String script = ShadowAppShell.lastCommand.stdin;
        assertNotNull(script);

        assertFalse("Broken /data/user/com.termux/files path must be removed",
            script.contains("'/data/user/" + TermuxConstants.TERMUX_PACKAGE_NAME + "/files'"));
        assertTrue("Valid /data/user/0/com.termux/files path must remain",
            script.contains("'/data/user/0/" + TermuxConstants.TERMUX_PACKAGE_NAME + "/files'"));
        assertTrue("Heading should be TERMUX_REQUIRED_FILES_DIR_PATH",
            markdown.contains("TERMUX_REQUIRED_FILES_DIR_PATH"));
        assertFalse("Heading must not mislabel files dir as ($PREFIX)",
            markdown.contains("TERMUX_REQUIRED_FILES_DIR_PATH ($PREFIX)"));
    }

    // --- R12-18: TermuxUtils package resolution, separator, read-only inner info, UTF-8 APT script ---

    @Test
    public void r12_18_appInfoModesResolveTermuxContextWithoutDuplicatingApiAndKeepSeparator() {
        Application app = RuntimeEnvironment.getApplication();
        installPackage(app, TermuxConstants.TERMUX_PACKAGE_NAME, "Termux");
        installPackage(app, TermuxConstants.TERMUX_API_PACKAGE_NAME, "Termux:API");

        Context apiContext = createMultiPackageContext(app, TermuxConstants.TERMUX_API_PACKAGE_NAME);

        String allPackages = TermuxUtils.getAppInfoMarkdownString(
            apiContext, TermuxUtils.AppInfoMode.TERMUX_AND_PLUGIN_PACKAGES);
        assertNotNull(allPackages);
        assertEquals("Termux section must appear once", 1, countOccurrences(allPackages, "## Termux App Info\n"));
        assertEquals("Termux:API section must appear once (not duplicated)", 1,
            countOccurrences(allPackages, "## Termux:API App Info\n"));

        String withCallingApi = TermuxUtils.getAppInfoMarkdownString(
            apiContext, TermuxUtils.AppInfoMode.TERMUX_AND_CALLING_PACKAGE,
            TermuxConstants.TERMUX_API_PACKAGE_NAME);
        assertNotNull(withCallingApi);
        assertEquals("Termux section must appear once", 1, countOccurrences(withCallingApi, "## Termux App Info\n"));
        assertEquals("Termux:API section must appear once", 1,
            countOccurrences(withCallingApi, "## Termux:API App Info\n"));
        assertTrue("Plugin app info must be separated by blank line",
            withCallingApi.contains("\n##\n\n\n## Termux:API App Info\n"));
    }

    @Test
    public void r12_18_getAppInfoMarkdownStringInnerIsReadOnly() {
        Application app = RuntimeEnvironment.getApplication();
        installPackage(app, TermuxConstants.TERMUX_PACKAGE_NAME, "Termux");
        Context termuxContext = createMultiPackageContext(app, TermuxConstants.TERMUX_PACKAGE_NAME);

        ShadowTermuxFilesAccessibility.reset();
        String info = TermuxUtils.getAppInfoMarkdownStringInner(termuxContext);
        assertNotNull(info);
        assertTrue("isTermuxFilesDirectoryAccessible must be queried", ShadowTermuxFilesAccessibility.called);
        assertFalse("Read-only getAppInfoMarkdownStringInner must pass createDirectoryIfMissing=false",
            ShadowTermuxFilesAccessibility.lastCreateDirectoryIfMissing);
        assertFalse("Read-only getAppInfoMarkdownStringInner must pass setMissingPermissions=false",
            ShadowTermuxFilesAccessibility.lastSetMissingPermissions);
    }

    @Test
    public void r12_18_aptInfoScriptReplacesPrefixLiterallyWithUtf8() {
        Application app = RuntimeEnvironment.getApplication();
        ShadowAppShell.fakeStdout = "apt-ok";

        String rawScript = "# UTF-8 café 日本語\necho @TERMUX_PREFIX@/etc/apt\n";
        // A Resources subclass supplies the script without loading app resources.
        @SuppressWarnings("deprecation")
        Resources customResources = new Resources(
            app.getAssets(), app.getResources().getDisplayMetrics(), app.getResources().getConfiguration()) {
            @NonNull
            @Override
            public InputStream openRawResource(int id) {
                if (id == com.termux.shared.R.raw.apt_info_script) {
                    return new ByteArrayInputStream(rawScript.getBytes(StandardCharsets.UTF_8));
                }
                return super.openRawResource(id);
            }
        };
        Context ctx = new ContextWrapper(app) {
            @Override
            public Resources getResources() {
                return customResources;
            }
        };

        String markdown = TermuxUtils.geAPTInfoMarkdownString(ctx);
        assertNotNull(markdown);
        assertNotNull(ShadowAppShell.lastCommand);
        String script = ShadowAppShell.lastCommand.stdin;
        assertNotNull(script);
        assertTrue("UTF-8 characters must be preserved", script.contains("café 日本語"));
        assertFalse("@TERMUX_PREFIX@ placeholder must be replaced", script.contains("@TERMUX_PREFIX@"));
        assertTrue("Replaced script must reference TERMUX_PREFIX_DIR_PATH",
            script.contains("echo " + TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/etc/apt"));
    }

    private static void installPackage(Application app, String packageName, String label) {
        ShadowPackageManager spm = Shadows.shadowOf(app.getPackageManager());
        PackageInfo pkgInfo = new PackageInfo();
        pkgInfo.packageName = packageName;
        pkgInfo.versionName = "1.0";
        ApplicationInfo appInfo = new ApplicationInfo();
        appInfo.packageName = packageName;
        appInfo.nonLocalizedLabel = label;
        appInfo.enabled = true;
        pkgInfo.applicationInfo = appInfo;
        spm.installPackage(pkgInfo);
    }

    private static Context createMultiPackageContext(Application base, String packageName) {
        return new ContextWrapper(base) {
            @Override
            public String getPackageName() {
                return packageName;
            }

            @Override
            public ApplicationInfo getApplicationInfo() {
                try {
                    return base.getPackageManager().getApplicationInfo(packageName, 0);
                } catch (PackageManager.NameNotFoundException e) {
                    return super.getApplicationInfo();
                }
            }

            @Override
            public Context createPackageContext(String pkgName, int flags) throws PackageManager.NameNotFoundException {
                if (TermuxConstants.TERMUX_PACKAGE_NAME.equals(pkgName)
                    || TermuxConstants.TERMUX_API_PACKAGE_NAME.equals(pkgName)) {
                    return createMultiPackageContext(base, pkgName);
                }
                throw new PackageManager.NameNotFoundException(pkgName);
            }
        };
    }

    private static int countOccurrences(String haystack, String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = haystack.indexOf(needle, idx)) != -1) {
            count++;
            idx += needle.length();
        }
        return count;
    }

    @Implements(value = AppShell.class, isInAndroidSdk = false)
    public static class ShadowAppShell {
        static ExecutionCommand lastCommand;
        static String fakeStdout = "ok\n";

        @Implementation
        protected static AppShell execute(@NonNull Context currentPackageContext,
                                          @NonNull ExecutionCommand executionCommand,
                                          @Nullable AppShell.AppShellClient appShellClient,
                                          @NonNull IShellEnvironment shellEnvironmentClient,
                                          @Nullable HashMap<String, String> additionalEnvironment,
                                          boolean isSynchronous) {
            lastCommand = executionCommand;
            AppShell shell = ReflectionHelpers.callConstructor(AppShell.class,
                ClassParameter.from(Process.class, null),
                ClassParameter.from(ExecutionCommand.class, executionCommand),
                ClassParameter.from(AppShell.AppShellClient.class, appShellClient));
            executionCommand.resultData.stdout.append(fakeStdout);
            executionCommand.resultData.exitCode = 0;
            executionCommand.setState(ExecutionCommand.ExecutionState.EXECUTING);
            executionCommand.setState(ExecutionCommand.ExecutionState.EXECUTED);
            executionCommand.setState(ExecutionCommand.ExecutionState.SUCCESS);
            return shell;
        }
    }

    @Implements(value = TermuxFileUtils.class, isInAndroidSdk = false)
    public static class ShadowTermuxFilesAccessibility {
        static boolean called;
        static boolean lastCreateDirectoryIfMissing;
        static boolean lastSetMissingPermissions;

        static void reset() {
            called = false;
            lastCreateDirectoryIfMissing = true;
            lastSetMissingPermissions = true;
        }

        @Implementation
        protected static Error isTermuxFilesDirectoryAccessible(@NonNull Context context,
                                                                boolean createDirectoryIfMissing,
                                                                boolean setMissingPermissions) {
            called = true;
            lastCreateDirectoryIfMissing = createDirectoryIfMissing;
            lastSetMissingPermissions = setMissingPermissions;
            return null;
        }
    }
}
