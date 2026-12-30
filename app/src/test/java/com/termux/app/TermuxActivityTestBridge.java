package com.termux.app;

import org.robolectric.util.ReflectionHelpers;

/** Typed test bridge for activity lifecycle and toolbar setup. */
public final class TermuxActivityTestBridge {

    private TermuxActivityTestBridge() {}

    public static void markStarted(TermuxActivity activity) {
        activity.markStartedForTest();
    }

    public static void markCreated(TermuxActivity activity) {
        activity.markCreatedForTest();
    }

    public static void initializeToolbar(TermuxActivity activity) {
        ReflectionHelpers.<TermuxActivityChrome>getField(activity, "mChrome").setTerminalToolbarView(null);
    }

}
