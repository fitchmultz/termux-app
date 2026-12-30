package com.termux.api.apis;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.hardware.display.DisplayManager;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.Looper;
import android.util.Size;
import android.view.Display;
import android.view.Surface;

import androidx.core.content.ContextCompat;

import com.termux.api.TermuxApiReceiver;
import com.termux.api.util.ResultReturner;
import com.termux.shared.errors.Error;
import com.termux.shared.file.FileUtils;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.file.TermuxFileUtils;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class CameraPhotoAPI {

    private static final String LOG_TAG = "CameraPhotoAPI";

    public static void onReceive(TermuxApiReceiver apiReceiver, final Context context, Intent intent) {
        Logger.logDebug(LOG_TAG, "onReceive");

        final String filePath = intent.getStringExtra("file");
        final String cameraId = Objects.toString(intent.getStringExtra("camera"), "0");

        ResultReturner.returnData(apiReceiver, context, intent, stdout -> {
            if (filePath == null || filePath.isEmpty()) {
                stdout.println("ERROR: " + "File path not passed");
                return;
            }

            // Get canonical path of photoFilePath
            String photoFilePath = TermuxFileUtils.getCanonicalPath(filePath, null, true);
            String photoDirPath = FileUtils.getFileDirname(photoFilePath);
            Logger.logVerbose(LOG_TAG, "photoFilePath=\"" + photoFilePath + "\", photoDirPath=\"" + photoDirPath + "\"");

            // If workingDirectory is not a directory, or is not readable or writable, then just return
            // Creation of missing directory and setting of read, write and execute permissions are only done if workingDirectory is
            // under allowed termux working directory paths.
            // We try to set execute permissions, but ignore if they are missing, since only read and write permissions are required
            // for working directories.
            Error error = TermuxFileUtils.validateDirectoryFileExistenceAndPermissions("photo directory", photoDirPath,
                    true, true, true,
                    false, true);
            if (error != null) {
                stdout.println("ERROR: " + error.getErrorLogString());
                return;
            }

            takePicture(stdout, context, new File(photoFilePath), cameraId);
        });
    }

    private static void takePicture(PrintWriter stdout, Context context, File outputFile, String cameraId) {
        // ResultReturner provides a dedicated worker; it also owns all camera callbacks and cleanup.
        Looper.prepare();
        PhotoCapture capture = new PhotoCapture(context, outputFile, stdout);
        try {
            capture.open(cameraId);
            if (!capture.isClosed()) {
                Looper.loop();
            }
        } catch (CameraAccessException | RuntimeException e) {
            capture.fail("Could not open camera", e);
        } finally {
            capture.close();
        }
    }

    private static final class PhotoCapture extends CameraDevice.StateCallback {
        private static final long CAPTURE_TIMEOUT_MS = 15_000;
        private static final long PREVIEW_WARMUP_MS = 500;
        private static final ExecutorService OPEN_CALLBACK_EXECUTOR = Executors.newCachedThreadPool(r -> {
            Thread thread = new Thread(r, "CameraPhotoOpenCallback");
            thread.setDaemon(true);
            return thread;
        });

        private final Context context;
        private final File outputFile;
        private final PrintWriter stdout;
        private final Handler handler = new Handler(Looper.myLooper());
        private final Runnable timeout = () -> fail("Timed out waiting for a camera image");
        private final Object stateLock = new Object();
        private CameraManager manager;
        private CameraDevice camera;
        private CameraCaptureSession session;
        private ImageReader reader;
        private SurfaceTexture previewTexture;
        private Surface previewSurface;
        private boolean closed;

        PhotoCapture(Context context, File outputFile, PrintWriter stdout) {
            this.context = context;
            this.outputFile = outputFile;
            this.stdout = stdout;
        }

        void open(String cameraId) throws CameraAccessException {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA)
                    != PackageManager.PERMISSION_GRANTED) {
                fail("Camera permission not granted");
                return;
            }
            manager = context.getSystemService(CameraManager.class);
            handler.postDelayed(timeout, CAPTURE_TIMEOUT_MS);
            // Use a live daemon executor so a late onOpened/onDisconnected/onError callback arriving
            // after watchdog timeout still runs and closes the camera device after this looper quits.
            manager.openCamera(cameraId, OPEN_CALLBACK_EXECUTOR, this);
        }

        @Override public void onOpened(CameraDevice device) {
            boolean shouldCloseNow;
            synchronized (stateLock) {
                if (closed) {
                    shouldCloseNow = true;
                } else {
                    camera = device;
                    shouldCloseNow = !handler.post(() -> {
                        if (isClosed()) return;
                        try {
                            configure(device);
                        } catch (CameraAccessException | RuntimeException e) {
                            fail("Could not set up camera", e);
                        }
                    });
                    if (shouldCloseNow && camera == device) {
                        camera = null;
                    }
                }
            }
            if (shouldCloseNow && device != null) {
                release(device::close);
            }
        }

        @Override public void onDisconnected(CameraDevice device) {
            handleOpenFailure(device, "Camera disconnected");
        }

        @Override public void onError(CameraDevice device, int error) {
            handleOpenFailure(device, "Camera device error (code " + error + ")");
        }

        private void handleOpenFailure(CameraDevice device, String message) {
            boolean shouldCloseNow;
            synchronized (stateLock) {
                if (closed) {
                    shouldCloseNow = true;
                } else {
                    if (camera == null) {
                        camera = device;
                    }
                    shouldCloseNow = !handler.post(() -> fail(message));
                    if (shouldCloseNow && camera == device) {
                        camera = null;
                    }
                }
            }
            if (shouldCloseNow && device != null) {
                release(device::close);
            }
        }

        private void configure(CameraDevice device) throws CameraAccessException {
            CameraCharacteristics characteristics = manager.getCameraCharacteristics(device.getId());
            int autoExposureMode = CameraMetadata.CONTROL_AE_MODE_OFF;
            int[] exposureModes = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES);
            if (exposureModes != null) {
                for (int mode : exposureModes) {
                    if (mode == CameraMetadata.CONTROL_AE_MODE_ON) {
                        autoExposureMode = mode;
                        break;
                    }
                }
            }
            final int exposureMode = autoExposureMode;

            StreamConfigurationMap map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size[] sizes = map == null ? null : map.getOutputSizes(ImageFormat.JPEG);
            if (sizes == null || sizes.length == 0) {
                fail("Camera does not support JPEG capture");
                return;
            }
            Size largest = Arrays.stream(sizes)
                .max(Comparator.comparingLong(size -> (long) size.getWidth() * size.getHeight())).orElseThrow();

            reader = ImageReader.newInstance(largest.getWidth(), largest.getHeight(), ImageFormat.JPEG, 2);
            reader.setOnImageAvailableListener(this::saveImage, handler);
            Surface imageSurface = reader.getSurface();
            previewTexture = new SurfaceTexture(1);
            previewSurface = new Surface(previewTexture);

            SessionConfiguration sessionConfig = new SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                List.of(new OutputConfiguration(imageSurface), new OutputConfiguration(previewSurface)),
                handler::post,
                new CameraCaptureSession.StateCallback() {
                    @Override public void onConfigured(CameraCaptureSession configuredSession) {
                        session = configuredSession;
                        if (isClosed()) return;
                        try {
                            CaptureRequest.Builder preview = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                            preview.addTarget(previewSurface);
                            preview.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                            preview.set(CaptureRequest.CONTROL_AE_MODE, exposureMode);
                            session.setRepeatingRequest(preview.build(), null, handler);
                            handler.postDelayed(() -> captureImage(device, imageSurface, exposureMode, characteristics), PREVIEW_WARMUP_MS);
                        } catch (CameraAccessException | RuntimeException e) {
                            fail("Could not start camera preview", e);
                        }
                    }

                    @Override public void onConfigureFailed(CameraCaptureSession failedSession) {
                        session = failedSession;
                        fail("Could not configure camera capture session");
                    }
                }
            );
            device.createCaptureSession(sessionConfig);
        }

        private void captureImage(CameraDevice device, Surface imageSurface, int exposureMode,
                CameraCharacteristics characteristics) {
            if (isClosed()) return;
            try {
                session.stopRepeating();
                CaptureRequest.Builder jpeg = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
                jpeg.addTarget(imageSurface);
                jpeg.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                jpeg.set(CaptureRequest.CONTROL_AE_MODE, exposureMode);
                jpeg.set(CaptureRequest.JPEG_ORIENTATION, correctOrientation(context, characteristics));
                session.capture(jpeg.build(), new CameraCaptureSession.CaptureCallback() {
                    @Override public void onCaptureFailed(CameraCaptureSession session, CaptureRequest request,
                            CaptureFailure failure) {
                        fail("Camera capture failed (reason " + failure.getReason() + ")");
                    }

                    @Override public void onCaptureSequenceAborted(CameraCaptureSession session, int sequenceId) {
                        fail("Camera capture was aborted");
                    }
                }, handler);
            } catch (CameraAccessException | RuntimeException e) {
                fail("Could not capture camera image", e);
            }
        }

        private void saveImage(ImageReader source) {
            if (isClosed()) return;
            try (Image image = source.acquireNextImage()) {
                if (image == null) return;
                handler.removeCallbacks(timeout);
                ByteBuffer buffer = image.getPlanes()[0].getBuffer();
                byte[] bytes = new byte[buffer.remaining()];
                buffer.get(bytes);
                try (FileOutputStream output = new FileOutputStream(outputFile)) {
                    output.write(bytes);
                }
            } catch (IOException | RuntimeException e) {
                fail("Could not save camera image", e);
                return;
            }
            close();
        }

        private boolean isClosed() {
            synchronized (stateLock) {
                return closed;
            }
        }

        private void fail(String message) {
            if (isClosed()) return;
            Logger.logError(LOG_TAG, message);
            stdout.println("ERROR: " + message);
            close();
        }

        private void fail(String message, Exception error) {
            if (isClosed()) return;
            Logger.logStackTraceWithMessage(LOG_TAG, message, error);
            stdout.println("ERROR: " + message + ": " + error.getMessage());
            close();
        }

        void close() {
            CameraDevice cameraToClose;
            synchronized (stateLock) {
                if (closed) return;
                closed = true;
                cameraToClose = camera;
                camera = null;
            }
            try {
                if (session != null) release(session::close);
                if (cameraToClose != null) release(cameraToClose::close);
                // ImageReader owns and releases the JPEG output surface.
                if (reader != null) release(reader::close);
                if (previewSurface != null) release(previewSurface::release);
                if (previewTexture != null) release(previewTexture::release);
            } finally {
                handler.getLooper().quit();
            }
        }

        private static void release(Runnable release) {
            try {
                release.run();
            } catch (RuntimeException e) {
                Logger.logStackTraceWithMessage(LOG_TAG, "Could not release camera resource", e);
            }
        }
    }

    /**
     * Determine the correct JPEG orientation, taking into account device and sensor orientations.
     * See https://developer.android.com/reference/android/hardware/Camera.html#setDisplayOrientation(int)
     */
    static int correctOrientation(final Context context, final CameraCharacteristics characteristics) {
        final Integer lensFacing = characteristics.get(CameraCharacteristics.LENS_FACING);
        final boolean isFrontFacing = lensFacing != null && lensFacing == CameraCharacteristics.LENS_FACING_FRONT;
        Logger.logInfo(LOG_TAG, (isFrontFacing ? "Using" : "Not using") + " a front facing camera.");

        Integer sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION);
        if (sensorOrientation != null) {
            Logger.logInfo(LOG_TAG, String.format("Sensor orientation: %s degrees", sensorOrientation));
        } else {
            Logger.logInfo(LOG_TAG, "CameraCharacteristics didn't contain SENSOR_ORIENTATION. Assuming 0 degrees.");
            sensorOrientation = 0;
        }

        int deviceOrientation;
        DisplayManager displayManager = context.getSystemService(DisplayManager.class);
        Display display = displayManager != null ? displayManager.getDisplay(Display.DEFAULT_DISPLAY) : null;
        final int deviceRotation = display != null ? display.getRotation() : Surface.ROTATION_0;
        switch (deviceRotation) {
            case Surface.ROTATION_0:
                deviceOrientation = 0;
                break;
            case Surface.ROTATION_90:
                deviceOrientation = 90;
                break;
            case Surface.ROTATION_180:
                deviceOrientation = 180;
                break;
            case Surface.ROTATION_270:
                deviceOrientation = 270;
                break;
            default:
                Logger.logInfo(LOG_TAG,
                        String.format(Locale.US, "Default display has unknown rotation %d. Assuming 0 degrees.", deviceRotation));
                deviceOrientation = 0;
        }
        Logger.logInfo(LOG_TAG, String.format(Locale.US, "Device orientation: %d degrees", deviceOrientation));

        int jpegOrientation;
        if (isFrontFacing) {
            jpegOrientation = sensorOrientation + deviceOrientation;
        } else {
            jpegOrientation = sensorOrientation - deviceOrientation;
        }
        // Add an extra 360 because (-90 % 360) == -90 and Android won't accept a negative rotation.
        jpegOrientation = (jpegOrientation + 360) % 360;
        Logger.logInfo(LOG_TAG, String.format(Locale.US, "Returning JPEG orientation of %d degrees", jpegOrientation));
        return jpegOrientation;
    }
}
