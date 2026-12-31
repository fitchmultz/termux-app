package com.termux.shared.termux.shell;

import android.app.Application;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;

import androidx.annotation.Nullable;

import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.notification.TermuxNotificationUtils;
import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class)
public class TermuxNotificationAndBootCounterTest {

    @Test
    public void notificationIdWraparoundReservedSkipSyncCommitAndPackagePartitioning() {
        Application app = RuntimeEnvironment.getApplication();
        CommitTrackingContext termuxCtx = new CommitTrackingContext(app, TermuxConstants.TERMUX_PACKAGE_NAME);
        CommitTrackingContext apiCtx = new CommitTrackingContext(app, TermuxConstants.TERMUX_API_PACKAGE_NAME);

        // First allocation starts at 1 for com.termux and commits synchronously.
        assertEquals(1, TermuxNotificationUtils.getNextNotificationId(termuxCtx));
        assertTrue("Termux notification ID must be committed synchronously", termuxCtx.commitCount.get() >= 1);
        assertEquals("apply() must not be used for notification ID persistence", 0, termuxCtx.applyCount.get());

        // Reserved IDs 1337 and 1338 are skipped.
        TermuxAppSharedPreferences prefs = TermuxAppSharedPreferences.build(termuxCtx);
        assertNotNull(prefs);
        prefs.setLastNotificationId(TermuxConstants.TERMUX_APP_NOTIFICATION_ID - 1);
        assertEquals(1339, TermuxNotificationUtils.getNextNotificationId(termuxCtx));

        // Wraparound and out-of-range persisted IDs reset to 1 (never 0).
        for (int persisted : new int[]{TermuxNotificationUtils.TERMUX_APP_NOTIFICATION_ID_MAX, Integer.MAX_VALUE, -10}) {
            prefs.setLastNotificationId(persisted);
            assertEquals("Expected wrap to 1 from " + persisted, 1, TermuxNotificationUtils.getNextNotificationId(termuxCtx));
        }

        // Reserved IDs are also skipped after wraparound when range starts at a reserved ID.
        int wrappedSkippingReserved = ReflectionHelpers.callStaticMethod(
            TermuxNotificationUtils.class,
            "computeNextNotificationId",
            ClassParameter.from(int.class, 1340),
            ClassParameter.from(int.class, 1337),
            ClassParameter.from(int.class, 1340));
        assertEquals(1339, wrappedSkippingReserved);

        // com.termux.api allocates from a completely disjoint range and commits synchronously.
        int firstApi = TermuxNotificationUtils.getNextNotificationId(apiCtx);
        int secondApi = TermuxNotificationUtils.getNextNotificationId(apiCtx);
        assertEquals(TermuxNotificationUtils.TERMUX_API_NOTIFICATION_ID_MIN, firstApi);
        assertEquals(TermuxNotificationUtils.TERMUX_API_NOTIFICATION_ID_MIN + 1, secondApi);
        assertTrue("com.termux.api IDs must not overlap com.termux ID range",
            firstApi > TermuxNotificationUtils.TERMUX_APP_NOTIFICATION_ID_MAX);
        assertTrue("Termux:API notification ID must be committed synchronously", apiCtx.commitCount.get() >= 2);
        assertEquals(0, apiCtx.applyCount.get());
    }

    @Test
    public void bootCountersSerializeAcrossDistinctPreferenceInstances() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        Context termuxCtx = new CommitTrackingContext(app, TermuxConstants.TERMUX_PACKAGE_NAME);

        TermuxAppSharedPreferences resetter = TermuxAppSharedPreferences.build(termuxCtx);
        assertNotNull(resetter);
        resetter.resetAppShellNumberSinceBoot();
        resetter.resetTerminalSessionNumberSinceBoot();

        int threads = 8;
        int incrementsPerThread = 25;
        int total = threads * incrementsPerThread;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<List<Integer>>> appShellFutures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                appShellFutures.add(pool.submit(() -> {
                    ready.countDown();
                    assertTrue(start.await(5, TimeUnit.SECONDS));
                    List<Integer> vals = new ArrayList<>(incrementsPerThread);
                    for (int i = 0; i < incrementsPerThread; i++) {
                        TermuxAppSharedPreferences p = TermuxAppSharedPreferences.build(termuxCtx);
                        assertNotNull(p);
                        vals.add(p.getAndIncrementAppShellNumberSinceBoot());
                    }
                    return vals;
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();

            Set<Integer> seen = new HashSet<>();
            for (Future<List<Integer>> f : appShellFutures) {
                for (int v : f.get(10, TimeUnit.SECONDS)) {
                    assertTrue("Duplicate boot app shell counter value: " + v, seen.add(v));
                }
            }
            assertEquals("Every increment across distinct instances must be unique", total, seen.size());

            // Also verify terminal session boot counter across distinct instances.
            TermuxAppSharedPreferences p1 = TermuxAppSharedPreferences.build(termuxCtx);
            TermuxAppSharedPreferences p2 = TermuxAppSharedPreferences.build(termuxCtx);
            assertNotNull(p1);
            assertNotNull(p2);
            assertEquals(0, p1.getAndIncrementTerminalSessionNumberSinceBoot());
            assertEquals(1, p2.getAndIncrementTerminalSessionNumberSinceBoot());
            p1.resetTerminalSessionNumberSinceBoot();
            assertEquals(0, p2.getAndIncrementTerminalSessionNumberSinceBoot());
        } finally {
            pool.shutdownNow();
        }
    }

    private static final class CommitTrackingContext extends ContextWrapper {
        private final Application base;
        private final String packageName;
        final AtomicInteger commitCount = new AtomicInteger();
        final AtomicInteger applyCount = new AtomicInteger();

        CommitTrackingContext(Application base, String packageName) {
            super(base);
            this.base = base;
            this.packageName = packageName;
        }

        @Override
        public String getPackageName() {
            return packageName;
        }

        @Override
        public Context createPackageContext(String pkgName, int flags) throws PackageManager.NameNotFoundException {
            if (packageName.equals(pkgName)) {
                return this;
            }
            if (TermuxConstants.TERMUX_PACKAGE_NAME.equals(pkgName)
                || TermuxConstants.TERMUX_API_PACKAGE_NAME.equals(pkgName)) {
                return new CommitTrackingContext(base, pkgName);
            }
            throw new PackageManager.NameNotFoundException(pkgName);
        }

        @Override
        public SharedPreferences getSharedPreferences(String name, int mode) {
            SharedPreferences delegate = super.getSharedPreferences(name, mode);
            return new TrackingSharedPreferences(delegate, commitCount, applyCount);
        }
    }

    private static final class TrackingSharedPreferences implements SharedPreferences {
        private final SharedPreferences delegate;
        private final AtomicInteger commitCount;
        private final AtomicInteger applyCount;

        TrackingSharedPreferences(SharedPreferences delegate, AtomicInteger commitCount, AtomicInteger applyCount) {
            this.delegate = delegate;
            this.commitCount = commitCount;
            this.applyCount = applyCount;
        }

        @Override public Map<String, ?> getAll() { return delegate.getAll(); }
        @Nullable @Override public String getString(String key, @Nullable String defValue) { return delegate.getString(key, defValue); }
        @Nullable @Override public Set<String> getStringSet(String key, @Nullable Set<String> defValues) { return delegate.getStringSet(key, defValues); }
        @Override public int getInt(String key, int defValue) { return delegate.getInt(key, defValue); }
        @Override public long getLong(String key, long defValue) { return delegate.getLong(key, defValue); }
        @Override public float getFloat(String key, float defValue) { return delegate.getFloat(key, defValue); }
        @Override public boolean getBoolean(String key, boolean defValue) { return delegate.getBoolean(key, defValue); }
        @Override public boolean contains(String key) { return delegate.contains(key); }
        @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { delegate.registerOnSharedPreferenceChangeListener(l); }
        @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { delegate.unregisterOnSharedPreferenceChangeListener(l); }

        @Override
        public Editor edit() {
            Editor editorDelegate = delegate.edit();
            return new Editor() {
                @Override public Editor putString(String key, @Nullable String value) { editorDelegate.putString(key, value); return this; }
                @Override public Editor putStringSet(String key, @Nullable Set<String> values) { editorDelegate.putStringSet(key, values); return this; }
                @Override public Editor putInt(String key, int value) { editorDelegate.putInt(key, value); return this; }
                @Override public Editor putLong(String key, long value) { editorDelegate.putLong(key, value); return this; }
                @Override public Editor putFloat(String key, float value) { editorDelegate.putFloat(key, value); return this; }
                @Override public Editor putBoolean(String key, boolean value) { editorDelegate.putBoolean(key, value); return this; }
                @Override public Editor remove(String key) { editorDelegate.remove(key); return this; }
                @Override public Editor clear() { editorDelegate.clear(); return this; }
                @Override public boolean commit() { commitCount.incrementAndGet(); return editorDelegate.commit(); }
                @Override public void apply() { applyCount.incrementAndGet(); editorDelegate.apply(); }
            };
        }
    }
}
