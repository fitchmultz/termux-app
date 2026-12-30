package com.termux.app.terminal.io;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;

import androidx.annotation.Nullable;

import org.json.JSONException;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.Map;
import java.util.Set;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = android.app.Application.class)
public class ExtraKeysLayoutTest {

    private static Context contextWithCommitResult(Context base, boolean commitResult) {
        SharedPreferences delegate = base.getSharedPreferences("terminal-controls", Context.MODE_PRIVATE);
        SharedPreferences wrapped = new SharedPreferences() {
            @Override public Map<String, ?> getAll() { return delegate.getAll(); }
            @Override @Nullable public String getString(String key, @Nullable String defValue) { return delegate.getString(key, defValue); }
            @Override @Nullable public Set<String> getStringSet(String key, @Nullable Set<String> defValues) { return delegate.getStringSet(key, defValues); }
            @Override public int getInt(String key, int defValue) { return delegate.getInt(key, defValue); }
            @Override public long getLong(String key, long defValue) { return delegate.getLong(key, defValue); }
            @Override public float getFloat(String key, float defValue) { return delegate.getFloat(key, defValue); }
            @Override public boolean getBoolean(String key, boolean defValue) { return delegate.getBoolean(key, defValue); }
            @Override public boolean contains(String key) { return delegate.contains(key); }
            @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) { delegate.registerOnSharedPreferenceChangeListener(listener); }
            @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) { delegate.unregisterOnSharedPreferenceChangeListener(listener); }
            @Override public Editor edit() {
                Editor real = delegate.edit();
                return new Editor() {
                    @Override public Editor putString(String key, @Nullable String value) { real.putString(key, value); return this; }
                    @Override public Editor putStringSet(String key, @Nullable Set<String> values) { real.putStringSet(key, values); return this; }
                    @Override public Editor putInt(String key, int value) { real.putInt(key, value); return this; }
                    @Override public Editor putLong(String key, long value) { real.putLong(key, value); return this; }
                    @Override public Editor putFloat(String key, float value) { real.putFloat(key, value); return this; }
                    @Override public Editor putBoolean(String key, boolean value) { real.putBoolean(key, value); return this; }
                    @Override public Editor remove(String key) { real.remove(key); return this; }
                    @Override public Editor clear() { real.clear(); return this; }
                    @Override public boolean commit() { return commitResult && real.commit(); }
                    @Override public void apply() { real.apply(); }
                };
            }
        };
        return new ContextWrapper(base) {
            @Override
            public SharedPreferences getSharedPreferences(String name, int mode) {
                return "terminal-controls".equals(name) ? wrapped : super.getSharedPreferences(name, mode);
            }
        };
    }

    @Test
    public void nullJsonThrowsJsonExceptionInsteadOfNullPointerException() {
        try {
            new ExtraKeysLayout(null);
            fail("Expected JSONException");
        } catch (JSONException expected) {
            assertNotNull(expected.getMessage());
        }
    }

    @Test
    public void saveDoesNotMutateRowsWhenCommitFailsAndPrunesAfterCommitSucceeds() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        ExtraKeysLayout layout = new ExtraKeysLayout("[[\"ESC\",\"TAB\"]]");
        layout.addRow();
        assertEquals(2, layout.rowCount());
        assertEquals(0, layout.keyCount(1));

        assertFalse(layout.save(contextWithCommitResult(app, false)));
        assertEquals("Failed commit must not prune rows", 2, layout.rowCount());
        assertNull(ExtraKeysLayout.saved(app));

        assertTrue(layout.save(contextWithCommitResult(app, true)));
        assertEquals("Successful commit must prune empty rows", 1, layout.rowCount());
        assertEquals("[[\"ESC\",\"TAB\"]]", ExtraKeysLayout.saved(app));
    }

    @Test
    public void moveValidatesBoundsBeforeMutatingSourceRow() throws Exception {
        ExtraKeysLayout layout = new ExtraKeysLayout("[[\"ESC\",\"TAB\"],[\"CTRL\"]]");
        String before = layout.json();

        for (int[] invalid : new int[][]{
            {-1, 0, 0, 0},
            {0, 2, 0, 0},
            {0, 0, 5, 0},
            {0, 0, 1, 3},
            {0, 0, 0, -1}
        }) {
            try {
                layout.move(invalid[0], invalid[1], invalid[2], invalid[3]);
                fail("Expected IndexOutOfBoundsException");
            } catch (IndexOutOfBoundsException expected) {
                assertEquals("Source key must never be lost on invalid move", before, layout.json());
            }
        }

        // Same-slot moves return false without mutating.
        assertFalse(layout.move(0, 0, 0, 0));
        assertFalse(layout.move(0, 0, 0, 1));
        assertEquals(before, layout.json());

        // Valid move returns true and updates order.
        assertTrue(layout.move(0, 0, 1, 1));
        assertEquals("[[\"TAB\"],[\"CTRL\",\"ESC\"]]", layout.json());
    }
}
