package com.termux.shared.settings.preferences;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.util.Log;

import com.termux.shared.logger.Logger;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLog;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class SharedPreferenceUtilsTest {
    @Test public void preferenceGettersAcceptNullAndReacquireWithMultiProcessReloadMode() {
        assertNull(SharedPreferenceUtils.getPrivateSharedPreferences(null, "counter"));
        assertNull(SharedPreferenceUtils.getPrivateAndMultiProcessSharedPreferences(null, "counter"));

        List<Integer> modes = new ArrayList<>();
        Context context = new ContextWrapper(RuntimeEnvironment.getApplication()) {
            @Override public SharedPreferences getSharedPreferences(String name, int mode) {
                modes.add(mode);
                return super.getSharedPreferences(name, mode);
            }
        };
        SharedPreferences prefs = SharedPreferenceUtils.getPrivateSharedPreferences(context, "counter");
        assertSame(prefs, SharedPreferenceUtils.getPrivateAndMultiProcessSharedPreferences(context, "counter"));
        assertSame(prefs, SharedPreferenceUtils.getPrivateAndMultiProcessSharedPreferences(context, "counter"));
        // Reacquiring shared-UID preferences must ask Android to reload from disk.
        @SuppressWarnings("deprecation") int reloadMode = Context.MODE_MULTI_PROCESS;
        assertEquals(List.of(Context.MODE_PRIVATE, reloadMode, reloadMode), modes);
    }

    @Test public void separateCallersAllocateUniqueIdsFromTheSameFile() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        int workers = 8, allocations = 80;
        CyclicBarrier start = new CyclicBarrier(workers);
        var ids = new HashSet<Integer>();
        try (var pool = Executors.newFixedThreadPool(workers)) {
            List<Future<List<Integer>>> results = new ArrayList<>();
            for (int i = 0; i < workers; i++) {
                results.add(pool.submit(() -> {
                    Context caller = new ContextWrapper(app);
                    SharedPreferences prefs = SharedPreferenceUtils.getPrivateSharedPreferences(caller, "ids");
                    start.await(5, TimeUnit.SECONDS);
                    List<Integer> ownIds = new ArrayList<>();
                    for (int j = 0; j < allocations; j++) {
                        ownIds.add(SharedPreferenceUtils.getAndIncrementInt(prefs, "id", 0, false, 0));
                    }
                    return ownIds;
                }));
            }
            for (var result : results)
                for (int id : result.get(5, TimeUnit.SECONDS))
                    assertTrue("Duplicate ID " + id, ids.add(id));
        }
        SharedPreferences prefs = SharedPreferenceUtils.getPrivateSharedPreferences(app, "ids");
        assertEquals(workers * allocations, prefs.getInt("id", -1));
    }

    @Test public void settersLogEveryFailedDiskCommitWithoutLoggingSuccess() throws Exception {
        Context app = RuntimeEnvironment.getApplication().createDeviceProtectedStorageContext();
        var sharedPrefsDir = app.getDataDir().toPath().resolve("shared_prefs");
        Files.createFile(sharedPrefsDir);
        SharedPreferences prefs = SharedPreferenceUtils.getPrivateSharedPreferences(app, "write-failure");

        SharedPreferenceUtils.setBoolean(prefs, "flag", true, true);
        SharedPreferenceUtils.setInt(prefs, "number", 7, true);
        SharedPreferenceUtils.setString(prefs, "text", "value", true);

        SharedPreferences normal = SharedPreferenceUtils.getPrivateSharedPreferences(RuntimeEnvironment.getApplication(), "write-success");
        SharedPreferenceUtils.setInt(normal, "persisted", 8, true);
        assertEquals(8, normal.getInt("persisted", -1));
        List<String> errors = ShadowLog.getLogsForTag(Logger.getFullTag("SharedPreferenceUtils")).stream()
            .filter(log -> log.type == Log.ERROR).map(log -> log.msg).toList();
        assertEquals(3, errors.size());
        for (String key : List.of("flag", "number", "text"))
            assertTrue(errors.stream().anyMatch(message -> message.contains("\"" + key + "\"")));
    }
}
