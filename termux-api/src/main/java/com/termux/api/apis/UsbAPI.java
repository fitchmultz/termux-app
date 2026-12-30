package com.termux.api.apis;

import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.os.Bundle;
import android.os.IBinder;
import android.util.JsonWriter;

import com.termux.api.TermuxApiReceiver;
import com.termux.api.util.ResultReturner;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import java.io.IOException;
import java.io.PrintWriter;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public class UsbAPI {

    private static final String LOG_TAG = "UsbAPI";
    protected static final String ACTION_USB_PERMISSION = TermuxConstants.TERMUX_API_PACKAGE_NAME + ".USB_PERMISSION";

    public static void onReceive(final Context context, final Intent intent) {
        onReceive(null, context, intent);
    }

    public static void onReceive(TermuxApiReceiver apiReceiver, final Context context, final Intent intent) {
        Logger.logDebug(LOG_TAG, "onReceive");

        Intent serviceIntent = new Intent(context, UsbService.class);
        serviceIntent.setAction(intent.getAction());
        Bundle extras = intent.getExtras();
        if (extras != null) serviceIntent.putExtras(extras);
        try {
            context.startService(serviceIntent);
        } catch (IllegalStateException | SecurityException e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Failed to start UsbService", e);
            ResultReturner.returnData(apiReceiver != null ? apiReceiver : context, intent,
                out -> out.append("Failed to start USB service: " + e.getMessage() + "\n"));
        }
    }

    public static class UsbService extends Service {

        private static final String LOG_TAG = "UsbService";
        private final ThreadPoolExecutor mThreadPoolExecutor = new ThreadPoolExecutor(1, 1,
            0, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());
        private final Object stateLock = new Object();
        private int activeRequests;
        private int latestStartId;

        @Override
        public IBinder onBind(Intent intent) {
            return null;
        }

        @Override
        public int onStartCommand(Intent intent, int flags, int startId) {
            synchronized (stateLock) {
                latestStartId = startId;
                activeRequests++;
            }

            if (intent == null) {
                finishRequest();
            } else {
                switch (intent.getAction()) {
                    case null -> returnResult(intent, out -> out.append("Missing action\n"));
                    case "list" -> returnResult(intent, new ResultReturner.ResultJsonWriter() {
                        @Override public void writeJson(JsonWriter out) throws IOException {
                            UsbManager manager = getSystemService(UsbManager.class);
                            if (manager == null) {
                                out.beginObject().name("error").value("USB service unavailable").endObject();
                                return;
                            }
                            var devices = manager.getDeviceList();
                            out.beginArray();
                            if (devices != null) {
                                for (String deviceName : devices.keySet()) out.value(deviceName);
                            }
                            out.endArray();
                        }
                    });
                    case "permission" -> submitRequest(new DeviceRequest(intent, false));
                    case "open" -> submitRequest(new DeviceRequest(intent, true));
                    default -> returnResult(intent, out -> out.append("Invalid action: \"" + intent.getAction() + "\"\n"));
                }
            }
            return START_NOT_STICKY;
        }

        private void submitRequest(DeviceRequest request) {
            try {
                mThreadPoolExecutor.execute(request);
            } catch (RejectedExecutionException e) {
                request.cancel();
            }
        }

        private void finishRequest() {
            synchronized (stateLock) {
                if (--activeRequests == 0) stopSelfResult(latestStartId);
            }
        }

        private void returnResult(Intent intent, ResultReturner.ResultWriter result) {
            ResultReturner.returnData(this, intent, result, this::finishRequest);
        }

        @Override
        public void onDestroy() {
            try {
                for (Runnable request : mThreadPoolExecutor.shutdownNow()) {
                    ((DeviceRequest) request).cancel();
                }
            } finally {
                super.onDestroy();
            }
        }

        private final class DeviceRequest implements Runnable {
            private final Intent intent;
            private final boolean open;

            DeviceRequest(Intent intent, boolean open) {
                this.intent = intent;
                this.open = open;
            }

            @Override
            public void run() {
                ResultReturner.ResultWriter result;
                try {
                    result = prepareResult();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    result = out -> out.append("USB request interrupted.\n");
                } catch (Throwable t) {
                    Logger.logStackTraceWithMessage(LOG_TAG, "USB request failed", t);
                    result = out -> out.append(open ? "Open device failed.\n" : "Permission request failed.\n");
                }
                returnResult(intent, result);
            }

            void cancel() {
                returnResult(intent, out -> out.append("USB request canceled.\n"));
            }

            private ResultReturner.ResultWriter prepareResult() throws InterruptedException {
                UsbManager manager = getSystemService(UsbManager.class);
                if (manager == null) return out -> out.append("USB service unavailable.\n");
                var devices = manager.getDeviceList();
                UsbDevice device = devices != null ? devices.get(intent.getStringExtra("device")) : null;
                if (device == null) return out -> out.append("No such device.\n");

                return switch (checkPermission(manager, device, intent.getBooleanExtra("request", false))) {
                    case DENIED -> out -> out.append("Permission denied.\n");
                    case TIMED_OUT -> out -> out.append("Permission request timeout.\n");
                    case GRANTED -> open ? new ResultReturner.WithAncillaryFd() {
                        @Override public void writeResult(PrintWriter out) {
                            openDevice(manager, device, out, this);
                        }
                    } : out -> out.append("Permission granted.\n");
                };
            }
        }

        private static void openDevice(UsbManager manager, UsbDevice device, PrintWriter out,
                ResultReturner.WithAncillaryFd result) {
            try {
                UsbDeviceConnection connection = manager.openDevice(device);
                if (connection != null) {
                    try {
                        int fd = connection.getFileDescriptor();
                        if (fd >= 0) {
                            // sendFd borrows fd via ParcelFileDescriptor.fromFd(fd); connection stays owner of fd.
                            result.sendFd(out, fd);
                            return;
                        }
                    } finally {
                        connection.close();
                    }
                }
            } catch (IOException | RuntimeException e) {
                Logger.logStackTraceWithMessage(LOG_TAG, "Failed to open USB device", e);
            }
            out.append("Open device failed.\n");
        }

        private enum Permission { GRANTED, DENIED, TIMED_OUT }

        private Permission checkPermission(UsbManager manager, UsbDevice device, boolean request)
                throws InterruptedException {
            if (manager.hasPermission(device)) return Permission.GRANTED;
            if (!request) return Permission.DENIED;

            CountDownLatch latch = new CountDownLatch(1);
            AtomicReference<Boolean> result = new AtomicReference<>();
            AtomicBoolean registered = new AtomicBoolean();
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (!ACTION_USB_PERMISSION.equals(intent.getAction())
                            || !device.equals(intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice.class))) {
                        return;
                    }
                    boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                    if (result.compareAndSet(null, granted)) {
                        try {
                            unregisterPermissionReceiver(this, registered);
                        } finally {
                            latch.countDown();
                        }
                    }
                }
            };

            Intent callback = new Intent(ACTION_USB_PERMISSION).setPackage(getPackageName());
            // The framework fills in EXTRA_DEVICE and EXTRA_PERMISSION_GRANTED.
            PendingIntent permissionIntent = PendingIntent.getBroadcast(this, device.getDeviceId(), callback,
                PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            try {
                registerReceiver(receiver, new IntentFilter(ACTION_USB_PERMISSION), Context.RECEIVER_NOT_EXPORTED);
                registered.set(true);
                manager.requestPermission(device, permissionIntent);
                if (!latch.await(30, TimeUnit.SECONDS)) return Permission.TIMED_OUT;
                return Boolean.TRUE.equals(result.get()) ? Permission.GRANTED : Permission.DENIED;
            } finally {
                try {
                    unregisterPermissionReceiver(receiver, registered);
                } finally {
                    permissionIntent.cancel();
                }
            }
        }

        private void unregisterPermissionReceiver(BroadcastReceiver receiver, AtomicBoolean registered) {
            if (registered.compareAndSet(true, false)) unregisterReceiver(receiver);
        }
    }
}
