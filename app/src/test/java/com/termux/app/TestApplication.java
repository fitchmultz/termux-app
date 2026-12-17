package com.termux.app;

/** Retain the real application-owned state without starting Termux's process services. */
public final class TestApplication extends TermuxApplication {
    @Override public void onCreate() {}
}
