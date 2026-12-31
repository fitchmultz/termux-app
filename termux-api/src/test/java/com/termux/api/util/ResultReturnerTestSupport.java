package com.termux.api.util;

import android.app.Activity;
import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Intent;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Bundle;
import android.os.Looper;

import org.junit.After;
import org.junit.Before;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowBroadcastPendingResult;
import org.robolectric.util.ReflectionHelpers;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public abstract class ResultReturnerTestSupport {
    protected static final ExecutorService DIRECT_EXECUTOR = new AbstractExecutorService() {
        @Override public void shutdown() {}
        @Override public List<Runnable> shutdownNow() { return List.of(); }
        @Override public boolean isShutdown() { return false; }
        @Override public boolean isTerminated() { return false; }
        @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }
        @Override public void execute(Runnable command) { command.run(); }
    };

    protected Application app;
    protected final List<String> notifications = Collections.synchronizedList(new ArrayList<>());

    @Before
    public void setUp() {
        app = RuntimeEnvironment.getApplication();
        ResultReturner.resetTestHooks();
        ResultReturner.errorNotifier = (ctx, logTag, title, header, message, t) ->
            notifications.add(t.getClass().getSimpleName() + ":" + t.getMessage());
    }

    @After
    public void tearDown() {
        ResultReturner.resetTestHooks();
    }

    static class FakeLocalSocket extends LocalSocket {
        final ByteArrayOutputStream output = new ByteArrayOutputStream();
        final List<FileDescriptor[]> sentFdCalls = Collections.synchronizedList(new ArrayList<>());
        final AtomicInteger setSoTimeoutValue = new AtomicInteger(-1);
        final AtomicInteger closeCalls = new AtomicInteger();
        final CompletableFuture<Void> outputShutdown = new CompletableFuture<>();
        final CountDownLatch closedLatch = new CountDownLatch(1);
        volatile IOException connectError;
        volatile IOException writeError;
        volatile InputStream inputStream = new ByteArrayInputStream(new byte[0]);
        volatile boolean closeWriterThrows;

        @Override
        public void connect(LocalSocketAddress endpoint) throws IOException {
            if (connectError != null) throw connectError;
        }

        @Override
        public void setSoTimeout(int n) {
            setSoTimeoutValue.set(n);
        }

        @Override
        public void setFileDescriptorsForSend(FileDescriptor[] fds) {
            sentFdCalls.add(fds);
        }

        @Override
        public OutputStream getOutputStream() {
            return new OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    if (writeError != null) throw writeError;
                    output.write(b);
                }

                @Override
                public void flush() throws IOException {
                    if (writeError != null) throw writeError;
                }

                @Override
                public void close() throws IOException {
                    if (closeWriterThrows) throw new IOException("writer close failed");
                }
            };
        }

        @Override
        public InputStream getInputStream() {
            return inputStream;
        }

        @Override
        public void shutdownInput() {}

        @Override
        public void shutdownOutput() { outputShutdown.complete(null); }

        @Override
        public void close() throws IOException {
            closeCalls.incrementAndGet();
            closedLatch.countDown();
        }
    }

    public static class TrackingActivity extends Activity {
        final AtomicBoolean finishOnMain = new AtomicBoolean(false);
        final AtomicInteger finishCalls = new AtomicInteger();

        @Override
        public void finish() {
            finishOnMain.set(Looper.myLooper() == Looper.getMainLooper());
            finishCalls.incrementAndGet();
            super.finish();
        }
    }

    static final class OrderedReceiverHarness {
        final BroadcastReceiver receiver;
        final BroadcastReceiver.PendingResult pendingResult;
        final ShadowBroadcastPendingResult shadowPending;

        OrderedReceiverHarness() {
            this.receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(android.content.Context context, Intent intent) {}
            };
            this.pendingResult = ReflectionHelpers.callStaticMethod(
                ShadowBroadcastPendingResult.class, "create",
                ReflectionHelpers.ClassParameter.from(int.class, -99),
                ReflectionHelpers.ClassParameter.from(String.class, null),
                ReflectionHelpers.ClassParameter.from(Bundle.class, null),
                ReflectionHelpers.ClassParameter.from(boolean.class, true)
            );
            ReflectionHelpers.setField(this.receiver, "mPendingResult", this.pendingResult);
            this.shadowPending = Shadow.extract(this.pendingResult);
        }

        boolean isFinished() {
            return shadowPending.getFuture().isDone();
        }

        int resultCode() {
            return pendingResult.getResultCode();
        }
    }
}
