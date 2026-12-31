package com.termux.app.terminal;

import android.app.AlertDialog;
import android.app.Application;
import android.content.ComponentName;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.os.Bundle;
import android.os.Looper;
import android.view.ContextMenu;
import android.view.MenuItem;
import android.view.autofill.AutofillManager;
import android.widget.EditText;

import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.app.TermuxService;
import com.termux.app.TestApplication;
import com.termux.shared.settings.properties.SharedProperties;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_ACTIVITY;
import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;
import com.termux.shared.termux.settings.preferences.TermuxPreferenceConstants;
import com.termux.shared.termux.settings.properties.TermuxAppSharedProperties;
import com.termux.shared.termux.shell.TermuxShellManager;
import com.termux.view.TerminalView;
import com.termux.view.textselection.TextSelectionCursorController;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowDialog;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = TestApplication.class, qualifiers = "w900dp-h1000dp-mdpi", shadows = TestSessions.NoPty.class)
public class TermuxActivityTestLifecycle {
    @Rule public final TestActivities activities = new TestActivities();
    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    private Application app;
    private TermuxShellManager manager;

    @Before public void setUp() throws Exception {
        app = RuntimeEnvironment.getApplication();
        TermuxAppSharedProperties.init(app);
        ReflectionHelpers.setField(app, "mEvidenceStore",
            new EvidenceStore(app, temp.newFolder("evidence"), Runnable::run, Runnable::run));
        manager = new TermuxShellManager(app);
        TestSessions.register("original", manager);
        var service = Robolectric.buildService(TermuxService.class).get();
        ReflectionHelpers.setField(service, "mShellManager", manager);
        ReflectionHelpers.setField(service, "mProperties", TermuxAppSharedProperties.getProperties());
        ComponentName component = new ComponentName(app, TermuxService.class);
        Shadows.shadowOf(app).setComponentNameAndServiceForBindService(component, service.onBind(new Intent().setComponent(component)));
    }

    @Test public void aLiveActivityRunsEachNewShortcutEvenWhenThePayloadIsIdentical() {
        Intent shortcut = shortcut("same-shortcut");
        try (var activity = start(new Intent(Intent.ACTION_MAIN), null)) {
            assertEquals(1, manager.mTermuxSessions.size());
            activity.pause().newIntent(shortcut).resume();
            assertEquals(2, manager.mTermuxSessions.size());
            activity.pause().newIntent(new Intent(shortcut)).resume();
            assertEquals(3, manager.mTermuxSessions.size());
        }
    }

    @Test public void recreationSkipsConsumedShortcutButHandlesADifferentLaunchIdentity() {
        Intent shortcut = shortcut("first-launch");
        Bundle state = new Bundle();
        try (var activity = start(shortcut, null)) {
            assertEquals(2, manager.mTermuxSessions.size());
            activity.saveInstanceState(state);
        }
        try (var restored = start(new Intent(shortcut), state)) {
            assertFalse(restored.get().isFinishing());
            assertEquals(2, manager.mTermuxSessions.size());
        }
        try (var restored = start(shortcut("new-launch"), state)) {
            assertFalse(restored.get().isFinishing());
            assertEquals(3, manager.mTermuxSessions.size());
        }
    }

    @Test public void restorationDoesNotReplayTheOldShareButOffersNewSingleAndMultipleShares() {
        Intent first = share(Intent.ACTION_SEND, "first share");
        Bundle state = new Bundle();
        try (var original = start(first, null)) {
            var picker = (AlertDialog) ShadowDialog.getLatestDialog();
            assertTrue(picker.isShowing());
            picker.getButton(DialogInterface.BUTTON_NEGATIVE).performClick();
            idle();
            assertFalse(picker.isShowing());
            original.saveInstanceState(state);
        }
        try (var replayed = start(new Intent(first), state)) {
            assertNull(pendingShare(replayed.get()));
        }
        for (String action : new String[]{Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE}) {
            try (var fresh = start(share(action, "new share"), state)) {
                assertEquals("new share", pendingShare(fresh.get()).getStringExtra(Intent.EXTRA_TEXT));
                assertTrue(ShadowDialog.getLatestDialog().isShowing());
            }
        }
    }

    @Test public void contextMenuResetStageAndCloseFollowTheOriginAcrossPaneSwitches() {
        try (var controller = start(new Intent(Intent.ACTION_MAIN), null)) {
            TermuxActivity activity = controller.get();
            TerminalView origin = activity.getTerminalView();
            var original = origin.getCurrentSession();
            var other = TestSessions.register("other", manager);
            activity.openSessionBeside(other);
            TerminalView secondary = activity.getTerminalView();
            assertNotSame(origin, secondary);
            select(origin, "origin selection");
            select(secondary, "other selection");
            byte[] bracketed = "\033[?2004h".getBytes(StandardCharsets.UTF_8);
            original.getEmulator().append(bracketed, bracketed.length);
            other.getEmulator().append(bracketed, bracketed.length);
            var menu = createContextMenu(activity, origin);
            activity.getTerminalPanes().activate(secondary);
            assertSame(other, activity.getCurrentSession());
            activity.onContextItemSelected(findMenuItem(activity, menu, R.string.action_reset_terminal));
            assertFalse(original.getEmulator().isBracketedPasteModeEnabled());
            assertTrue(other.getEmulator().isBracketedPasteModeEnabled());
            activity.onContextItemSelected(findMenuItem(activity, menu, R.string.evidence_selection));
            assertSame(original, activity.getCurrentSession());
            EvidenceStore store = ((TestApplication) app).getEvidenceStore();
            assertEquals("origin selection", store.get(original.mHandle).text);
            assertTrue(store.get(other.mHandle).text.isEmpty());
            activity.getTerminalPanes().activate(secondary);
            activity.onContextMenuClosed(menu);
            activity.onContextMenuClosed(menu);
            assertNull(origin.getStoredSelectedText());
            assertEquals("other selection", secondary.getStoredSelectedText());
        }
    }

    @Test
    public void resettingFromTheMenuRestartsOnlyTheOriginPanesBlinker() {
        try (var controller = Robolectric.buildActivity(TermuxActivity.class).setup()) {
            var activity = controller.get();
            idle();
            TerminalView origin = activity.getTerminalView();
            var original = origin.getCurrentSession();
            var other = TestSessions.register("other", manager);
            TestActivities.size(activity.findViewById(R.id.activity_termux_root_view), 900, 650);
            activity.openSessionBeside(other);
            TerminalView secondary = activity.getTerminalView();
            TestActivities.size(activity.findViewById(R.id.activity_termux_root_view), 900, 650);
            assertTrue(activity.getTerminalPanes().isShowingBoth());
            var menu = createContextMenu(activity, origin);
            byte[] hideCursor = "\033[?25l".getBytes(StandardCharsets.UTF_8);
            original.getEmulator().append(hideCursor, hideCursor.length);
            activity.getTerminalPanes().activate(secondary);
            origin.setTerminalCursorBlinkerRate(500);
            secondary.setTerminalCursorBlinkerRate(500);
            assertFalse(original.getEmulator().isCursorEnabled());
            assertFalse(origin.isTerminalCursorBlinkerRunning());
            assertFalse(secondary.isTerminalCursorBlinkerRunning());

            assertTrue(activity.onContextItemSelected(findMenuItem(activity, menu, R.string.action_reset_terminal)));

            assertSame(secondary, activity.getTerminalView());
            assertTrue(original.getEmulator().isCursorEnabled());
            assertTrue(origin.isTerminalCursorBlinkerRunning());
            assertFalse(secondary.isTerminalCursorBlinkerRunning());
        }
    }

    @Test public void sharingAfterAPaneSwitchUsesTheSelectionThatOpenedTheMenu() {
        try (var controller = start(new Intent(Intent.ACTION_MAIN), null)) {
            var activity = controller.get();
            TerminalView origin = activity.getTerminalView();
            activity.openSessionBeside(TestSessions.register("other", manager));
            TerminalView secondary = activity.getTerminalView();
            select(origin, "selection at menu creation");
            var menu = createContextMenu(activity, origin);
            activity.getTerminalPanes().activate(secondary);
            select(origin, "later selection in the origin");
            select(secondary, "selection in the active pane");

            assertTrue(activity.onContextItemSelected(findMenuItem(activity, menu, R.string.action_share_selected_text)));

            Intent chooser = Shadows.shadowOf(activity).getNextStartedActivity();
            assertEquals(Intent.ACTION_CHOOSER, chooser.getAction());
            Intent send = chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class);
            assertEquals("selection at menu creation", send.getStringExtra(Intent.EXTRA_TEXT));
            assertSame(secondary, activity.getTerminalView());
        }
    }

    @Test public void repeatedAutofillRequestsReplaceTheObserverAndDestroyRemovesIt() {
        var controller = start(new Intent(Intent.ACTION_MAIN), null);
        TermuxActivity activity = controller.get();
        TerminalView terminal = activity.getTerminalView();
        Shadows.shadowOf(activity.getSystemService(AutofillManager.class)).setEnabled(true);
        var menu = createContextMenu(activity, terminal);
        var request = findMenuItem(activity, menu, R.string.action_autofill_username);
        assertNotNull(request);
        var observer = terminal.getViewTreeObserver();
        int before = preDrawListenerCount(observer);
        try (controller) {
            activity.onContextItemSelected(request);
            assertEquals(before + 1, preDrawListenerCount(observer));
            activity.onContextItemSelected(request);
            assertEquals(before + 1, preDrawListenerCount(observer));
        }
        assertNull(ReflectionHelpers.getField(activity, "mAutofillListener"));
        assertTrue(preDrawListenerCount(observer) <= before);
    }

    @Test
    public void screenAwakeToggleAppliesToBothViews() {
        TermuxActivity activity = activities.build(TermuxActivity.class).get();
        assertTrue(activity.getSharedPreferences(
            TermuxConstants.TERMUX_DEFAULT_PREFERENCES_FILE_BASENAME_WITHOUT_EXTENSION,
            Context.MODE_PRIVATE).edit().putBoolean(
                TermuxPreferenceConstants.TERMUX_APP.KEY_KEEP_SCREEN_ON, true).commit());
        activity.setTheme(R.style.Theme_TermuxActivity_DayNight_NoActionBar);
        activity.setContentView(R.layout.activity_termux);
        TerminalPaneLayout panes = activity.findViewById(R.id.terminal_panes);
        ReflectionHelpers.setField(activity, "mTerminalPanes", panes);
        ReflectionHelpers.setField(activity, "mTerminalView", panes.getActiveTerminal());
        TermuxAppSharedPreferences preferences = TermuxAppSharedPreferences.build(activity);
        assertNotNull(preferences);
        assertTrue(preferences.shouldKeepScreenOn());
        ReflectionHelpers.setField(activity, "mPreferences", preferences);
        for (TerminalView terminal : panes.getTerminals()) terminal.setKeepScreenOn(true);
        ReflectionHelpers.callInstanceMethod(activity, "toggleKeepScreenOn");
        for (TerminalView terminal : panes.getTerminals()) assertFalse(terminal.getKeepScreenOn());
        assertFalse(preferences.shouldKeepScreenOn());
    }

    @Implements(value = SharedProperties.class, isInAndroidSdk = false)
    public static class TemporaryProperties {
        static File file;
        @Implementation protected static File getPropertiesFileFromList(List<String> paths, String tag) { return file; }
    }

    @Test @Config(shadows = TemporaryProperties.class)
    public void styleReloadRebuildsToolbarPagesWithoutLosingEitherDraft() throws Exception {
        var file = Files.createTempFile(temp.getRoot().toPath(), "termux-", ".properties");
        TemporaryProperties.file = file.toFile();
        Files.writeString(file, "show-terminal-toolbar-text-input=false\n");
        TermuxAppSharedProperties.getProperties().loadTermuxPropertiesFromDisk();
        try (var controller = Robolectric.buildActivity(TermuxActivity.class).setup()) {
            var activity = controller.get();
            idle();
            var pager = activity.getTerminalToolbarViewPager();
            assertEquals(2, pager.getAdapter().getCount());
            EditText legacy = activity.findViewById(R.id.terminal_toolbar_text_input);
            legacy.setText("legacy draft");
            pager.setCurrentItem(1, false);
            Files.writeString(file, "show-terminal-toolbar-text-input=true\n");
            reload(activity);
            assertEquals(1, pager.getAdapter().getCount());
            assertTrue(activity.isEvidenceDockVisible());
            EditText dock = activity.findViewById(R.id.terminal_toolbar_stacked_text_input);
            dock.setText("session draft");
            Files.writeString(file, "show-terminal-toolbar-text-input=false\n");
            reload(activity);
            TestActivities.size(activity.findViewById(R.id.activity_termux_root_view), 900, 650);
            assertEquals(2, pager.getAdapter().getCount());
            assertFalse(activity.isEvidenceDockVisible());
            assertEquals("legacy draft", ((EditText) activity.findViewById(R.id.terminal_toolbar_text_input)).getText().toString());
            assertEquals("session draft", dock.getText().toString());
        } finally {
            TemporaryProperties.file = null;
            Files.deleteIfExists(file);
            TermuxAppSharedProperties.getProperties().loadTermuxPropertiesFromDisk();
        }
    }

    private ActivityController<TermuxActivity> start(Intent intent, Bundle state) {
        var controller = Robolectric.buildActivity(TermuxActivity.class, intent).create(state).start().resume();
        idle(); // Keep the view unmeasured so creating a real TermuxSession need not launch a PTY.
        return controller;
    }

    private static void reload(TermuxActivity activity) {
        ReflectionHelpers.callInstanceMethod(activity, "reloadActivityStyling", ClassParameter.from(boolean.class, false));
    }

    private static Intent shortcut(String id) {
        return new Intent(Intent.ACTION_RUN).setIdentifier(id).putExtra(TERMUX_ACTIVITY.EXTRA_FAILSAFE_SESSION, true);
    }

    private static Intent share(String action, String text) {
        return new Intent(action).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text);
    }

    private static Intent pendingShare(TermuxActivity activity) {
        Object dock = ReflectionHelpers.getField(activity, "mEvidenceDock");
        return ReflectionHelpers.getField(dock, "pendingShare");
    }

    static MenuItem findMenuItem(TermuxActivity activity, ContextMenu menu, int titleResource) {
        String title = activity.getString(titleResource);
        for (int i = 0; i < menu.size(); i++) {
            MenuItem item = menu.getItem(i);
            if (title.contentEquals(item.getTitle())) return item;
        }
        throw new AssertionError("Missing terminal context menu item: " + title);
    }

    static ContextMenu createContextMenu(TermuxActivity activity, TerminalView terminal) {
        try {
            Class<?> menuType = Class.forName("com.android.internal.view.menu.ContextMenuBuilder");
            ContextMenu menu = (ContextMenu) ReflectionHelpers.callConstructor(menuType, ClassParameter.from(Context.class, activity));
            activity.onCreateContextMenu(menu, terminal, null);
            return menu;
        } catch (ClassNotFoundException e) {
            throw new AssertionError(e);
        }
    }

    private static void select(TerminalView view, String selection) {
        TextSelectionCursorController cursor = ReflectionHelpers.callInstanceMethod(view, "getTextSelectionCursorController");
        cursor.setStoredSelectedText(selection);
    }

    private static int preDrawListenerCount(android.view.ViewTreeObserver observer) {
        Object listeners = ReflectionHelpers.getField(observer, "mOnPreDrawListeners");
        return listeners == null ? 0 : ReflectionHelpers.callInstanceMethod(listeners, "size");
    }

    private static void idle() { Shadows.shadowOf(Looper.getMainLooper()).idle(); }
}
