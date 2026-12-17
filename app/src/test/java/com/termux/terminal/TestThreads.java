package com.termux.terminal;

import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;

final class TestThreads {
    private TestThreads() {}

    /** Both the empty queue read and the reader join use untimed Object.wait(). */
    static void awaitWaiting(Thread worker) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (worker.isAlive() && worker.getState() != Thread.State.WAITING && System.nanoTime() < deadline)
            Thread.yield();
        assertEquals(worker.getName(), Thread.State.WAITING, worker.getState());
    }
}
