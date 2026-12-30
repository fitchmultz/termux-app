package com.termux.shared.data;

import android.content.Intent;
import android.os.BadParcelableException;
import android.os.Bundle;
import android.os.Parcel;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.Serializable;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class IntentUtilsTest {
    @Test public void malformedExtrasAndNullIntentsUseDefaults() {
        Intent broken = new Intent() {
            @Override public String getStringExtra(String name) {
                throw new BadParcelableException("Invalid parcelable");
            }

            @Override public String[] getStringArrayExtra(String name) {
                throw new IllegalStateException("Invalid parcel framing");
            }
        };
        assertEquals("default", IntentUtils.getStringExtraIfSet(broken, "key", "default"));
        assertNull(IntentUtils.getStringExtraIfSet(broken, "key", null));
        assertArrayEquals(new String[]{"default"}, IntentUtils.getStringArrayExtraIfSet(broken, "args", new String[]{"default"}));
        assertNull(IntentUtils.getStringArrayExtraIfSet(null, "args", null));
        assertArrayEquals(new String[]{"default"}, IntentUtils.getStringArrayExtraIfSet(null, "args", new String[]{"default"}));

        Intent valid = new Intent().putExtra("key", "value").putExtra("args", new String[]{"-v", null});
        assertEquals("value", IntentUtils.getStringExtraIfSet(valid, "key", null));
        assertArrayEquals(new String[]{"-v", null}, IntentUtils.getStringArrayExtraIfSet(valid, "args", null));
    }

    @Test public void loggingAnIntentKeepsValidExtrasWhenAValueOrIntentCannotBeFormatted() {
        Intent intent = new Intent() {
            @Override public String toString() {
                throw new IllegalStateException("Cannot format intent");
            }
        };
        intent.putExtra("broken", new ThrowingDescription());
        intent.putExtra("valid", new int[]{1, 2});
        String logged = IntentUtils.getIntentString(intent);
        assertTrue(logged.contains("Intent[<unavailable>]"));
        assertTrue(logged.contains("broken: `<unavailable>`"));
        assertTrue(logged.contains("valid: `[1, 2]`"));
    }

    @Test public void loggingIncompleteParcelDataDoesNotThrow() {
        Parcel parcel = Parcel.obtain();
        try {
            parcel.writeInt(8); // Bundle payload length, excluding its magic.
            parcel.writeInt(0x4c444e42); // Android's BUNDLE_MAGIC.
            parcel.writeInt(1); // One entry, with no string following its declared length.
            parcel.writeInt(32);
            parcel.setDataPosition(0);
            Bundle malformed = parcel.readBundle();
            assertEquals("Bundle[<unavailable>]", IntentUtils.getBundleString(malformed));
        } finally {
            parcel.recycle();
        }
    }

    @Test public void bundleLoggingStopsAtCyclesAndDepthLimitButPrintsSharedChildren() {
        Bundle outer = new Bundle();
        Bundle child = new Bundle();
        child.putString("value", "visible");
        outer.putBundle("first", child);
        outer.putBundle("second", child);
        child.putBundle("cycle", outer);
        String logged = IntentUtils.getBundleString(outer);
        assertTrue(logged.contains("cycle: `Bundle[<cycle>]`"));
        assertEquals(2, logged.split("value: `visible`", -1).length - 1);

        Bundle deep = new Bundle();
        Bundle node = deep;
        for (int i = 0; i < 64; i++) {
            Bundle next = new Bundle();
            node.putBundle("next", next);
            node = next;
        }
        node.putString("last", "too far");
        assertTrue(IntentUtils.getBundleString(deep).contains("<depth limit>"));
        assertEquals("Bundle[]", IntentUtils.getBundleString(new Bundle()));
    }

    @Test public void loggingSharedBundleDagHasOneBudgetForAllBranches() {
        Bundle root = new Bundle();
        root.putSerializable("leaf", new VisitProbe());
        for (int depth = 0; depth < 15; depth++) {
            Bundle parent = new Bundle();
            parent.putBundle("first", root);
            parent.putBundle("second", root);
            parent.putBundle("third", root);
            root = parent;
        }

        String logged = IntentUtils.getBundleString(root);
        assertTrue(logged.contains("leaf: `visible`"));
        assertTrue(logged.contains("<entry limit>"));
        assertTrue("Logged " + logged.length() + " characters", logged.length() < 16_384);
    }

    private static class VisitProbe implements Serializable {
        private static final long serialVersionUID = 1L;
        private int visits;

        @Override public String toString() {
            // Fail promptly on a regression instead of rendering all 14 million paths.
            if (++visits > 256) throw new LinkageError("Bundle logging exceeded its total visit budget");
            return "visible";
        }
    }

    private static class ThrowingDescription implements Serializable {
        private static final long serialVersionUID = 1L;
        @Override public String toString() {
            throw new IllegalStateException("Cannot format value");
        }
    }
}
