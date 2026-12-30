package com.termux.shared.interact;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.res.Configuration;
import android.net.Uri;

import com.termux.shared.view.KeyboardUtils;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowDialog;
import org.robolectric.util.ReflectionHelpers;

import java.util.ArrayList;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, manifest = Config.NONE)
public class InteractionUtilsTest {
    @Test public void emptyClipboardAndRevokedUriAreSafeWithoutAffectingPlainText() {
        Context context = RuntimeEnvironment.getApplication();
        ClipboardManager clipboard = context.getSystemService(ClipboardManager.class);
        ClipData empty = ClipData.newPlainText("empty", "");
        ReflectionHelpers.<ArrayList<ClipData.Item>>getField(empty, "mItems").clear();
        clipboard.setPrimaryClip(empty);
        assertNull(ShareUtils.getTextFromClipboard(context, true));

        ClipData.Item revokedUri = new ClipData.Item(Uri.parse("content://test/revoked")) {
            @Override public CharSequence coerceToText(Context c) {
                throw new SecurityException("URI permission revoked");
            }
        };
        clipboard.setPrimaryClip(new ClipData("revoked", new String[]{"text/plain"}, revokedUri));
        assertNull(ShareUtils.getTextFromClipboard(context, true));
        assertNull(ShareUtils.getTextFromClipboard(context, false));
        clipboard.setPrimaryClip(ClipData.newPlainText("valid", "clipboard text"));
        assertEquals("clipboard text", ShareUtils.getTextFromClipboard(context, true));
    }

    @Test public void messageDialogDoesNotUseDeadOrNonActivityWindowTokens() {
        MessageDialogUtils.showMessage(null, "Title", "Message", null);
        MessageDialogUtils.showMessage(RuntimeEnvironment.getApplication(), "Title", "Message", null);
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity finishing = controller.get();
            finishing.finish();
            assertTrue(finishing.isFinishing());
            MessageDialogUtils.showMessage(finishing, "Title", "Message", null);
        }
        Activity destroyed;
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            destroyed = controller.get();
        }
        assertTrue(destroyed.isDestroyed());
        assertFalse(destroyed.isFinishing());
        MessageDialogUtils.showMessage(destroyed, "Title", "Message", null);
        assertNull(ShadowDialog.getLatestDialog());
    }

    @Test public void hardwareKeyboardRequiresARealKeyboardThatIsNotHidden() {
        Context context = RuntimeEnvironment.getApplication();
        Configuration config = context.getResources().getConfiguration();
        int originalKeyboard = config.keyboard;
        int originalHidden = config.hardKeyboardHidden;
        try {
            config.hardKeyboardHidden = Configuration.HARDKEYBOARDHIDDEN_NO;
            config.keyboard = Configuration.KEYBOARD_NOKEYS;
            assertFalse(KeyboardUtils.isHardKeyboardConnected(context));
            config.keyboard = Configuration.KEYBOARD_UNDEFINED;
            assertFalse(KeyboardUtils.isHardKeyboardConnected(context));
            config.keyboard = Configuration.KEYBOARD_QWERTY;
            assertTrue(KeyboardUtils.isHardKeyboardConnected(context));
            config.hardKeyboardHidden = Configuration.HARDKEYBOARDHIDDEN_YES;
            assertFalse(KeyboardUtils.isHardKeyboardConnected(context));
            config.hardKeyboardHidden = Configuration.HARDKEYBOARDHIDDEN_UNDEFINED;
            assertTrue(KeyboardUtils.isHardKeyboardConnected(context));
        } finally {
            config.keyboard = originalKeyboard;
            config.hardKeyboardHidden = originalHidden;
        }
    }
}
