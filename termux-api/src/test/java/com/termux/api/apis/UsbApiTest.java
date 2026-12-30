package com.termux.api.apis;

import android.app.Application;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.net.LocalSocket;
import android.os.Looper;
import android.os.ParcelFileDescriptor;

import com.termux.api.util.ResultReturner;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowParcelFileDescriptor;
import org.robolectric.shadows.ShadowUsbManager;
import org.robolectric.util.ReflectionHelpers;

import java.io.FileDescriptor;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = {
    UsbApiTest.CommandIO.class, UsbApiTest.UsbHost.class, UsbApiTest.Connection.class,
    UsbApiTest.DeviceIds.class, UsbApiTest.Descriptor.class
})
public class UsbApiTest {
    private static final String DEVICE = "/dev/bus/usb/001/002";
    private static final String OTHER_DEVICE = "/dev/bus/usb/001/003";
    private final Application app = RuntimeEnvironment.getApplication();

    @After public void reset() {
        CommandIO.replies.clear();
        UsbHost.permissionRequests.clear();
        UsbHost.throwOnLookup = false;
        UsbHost.granted = true;
        Descriptor.events.clear();
        Descriptor.failDuplication = false;
    }

    @Test public void openSendsOnlyTheDuplicateAndClosesBothOwners() throws Exception {
        var controller = Robolectric.buildService(UsbAPI.UsbService.class).create();
        try {
            controller.get().onStartCommand(request("open"), 0, 1);
            assertEquals("@", reply().text());
            assertEquals(3, Descriptor.events.size());
            assertTrue(Descriptor.events.indexOf("dup:42") < Descriptor.events.indexOf("usbClose:42"));
            assertTrue(Descriptor.events.indexOf("dup:42") < Descriptor.events.indexOf("pfdClose:77"));
            assertEquals(1, Descriptor.events.stream().filter("usbClose:42"::equals).count());
            assertEquals(1, Descriptor.events.stream().filter("pfdClose:77"::equals).count());
            assertFalse(Descriptor.events.stream().anyMatch(e -> e.startsWith("adopt:")));
        } finally {
            controller.destroy();
        }
    }

    @Test public void failedDuplicationClosesConnectionAndWritesOpenFailure() throws Exception {
        Descriptor.failDuplication = true;
        var controller = Robolectric.buildService(UsbAPI.UsbService.class).create();
        try {
            controller.get().onStartCommand(request("open"), 0, 1);
            assertEquals("Open device failed.\n", reply().text());
            assertEquals(List.of("dup:42", "usbClose:42"), Descriptor.events);
        } finally {
            controller.destroy();
        }
    }

    @Test public void idleServiceStopsAfterAllResultsFinishUsingLatestStartId() throws Exception {
        var controller = Robolectric.buildService(UsbAPI.UsbService.class).create();
        try {
            var service = controller.get();
            assertEquals(UsbAPI.UsbService.START_NOT_STICKY, service.onStartCommand(request("list"), 0, 1));
            var listed = reply();
            assertTrue(listed.text().contains(DEVICE));
            service.onStartCommand(new Intent("bad-action"), 0, 2);
            var invalid = reply();
            assertEquals("Invalid action: \"bad-action\"\n", invalid.text());
            invalid.finished().run();
            assertFalse(shadowOf(service).isStoppedBySelf());
            listed.finished().run();
            assertEquals(2, shadowOf(service).getStopSelfResultId());
        } finally {
            controller.destroy();
        }
    }

    @Test public void nullRestartStopsWithoutDispatchingAnApiResult() {
        var controller = Robolectric.buildService(UsbAPI.UsbService.class).create();
        try {
            var service = controller.get();
            assertEquals(UsbAPI.UsbService.START_NOT_STICKY, service.onStartCommand(null, 0, 3));
            assertEquals(3, shadowOf(service).getStopSelfResultId());
            assertTrue(CommandIO.replies.isEmpty());
        } finally {
            controller.destroy();
        }
    }

    @Test public void permissionAndOpenWorkerExceptionsReplyAndReleaseService() throws Exception {
        UsbHost.throwOnLookup = true;
        var controller = Robolectric.buildService(UsbAPI.UsbService.class).create();
        try {
            var service = controller.get();
            service.onStartCommand(request("permission"), 0, 1);
            assertTrue(replyAndFinish().contains("failed"));
            assertEquals(1, shadowOf(service).getStopSelfResultId());
            service.onStartCommand(request("open"), 0, 2);
            assertTrue(replyAndFinish().contains("failed"));
            assertEquals(2, shadowOf(service).getStopSelfResultId());
        } finally {
            controller.destroy();
        }
    }

    @Test public void usbPermissionIgnoresOtherDevicesAndUsesDeviceScopedPendingIntents() throws Exception {
        UsbHost.granted = false;
        var controller = Robolectric.buildService(UsbAPI.UsbService.class).create();
        try {
            var service = controller.get();
            service.onStartCommand(request("permission").putExtra("request", true), 0, 1);
            PendingIntent first = UsbHost.permissionRequests.poll(2, TimeUnit.SECONDS);
            assertNotNull(first);
            sendPermission(first, OTHER_DEVICE, false);
            // A wrong-device callback must leave the receiver registered for the correct result.
            assertEquals(1, permissionReceiverCount());
            sendPermission(first, DEVICE, true);
            assertEquals("Permission granted.\n", replyAndFinish());
            assertEquals(0, permissionReceiverCount());

            service.onStartCommand(request("permission").putExtra("request", true).putExtra("device", OTHER_DEVICE), 0, 2);
            PendingIntent second = UsbHost.permissionRequests.poll(2, TimeUnit.SECONDS);
            assertNotNull(second);
            assertNotEquals(shadowOf(first).getRequestCode(), shadowOf(second).getRequestCode());
            assertEquals(PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT, shadowOf(second).getFlags());
            sendPermission(second, OTHER_DEVICE, false);
            assertEquals("Permission denied.\n", replyAndFinish());
        } finally {
            controller.destroy();
        }
    }

    @Test public void destroyInterruptsPermissionWaitAndRepliesToQueuedOpen() throws Exception {
        UsbHost.granted = false;
        var controller = Robolectric.buildService(UsbAPI.UsbService.class).create();
        controller.get().onStartCommand(request("permission").putExtra("request", true), 0, 1);
        assertNotNull(UsbHost.permissionRequests.poll(2, TimeUnit.SECONDS));
        controller.get().onStartCommand(request("open"), 0, 2);
        controller.destroy();
        var replies = List.of(reply(), reply());
        assertTrue(replies.stream().anyMatch(reply ->
            reply.text().equals("USB request interrupted.\n") && reply.interrupted()));
        assertTrue(replies.stream().anyMatch(reply -> reply.text().equals("USB request canceled.\n")));
        for (var reply : replies) reply.finished().run();
        assertEquals(0, permissionReceiverCount());
    }

    private long permissionReceiverCount() {
        return shadowOf(app).getRegisteredReceivers().stream()
            .filter(wrapper -> wrapper.intentFilter.hasAction(UsbAPI.ACTION_USB_PERMISSION))
            .count();
    }

    @Test public void onReceiveCatchesStartServiceRestrictionsAndReturnsCliError() throws Exception {
        android.content.ContextWrapper restrictedContext = new android.content.ContextWrapper(app) {
            @Override public android.content.ComponentName startService(Intent service) {
                throw new IllegalStateException("Not allowed to start service in background");
            }
        };
        com.termux.api.TermuxApiReceiver receiver = new com.termux.api.TermuxApiReceiver();
        UsbAPI.onReceive(receiver, restrictedContext, request("list"));
        var reply1 = reply();
        assertSame(receiver, reply1.owner());
        assertTrue(reply1.text().contains("Failed to start USB service"));

        android.content.ContextWrapper deniedContext = new android.content.ContextWrapper(app) {
            @Override public android.content.ComponentName startService(Intent service) {
                throw new SecurityException("Permission denied to start service");
            }
        };
        UsbAPI.onReceive(deniedContext, request("open"));
        var reply2 = reply();
        assertSame(deniedContext, reply2.owner());
        assertTrue(reply2.text().contains("Failed to start USB service"));
    }

    public static class NullUsbManagerService extends UsbAPI.UsbService {
        @Override public Object getSystemService(String name) {
            if (USB_SERVICE.equals(name)) return null;
            return super.getSystemService(name);
        }
    }

    @Test public void nullUsbManagerReturnsErrorsAndStopsService() throws Exception {
        var controller = Robolectric.buildService(NullUsbManagerService.class).create();
        try {
            var service = controller.get();
            service.onStartCommand(request("list"), 0, 1);
            assertTrue(replyAndFinish().contains("USB service unavailable"));
            assertEquals(1, shadowOf(service).getStopSelfResultId());

            service.onStartCommand(request("permission"), 0, 2);
            assertTrue(replyAndFinish().contains("USB service unavailable"));
            assertEquals(2, shadowOf(service).getStopSelfResultId());

            service.onStartCommand(request("open"), 0, 3);
            assertTrue(replyAndFinish().contains("USB service unavailable"));
            assertEquals(3, shadowOf(service).getStopSelfResultId());
        } finally {
            controller.destroy();
        }
    }

    private static Intent request(String action) {
        return new Intent(action).putExtra("device", DEVICE);
    }

    private void sendPermission(PendingIntent pending, String deviceName, boolean granted) throws Exception {
        pending.send(app, 0, new Intent().putExtra(UsbManager.EXTRA_DEVICE, device(deviceName))
            .putExtra(UsbManager.EXTRA_PERMISSION_GRANTED, granted));
        shadowOf(Looper.getMainLooper()).idle();
    }

    private static UsbDevice device(String name) {
        UsbDevice device = Shadow.newInstanceOf(UsbDevice.class);
        ReflectionHelpers.setField(device, "mName", name);
        return device;
    }

    private static CommandIO.Reply reply() throws InterruptedException {
        var reply = CommandIO.replies.poll(2, TimeUnit.SECONDS);
        assertNotNull("CLI reply", reply);
        return reply;
    }

    private static String replyAndFinish() throws InterruptedException {
        var reply = reply();
        reply.finished().run();
        return reply.text();
    }

    @Implements(UsbManager.class)
    public static class UsbHost extends ShadowUsbManager {
        static final BlockingQueue<PendingIntent> permissionRequests = new LinkedBlockingQueue<>();
        static boolean throwOnLookup;
        static boolean granted = true;

        @Implementation protected HashMap<String, UsbDevice> getDeviceList() {
            if (throwOnLookup) throw new AssertionError("USB service died");
            return new HashMap<>(java.util.Map.of(DEVICE, device(DEVICE), OTHER_DEVICE, device(OTHER_DEVICE)));
        }

        @Implementation protected boolean hasPermission(UsbDevice device) { return granted; }

        @Implementation protected void requestPermission(UsbDevice device, PendingIntent permission) {
            permissionRequests.add(permission);
        }

        @Implementation protected UsbDeviceConnection openDevice(UsbDevice device) {
            return Shadow.newInstanceOf(UsbDeviceConnection.class);
        }
    }

    @Implements(UsbDevice.class)
    public static class DeviceIds {
        @org.robolectric.annotation.RealObject UsbDevice realDevice;

        @Implementation protected int getDeviceId() { return DEVICE.equals(realDevice.getDeviceName()) ? 1002 : 1003; }
    }

    @Implements(UsbDeviceConnection.class)
    public static class Connection {
        @Implementation protected int getFileDescriptor() { return 42; }
        @Implementation protected void close() { Descriptor.events.add("usbClose:42"); }
    }

    @Implements(ParcelFileDescriptor.class)
    public static class Descriptor extends ShadowParcelFileDescriptor {
        static final List<String> events = new CopyOnWriteArrayList<>();
        static boolean failDuplication;
        private int fd;

        @Implementation protected static ParcelFileDescriptor fromFd(int original) throws IOException {
            events.add("dup:" + original);
            if (failDuplication) throw new IOException("fd limit");
            return descriptor(77);
        }

        @Implementation protected static ParcelFileDescriptor adoptFd(int fd) {
            events.add("adopt:" + fd);
            return descriptor(fd);
        }

        private static ParcelFileDescriptor descriptor(int fd) {
            ParcelFileDescriptor pfd = Shadow.newInstanceOf(ParcelFileDescriptor.class);
            ((Descriptor) Shadow.extract(pfd)).fd = fd;
            return pfd;
        }

        @Implementation protected int detachFd() { return fd; }
        @Implementation protected FileDescriptor getFileDescriptor() { return new FileDescriptor(); }
        @Implementation protected void close() { events.add("pfdClose:" + fd); }
    }

    @Implements(value = ResultReturner.class, isInAndroidSdk = false)
    public static class CommandIO {
        record Reply(Object owner, String text, Runnable finished, boolean interrupted) {}
        static final BlockingQueue<Reply> replies = new LinkedBlockingQueue<>();

        @Implementation protected static void returnData(BroadcastReceiver receiver, Context context, Intent intent,
                ResultReturner.ResultWriter writer, Runnable finished) throws Exception {
            StringWriter output = new StringWriter();
            if (writer instanceof ResultReturner.WithAncillaryFd ancillary) {
                try (LocalSocket socket = new LocalSocket()) {
                    ancillary.setOutputSocketForFds(socket);
                    try {
                        writer.writeResult(new PrintWriter(output));
                    } finally {
                        ancillary.cleanupFds();
                    }
                }
            } else {
                writer.writeResult(new PrintWriter(output));
            }
            Object owner = receiver != null ? receiver : context;
            Runnable onFinished = finished != null ? finished : () -> {};
            replies.add(new Reply(owner, output.toString(), onFinished, Thread.currentThread().isInterrupted()));
        }
    }
}
