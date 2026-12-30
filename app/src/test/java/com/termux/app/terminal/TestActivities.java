package com.termux.app.terminal;

import android.app.Activity;
import android.view.View;

import com.termux.app.TermuxActivity;
import com.termux.app.TermuxActivityTestBridge;

import org.junit.rules.ExternalResource;
import org.robolectric.Robolectric;
import org.robolectric.android.controller.ActivityController;

import java.util.ArrayDeque;
import java.util.Deque;

/** Close test activities in reverse creation order, including after failed assertions. */
public final class TestActivities extends ExternalResource {
    private final Deque<ActivityController<?>> controllers = new ArrayDeque<>();

    public <T extends Activity> ActivityController<T> build(Class<T> type) {
        ActivityController<T> controller = Robolectric.buildActivity(type);
        controllers.push(controller);
        return controller;
    }

    @Override protected void after() {
        while (!controllers.isEmpty()) controllers.pop().close();
    }

    static void size(View view, int width, int height) {
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
        view.layout(0, 0, width, height);
    }

    /** Between onStart() and onStop(). */
    static void markStarted(TermuxActivity activity) {
        TermuxActivityTestBridge.markStarted(activity);
    }

    /** Between onStop() and onStart(). */
    static void markCreated(TermuxActivity activity) {
        TermuxActivityTestBridge.markCreated(activity);
    }
}
