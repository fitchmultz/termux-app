package com.termux.api.apis;

import android.Manifest;
import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.os.Handler;
import android.os.Looper;
import android.util.Size;
import android.view.Surface;

import com.termux.api.TermuxApiReceiver;
import com.termux.api.util.ResultReturner;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowCameraCharacteristics;
import org.robolectric.shadows.ShadowCameraDeviceImpl;
import org.robolectric.shadows.ShadowCameraManager;
import org.robolectric.shadows.ShadowSystemClock;
import org.robolectric.shadows.StreamConfigurationMapBuilder;
import org.robolectric.util.ReflectionHelpers;

import java.io.File;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = {
    CameraAndTorchApiHardeningTest.Output.class, CameraAndTorchApiHardeningTest.CameraHal.class,
    CameraAndTorchApiHardeningTest.FakeDevice.class, CameraAndTorchApiHardeningTest.FakeCaptureSession.class
})
public class CameraAndTorchApiHardeningTest {
    private final Application app = RuntimeEnvironment.getApplication();

    @Before public void resetCameraHal() {
        shadowOf(app).grantPermissions(Manifest.permission.CAMERA);
        CameraHal.openFailure = false;
        CameraHal.disconnect = false;
        CameraHal.dropOpenCallback = false;
        CameraHal.torchFailure = false;
        CameraHal.cameraLooper = null;
        CameraHal.delayedOpenExecutor = null;
        CameraHal.delayedOpenCallback = null;
        CameraHal.delayedCameraId = null;
        FakeDevice.closed = false;
        FakeDevice.closedLatch = null;
        FakeDevice.failConfiguration = false;
        FakeDevice.previewSurface = null;
        FakeCaptureSession.closed = false;
        Output.stdout = null;
    }

    @Test public void cameraOpenFailureIsPrinted() throws Exception {
        CameraHal.openFailure = true;
        assertTrue(takePhoto().contains("ERROR: "));
        assertTrue(Output.stdout.contains("camera disabled"));
    }

    @Test public void disconnectClosesDeviceAndReturnsError() throws Exception {
        CameraHal.disconnect = true;
        assertTrue(takePhoto().contains("ERROR: "));
        assertTrue(Output.stdout.contains("disconnected"));
        assertTrue(FakeDevice.closed);
    }

    @Test public void cameraWithNoCallbackTimesOut() throws Exception {
        CameraHal.dropOpenCallback = true;
        assertEquals("ERROR: Timed out waiting for a camera image\n", takePhoto());
    }

    @Test public void lateOnOpenedAfterWatchdogTimeoutImmediatelyClosesDevice() throws Exception {
        CameraHal.dropOpenCallback = true;
        CountDownLatch closedLatch = new CountDownLatch(1);
        FakeDevice.closedLatch = closedLatch;

        assertEquals("ERROR: Timed out waiting for a camera image\n", takePhoto());
        assertFalse("Device must not be marked closed before late callback arrives", FakeDevice.closed);
        assertNotNull("openCamera must provide a live executor for camera open callbacks",
            CameraHal.delayedOpenExecutor);
        assertNotNull(CameraHal.delayedOpenCallback);

        // Deliver late onOpened after watchdog timeout has already quit the per-request capture looper.
        CameraDevice lateDevice = CameraHal.createFakeDevice(CameraHal.delayedCameraId);
        CameraHal.delayedOpenExecutor.execute(() -> CameraHal.delayedOpenCallback.onOpened(lateDevice));

        assertTrue("Late onOpened after watchdog timeout must immediately close CameraDevice",
            closedLatch.await(3, TimeUnit.SECONDS));
        assertTrue(FakeDevice.closed);
        assertEquals("ERROR: Timed out waiting for a camera image\n", Output.stdout);
    }

    @Test public void cameraWithoutJpegOutputClosesDeviceAndReturnsSetupError() throws Exception {
        addCamera(false);
        assertEquals("ERROR: Camera does not support JPEG capture\n", takePhoto());
        assertTrue(FakeDevice.closed);
    }

    @Test public void configurationFailureClosesSessionAndReleasesPreviewSurface() throws Exception {
        addCamera(true);
        FakeDevice.failConfiguration = true;

        assertEquals("ERROR: Could not configure camera capture session\n", takePhoto());
        assertTrue(FakeDevice.closed);
        assertTrue(FakeCaptureSession.closed);
        assertFalse(FakeDevice.previewSurface.isValid());
    }

    @Test public void captureFailureReturnsWithoutWaitingForAnImage() throws Exception {
        addCamera(true);

        assertEquals("ERROR: Camera capture failed (reason 0)\n", takePhoto());
        assertTrue(FakeDevice.closed);
        assertTrue(FakeCaptureSession.closed);
        assertFalse(FakeDevice.previewSurface.isValid());
    }

    private void addCamera(boolean supportsJpeg) {
        CameraHal hal = Shadow.extract(app.getSystemService(CameraManager.class));
        CameraCharacteristics characteristics = ShadowCameraCharacteristics.newCameraCharacteristics();
        ShadowCameraCharacteristics metadata = Shadow.extract(characteristics);
        metadata.set(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES, new int[]{CameraMetadata.CONTROL_AE_MODE_ON});
        if (supportsJpeg) {
            // Stream configurations use HAL formats, not the public ImageFormat.JPEG value.
            int jpegBlob = ReflectionHelpers.getStaticField(StreamConfigurationMap.class, "HAL_PIXEL_FORMAT_BLOB");
            metadata.set(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP, StreamConfigurationMapBuilder
                .newBuilder().addOutputSize(jpegBlob, new Size(640, 480)).build());
        }
        hal.addCamera("0", characteristics);
    }

    @Test public void torchSkipsCameraWithMissingFlashMetadataAndReportsAccessFailure() {
        CameraHal hal = Shadow.extract(app.getSystemService(CameraManager.class));
        CameraCharacteristics unknown = ShadowCameraCharacteristics.newCameraCharacteristics();
        CameraCharacteristics withFlash = ShadowCameraCharacteristics.newCameraCharacteristics();
        ((ShadowCameraCharacteristics) Shadow.extract(withFlash)).set(CameraCharacteristics.FLASH_INFO_AVAILABLE, true);
        hal.addCamera("0", unknown);
        hal.addCamera("1", withFlash);

        TorchAPI.onReceive(new TermuxApiReceiver(), app, new Intent().putExtra("enabled", true));
        assertTrue(hal.getTorchMode("1"));
        assertEquals("", Output.stdout);

        CameraHal.torchFailure = true;
        TorchAPI.onReceive(new TermuxApiReceiver(), app, new Intent().putExtra("enabled", false));
        assertTrue(Output.stdout, Output.stdout.startsWith("ERROR: "));
        assertTrue(Output.stdout.contains("camera policy"));
    }

    private String takePhoto() throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        try {
            File file = new File(app.getCacheDir(), "photo.jpg");
            return worker.submit(() -> {
                CameraPhotoAPI.onReceive(new TermuxApiReceiver(), app, new Intent().putExtra("file", file.getPath()));
                return Output.stdout;
            }).get(3, TimeUnit.SECONDS);
        } finally {
            Looper looper = CameraHal.cameraLooper;
            if (looper != null) looper.quit();
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(3, TimeUnit.SECONDS));
        }
    }

    @Implements(value = ResultReturner.class, isInAndroidSdk = false)
    public static class Output {
        static String stdout;

        @Implementation protected static void returnData(BroadcastReceiver receiver, Context context, Intent intent,
                ResultReturner.ResultWriter writer, Runnable onFinished) throws Exception {
            StringWriter output = new StringWriter();
            if (writer != null) writer.writeResult(new PrintWriter(output));
            stdout = output.toString();
            if (onFinished != null) onFinished.run();
        }
    }

    @Implements(CameraManager.class)
    public static class CameraHal extends ShadowCameraManager {
        static boolean openFailure;
        static boolean disconnect;
        static boolean dropOpenCallback;
        static boolean torchFailure;
        static volatile Looper cameraLooper;
        static volatile Executor delayedOpenExecutor;
        static volatile CameraDevice.StateCallback delayedOpenCallback;
        static volatile String delayedCameraId;

        static CameraDevice createFakeDevice(String id) {
            CameraDevice device = (CameraDevice) Shadow.newInstanceOf(
                "android.hardware.camera2.impl.CameraDeviceImpl");
            ReflectionHelpers.setField(device, "mCameraId", id);
            return device;
        }

        @Implementation protected void openCamera(String id, Executor executor, CameraDevice.StateCallback callback)
                throws CameraAccessException {
            if (openFailure) throw new CameraAccessException(CameraAccessException.CAMERA_DISABLED, "camera disabled");
            cameraLooper = Looper.myLooper();
            if (dropOpenCallback) {
                delayedOpenExecutor = executor;
                delayedOpenCallback = callback;
                delayedCameraId = id;
                ShadowSystemClock.advanceBy(Duration.ofSeconds(16));
                return;
            }
            CameraDevice device = createFakeDevice(id);
            if (disconnect) executor.execute(() -> callback.onDisconnected(device));
            else executor.execute(() -> callback.onOpened(device));
        }

        @Implementation @Override protected void setTorchMode(String id, boolean enabled) {
            if (torchFailure) throw new SecurityException("camera policy");
            super.setTorchMode(id, enabled);
        }
    }

    @Implements(className = "android.hardware.camera2.impl.CameraDeviceImpl", isInAndroidSdk = false)
    public static class FakeDevice extends ShadowCameraDeviceImpl {
        static volatile boolean closed;
        static volatile CountDownLatch closedLatch;
        static boolean failConfiguration;
        static Surface previewSurface;

        @Implementation @Override protected void createCaptureSession(SessionConfiguration config) {
            previewSurface = config.getOutputConfigurations().get(1).getSurface();
            CameraCaptureSession session = (CameraCaptureSession) Shadow.newInstanceOf(
                "android.hardware.camera2.impl.CameraCaptureSessionImpl");
            CameraCaptureSession.StateCallback callback = config.getStateCallback();
            config.getExecutor().execute(() -> {
                if (failConfiguration) callback.onConfigureFailed(session);
                else callback.onConfigured(session);
            });
        }

        @Implementation @Override protected void close() {
            closed = true;
            CountDownLatch latch = closedLatch;
            if (latch != null) latch.countDown();
        }
    }

    @Implements(className = "android.hardware.camera2.impl.CameraCaptureSessionImpl", isInAndroidSdk = false)
    public static class FakeCaptureSession {
        static boolean closed;
        @RealObject CameraCaptureSession session;

        @Implementation protected int setRepeatingRequest(CaptureRequest request,
                CameraCaptureSession.CaptureCallback callback, Handler handler) {
            new Handler(Looper.myLooper()).post(() -> ShadowSystemClock.advanceBy(Duration.ofMillis(500)));
            return 1;
        }

        @Implementation protected void stopRepeating() {}

        @Implementation protected int capture(CaptureRequest request,
                CameraCaptureSession.CaptureCallback callback, Handler handler) {
            new Handler(Looper.myLooper()).post(() ->
                callback.onCaptureFailed(session, request, Shadow.newInstanceOf(CaptureFailure.class)));
            return 2;
        }

        @Implementation protected void close() { closed = true; }
    }
}
