package com.termux.api;

import android.app.Application;
import android.net.LocalSocket;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class)
public class SocketListenerTest {

    @After
    public void tearDown() {
        Thread.interrupted();
    }

    @Test
    public void acceptErrorBacksOffRateLimitsAndResetsOnSuccess() {
        List<Long> sleeps = new ArrayList<>();
        List<String> logged = new ArrayList<>();
        AtomicInteger acceptCalls = new AtomicInteger();

        SocketListener.AcceptSource source = () -> {
            int step = acceptCalls.incrementAndGet();
            if (step <= 7) {
                throw new IOException("accept failed");
            }
            if (step == 8) {
                throw new IOException("too many open files");
            }
            if (step == 9) {
                return new LocalSocket();
            }
            throw new IOException("accept failed again");
        };

        SocketListener.ConnectionHandler handler = con -> {
            throw new IOException("client broken pipe");
        };

        SocketListener.BackoffSleeper sleeper = millis -> {
            sleeps.add(millis);
            if (sleeps.size() >= 9) {
                throw new InterruptedException("stop test loop");
            }
        };

        SocketListener.ErrorLogger logger = (message, error) ->
            logged.add(message + ":" + error.getMessage());

        try {
            SocketListener.runAcceptLoop(source, handler, sleeper, logger);
            assertTrue("Loop must preserve interrupt flag on InterruptedException",
                Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }

        // 7 identical errors -> exponential backoff capped at 1000ms, 8th error -> 1000ms,
        // 9th call succeeds (client IO error triggers NO accept backoff), 10th error resets to 50ms.
        assertEquals(Arrays.asList(50L, 100L, 200L, 400L, 800L, 1000L, 1000L, 1000L, 50L), sleeps);
        assertEquals(Arrays.asList(
            "Connection accept error:accept failed",
            "Connection accept error:too many open files",
            "Connection error:client broken pipe",
            "Connection accept error:accept failed again"
        ), logged);
    }
}
