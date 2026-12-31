package com.termux.api.util;

import android.app.Application;
import android.content.Intent;
import android.os.ParcelFileDescriptor;
import android.util.JsonWriter;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowParcelFileDescriptor;

import java.io.FileDescriptor;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = ResultReturnerTest.FakePfdShadow.class)
public class ResultReturnerTest extends ResultReturnerTestSupport {

    @After
    public void resetDescriptors() {
        FakePfdShadow.events.clear();
    }

    @Implements(ParcelFileDescriptor.class)
    public static class FakePfdShadow extends ShadowParcelFileDescriptor {
        static final List<String> events = Collections.synchronizedList(new ArrayList<>());
        private int fd;

        @Implementation
        protected static ParcelFileDescriptor fromFd(int original) {
            events.add("fromFd:" + original);
            ParcelFileDescriptor pfd = Shadow.newInstanceOf(ParcelFileDescriptor.class);
            ((FakePfdShadow) Shadow.extract(pfd)).fd = original + 100;
            return pfd;
        }

        @Implementation
        protected static ParcelFileDescriptor adoptFd(int fd) {
            events.add("adoptFd:" + fd);
            ParcelFileDescriptor pfd = Shadow.newInstanceOf(ParcelFileDescriptor.class);
            ((FakePfdShadow) Shadow.extract(pfd)).fd = fd;
            return pfd;
        }

        @Implementation
        protected FileDescriptor getFileDescriptor() {
            return new FileDescriptor();
        }

        @Implementation
        protected void close() {
            events.add("close:" + fd);
        }
    }

    @Test
    public void ancillaryFdIsBorrowedAndReleasedOnWriterFailure() throws Exception {
        ResultReturner.WithAncillaryFd noSocketWriter = new ResultReturner.WithAncillaryFd() {
            @Override
            public void writeResult(PrintWriter out) {}
        };
        assertThrows(IllegalStateException.class, () -> noSocketWriter.sendFd(new PrintWriter(new StringWriter()), 5));
        assertTrue("Must not duplicate FD when outputSocket is null", FakePfdShadow.events.isEmpty());

        FakeLocalSocket socket = new FakeLocalSocket();
        ResultReturner.socketFactory = () -> socket;
        ResultReturner.resultExecutor = DIRECT_EXECUTOR;

        Intent intent = new Intent().putExtra("socket_output", "ancillary-test");
        ResultReturner.WithAncillaryFd throwingWriter = new ResultReturner.WithAncillaryFd() {
            @Override
            public void writeResult(PrintWriter out) throws Exception {
                sendFd(out, 11);
                throw new RuntimeException("boom after sendFd");
            }
        };

        ResultReturner.returnData(app, intent, throwingWriter);

        assertEquals(2, socket.sentFdCalls.size());
        assertNotNull("First call must set FD array", socket.sentFdCalls.get(0));
        assertNull("finally must clear FD array with null", socket.sentFdCalls.get(1));
        assertEquals(List.of("fromFd:11", "close:111"), FakePfdShadow.events);
        assertFalse("Must never call adoptFd", FakePfdShadow.events.stream().anyMatch(e -> e.startsWith("adoptFd")));

        // Calling cleanupFds again must be idempotent (no double-close).
        throwingWriter.cleanupFds();
        assertEquals(List.of("fromFd:11", "close:111"), FakePfdShadow.events);
    }

    @Test
    public void brokenPipeFailsAndSocketClosesEvenWhenWriterCloseThrows() {
        FakeLocalSocket socket = new FakeLocalSocket();
        socket.writeError = new IOException("Broken pipe");
        socket.closeWriterThrows = true;
        ResultReturner.socketFactory = () -> socket;
        ResultReturner.resultExecutor = DIRECT_EXECUTOR;

        OrderedReceiverHarness harness = new OrderedReceiverHarness();
        Intent intent = new Intent().putExtra("socket_output", "write-err-test");

        ResultReturner.returnData(harness.receiver, app, intent, out -> out.print("payload"));

        assertTrue("PendingResult must be finished", harness.isFinished());
        assertEquals("checkError() must fail the result with code 1", 1, harness.resultCode());
        assertEquals("outputSocket must still close even if writer.close() throws", 1, socket.closeCalls.get());
        assertTrue("Writer failure must notify",
            notifications.stream().anyMatch(n -> n.contains("Failed to write command result")));
    }

    @Test
    public void handlerCloseSucceedsOnlyWhenItsSocketIsHealthy() {
        FakeLocalSocket healthySocket = new FakeLocalSocket();
        ResultReturner.socketFactory = () -> healthySocket;
        ResultReturner.resultExecutor = DIRECT_EXECUTOR;

        OrderedReceiverHarness okHarness = new OrderedReceiverHarness();
        ResultReturner.returnData(okHarness.receiver, app, new Intent().putExtra("socket_output", "close-ok"), out -> {
            out.print("sensor-ok");
            out.flush();
            out.close();
        });

        assertTrue(okHarness.isFinished());
        assertEquals("Handler calling out.close() must succeed with code 0", 0, okHarness.resultCode());
        assertTrue("No spurious error notification expected: " + notifications, notifications.isEmpty());
        assertEquals("sensor-ok", healthySocket.output.toString(StandardCharsets.UTF_8));
        assertEquals(1, healthySocket.closeCalls.get());

        // Broken pipe must still fail even when the handler calls out.close().
        FakeLocalSocket brokenSocket = new FakeLocalSocket();
        brokenSocket.writeError = new IOException("Broken pipe");
        ResultReturner.socketFactory = () -> brokenSocket;

        OrderedReceiverHarness failHarness = new OrderedReceiverHarness();
        ResultReturner.returnData(failHarness.receiver, app, new Intent().putExtra("socket_output", "close-fail"), out -> {
            out.print("sensor-ok");
            out.flush();
            out.close();
        });

        assertTrue(failHarness.isFinished());
        assertEquals("Underlying broken pipe must still fail with code 1", 1, failHarness.resultCode());
        assertTrue("Broken pipe must notify",
            notifications.stream().anyMatch(n -> n.contains("Failed to write command result")));
    }

    @Test
    public void jsonWriterClosePreservesResultAndRecordTerminator() throws Exception {
        FakeLocalSocket socket = new FakeLocalSocket();
        ResultReturner.socketFactory = () -> socket;
        ResultReturner.resultExecutor = DIRECT_EXECUTOR;

        OrderedReceiverHarness harness = new OrderedReceiverHarness();
        Intent intent = new Intent().putExtra("socket_output", "json-test");

        ResultReturner.returnData(harness.receiver, app, intent, new ResultReturner.ResultJsonWriter() {
            @Override
            public void writeJson(JsonWriter out) throws Exception {
                out.beginObject().name("ok").value(true).endObject();
                // Mirrors VolumeAPI calling out.close() on JsonWriter
                out.close();
            }
        });

        assertTrue(harness.isFinished());
        assertEquals("Must succeed with result code 0 (no checkError from closed PrintWriter)", 0, harness.resultCode());
        assertTrue("No error notification expected: " + notifications, notifications.isEmpty());
        String written = socket.output.toString(StandardCharsets.UTF_8);
        assertTrue(new JSONObject(written).getBoolean("ok"));
        assertTrue("CLI JSON result must end with a newline", written.endsWith("\n"));
    }

    @Test
    public void spoofedCompletionMarkerIsIgnoredButRepeatedIntentIsRejected() {
        FakeLocalSocket socket = new FakeLocalSocket();
        ResultReturner.socketFactory = () -> socket;
        ResultReturner.resultExecutor = DIRECT_EXECUTOR;

        Intent spoofed = new Intent()
            .putExtra("socket_output", "spoof-test")
            .putExtra(ResultReturner.__RETURN_DATA_CALLED_EXTRA, true);

        Intent copied = new Intent();
        ResultReturner.copyIntentExtras(spoofed, copied);
        assertFalse("copyIntentExtras must not copy __return_data_called",
            copied.hasExtra(ResultReturner.__RETURN_DATA_CALLED_EXTRA));

        OrderedReceiverHarness harness = new OrderedReceiverHarness();
        ResultReturner.returnData(harness.receiver, app, spoofed, out -> out.print("first"));
        assertTrue(harness.isFinished());
        assertEquals("First call with spoofed extra must succeed", 0, harness.resultCode());
        assertFalse("__return_data_called must be stripped from intent",
            spoofed.hasExtra(ResultReturner.__RETURN_DATA_CALLED_EXTRA));
        assertTrue(notifications.isEmpty());

        // Second call with the exact same Intent instance MUST be caught as a duplicate.
        ResultReturner.returnData(harness.receiver, app, spoofed, out -> out.print("second"));
        assertEquals("Repeated call must not write another result", "first", socket.output.toString(StandardCharsets.UTF_8));
        assertTrue("Duplicate call on same Intent must trigger IllegalStateException notification",
            notifications.stream().anyMatch(n -> n.contains("IllegalStateException")));
    }

    @Test
    public void onlyUnreachableClientConnectErrorsAreSilent() {
        record ConnectCase(String message, Boolean clientAlive, boolean notifyUser) {}
        List<ConnectCase> cases = List.of(
            new ConnectCase("No such file or directory", false, false),
            new ConnectCase("Connection refused", null, false),
            new ConnectCase("No such file or directory", true, true),
            new ConnectCase("Permission denied", false, true)
        );

        ResultReturner.resultExecutor = DIRECT_EXECUTOR;
        for (ConnectCase boundary : cases) {
            notifications.clear();
            FakeLocalSocket socket = new FakeLocalSocket();
            socket.connectError = new IOException(boundary.message());
            ResultReturner.socketFactory = () -> socket;
            ResultReturner.apiServerAliveChecker = (ctx, intent, log) -> boundary.clientAlive();
            ResultReturner.returnData(app, new Intent().putExtra("socket_output", "connect-error"), out -> {});
            assertEquals(boundary.toString(), boundary.notifyUser() ? 1 : 0, notifications.size());
        }

        notifications.clear();
        ResultReturner.socketFactory = FakeLocalSocket::new;
        ResultReturner.apiServerAliveChecker = (ctx, intent, log) -> false;
        ResultReturner.returnData(app, new Intent().putExtra("socket_output", "write-error"), out -> {
            throw new IOException("Connection refused");
        });
        assertEquals("Post-connect writer error must not be suppressed", 1, notifications.size());
    }
}
