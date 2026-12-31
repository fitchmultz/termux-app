package com.termux.app.terminal;

import android.app.Application;
import android.content.ComponentName;
import android.content.Intent;
import android.os.Looper;
import android.view.View;
import android.view.WindowInsets;
import android.widget.TextView;

import com.termux.app.TermuxActivity;
import com.termux.app.TestApplication;
import com.termux.app.TermuxService;
import com.termux.shared.termux.settings.properties.TermuxAppSharedProperties;
import com.termux.shared.termux.shell.TermuxShellManager;
import com.termux.terminal.TerminalSession;

import org.junit.After;
import org.junit.Before;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.util.ReflectionHelpers;

import java.time.Duration;
import java.util.List;
import java.util.Map;

@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = TestApplication.class,
    qualifiers = "w900dp-h1000dp-mdpi", shadows = TestSessions.NoPty.class)
public abstract class KeyboardNavigationFixture {
    Application app;
    TermuxShellManager manager;
    private ServiceController<TermuxService> service;
    private ActivityController<TermuxActivity> controller;

    @Before public void setUp() {
        app = RuntimeEnvironment.getApplication();
        manager = TermuxShellManager.init(app);
        List.copyOf(manager.mTermuxSessions).forEach(manager::untrackSession);
    }

    TerminalSession session(String name) {
        return TestSessions.register(name, manager);
    }

    View key(TermuxActivity activity, String label) {
        for (int i = 0; i < activity.getExtraKeysView().getChildCount(); i++) {
            View child = activity.getExtraKeysView().getChildAt(i);
            if (label.equals(child.getContentDescription()) ||
                (child instanceof TextView && label.contentEquals(((TextView) child).getText()))) return child;
        }
        throw new AssertionError("Missing key " + label);
    }

    ActivityController<TermuxActivity> start() {
        TermuxAppSharedProperties.init(app);
        service = Robolectric.buildService(TermuxService.class).create();
        Shadows.shadowOf(app).setComponentNameAndServiceForBindService(
            new ComponentName(app, TermuxService.class), service.get().onBind(new Intent(app, TermuxService.class)));
        controller = Robolectric.buildActivity(TermuxActivity.class);
        return controller.setup();
    }

    @After public void tearDown() {
        try {
            if (controller != null) controller.close();
        } finally {
            if (manager != null) List.copyOf(manager.mTermuxSessions).forEach(manager::untrackSession);
            if (service != null) service.destroy();
        }
    }

    // Robolectric models controller requests, but has no IME process to publish the resulting insets.
    boolean imeRequested(TermuxActivity activity) {
        int types = ReflectionHelpers.callInstanceMethod(activity.getWindow().getInsetsController(), "getRequestedVisibleTypes");
        return (types & WindowInsets.Type.ime()) != 0;
    }

    void publishIme(TermuxActivity activity, boolean visible) {
        View decor = activity.getWindow().getDecorView();
        WindowInsets insets = new WindowInsets.Builder(decor.getRootWindowInsets())
            .setVisible(WindowInsets.Type.ime(), visible).build();
        ReflectionHelpers.setField(ReflectionHelpers.callInstanceMethod(decor, "getViewRootImpl"), "mLastWindowInsets", insets);
        decor.dispatchApplyWindowInsets(insets);
    }

    void idle() { Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1)); }

    String input(TerminalSession session) {
        return TestSessions.input(session);
    }

    void withProperty(TermuxActivity activity, String key, Object value, Runnable body) {
        Object properties = ReflectionHelpers.getField(activity.getProperties(), "mSharedProperties");
        Map<String, Object> values = ReflectionHelpers.getField(properties, "mMap");
        Object previous = values.put(key, value);
        try {
            body.run();
        } finally {
            if (previous == null) values.remove(key); else values.put(key, previous);
        }
    }

    void openPairedPanes(TermuxActivity activity, TerminalSession first) {
        View root = activity.findViewById(com.termux.R.id.activity_termux_root_view);
        TestActivities.size(root, 900, 650);
        activity.getTerminalPanes().openBeside(first);
        TestActivities.size(root, 900, 650);
    }
}
