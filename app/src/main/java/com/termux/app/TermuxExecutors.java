package com.termux.app;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Factory for named single-thread daemon executors with bounded idle thread lifetimes. */
public final class TermuxExecutors {
    private TermuxExecutors() {}

    public static ExecutorService newSingleDaemonExecutor(String name) {
        return newSingleDaemonExecutor(name, Integer.MAX_VALUE);
    }

    public static ExecutorService newSingleDaemonExecutor(String name, int queueCapacity) {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
            1, 1, 5L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(queueCapacity), runnable -> {
                Thread thread = new Thread(runnable, name);
                thread.setDaemon(true);
                return thread;
            });
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }
}
